package edu.swu.fcj.spanrpc.examples.direct;

import edu.swu.fcj.spanrpc.config.CallOverrides;
import edu.swu.fcj.spanrpc.config.IpEndpoint;
import edu.swu.fcj.spanrpc.config.LifecycleConfig;
import edu.swu.fcj.spanrpc.config.SerializationConfig;
import edu.swu.fcj.spanrpc.error.ExecutionSummary;
import edu.swu.fcj.spanrpc.error.FailureOrigin;
import edu.swu.fcj.spanrpc.error.RpcErrorCode;
import edu.swu.fcj.spanrpc.error.RpcException;
import edu.swu.fcj.spanrpc.protocol.FrameHeader;
import edu.swu.fcj.spanrpc.protocol.WireProtocol;
import edu.swu.fcj.spanrpc.server.DirectServer;
import edu.swu.fcj.spanrpc.server.ServiceDefinition;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

import static org.junit.jupiter.api.Assertions.*;

public class DirectRpcTest {
    @Test
    void bothJvmsExposeAndConsumeServices() throws Exception {
        try (var server = new DirectServer(new InetSocketAddress("127.0.0.1", 0), DirectProvider.TRANSPORT,
                SerializationConfig.defaults(), LifecycleConfig.defaults(),
                ServiceDefinition.prepare(Calculator.class, new CalculatorImpl()),
                ServiceDefinition.prepare(GreetingService.class, (GreetingService) name -> "Hello, " + name + "!"))) {
            var bound = server.start();
            withProvider(TwoWayProvider.class, 1, (port, output) -> {
                try (var client = DirectConsumer.openClient()) {
                    assertEquals("Hello, B! / 42", client.refer(PeerService.class, endpoint(port)).describe("B"));
                    assertTrue(client.shutdown().complete());
                }
            }, Integer.toString(bound.getPort()));
            assertEquals(2, server.snapshot().responsesSubmitted());
            assertEquals(1, server.snapshot().connectionsUsed());
            assertTrue(server.shutdown().complete());
            try (var rebound = new ServerSocket()) {
                rebound.setReuseAddress(true);
                rebound.bind(bound);
            }
        }
    }

    @Test
    void matchesOutOfOrderRepliesFromOneProviderConnection() throws Exception {
        withProvider(OverlapProvider.class, 3, (port, output) -> {
            try (var client = DirectConsumer.openClient()) {
                var service = client.refer(Overlap.class, endpoint(port));
                var slow = CompletableFuture.supplyAsync(() -> assertDoesNotThrow(service::slow));
                assertEquals("SLOW_ENTERED", readLine(output));
                assertEquals(22, service.fast());
                assertFalse(slow.isDone());
                service.release();
                assertEquals(11, slow.get(5, TimeUnit.SECONDS));
            }
        });
    }

    @Test
    void aTimedOutRequestAndItsLateReplyDoNotInterruptOtherCalls() throws Exception {
        try (var listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             var client = DirectConsumer.openClient()) {
            listener.setSoTimeout(5000);
            var firstReceived = new CountDownLatch(1);
            var firstTimedOut = new CountDownLatch(1);
            var server = CompletableFuture.runAsync(() -> {
                try (var socket = listener.accept()) {
                    socket.setSoTimeout(5000);
                    long expired = requestId(socket);
                    firstReceived.countDown();
                    long remaining = requestId(socket);
                    assertTrue(firstTimedOut.await(5, TimeUnit.SECONDS));
                    reply(socket, expired, "99");
                    reply(socket, expired, "98");
                    reply(socket, remaining, "19");
                    reply(socket, remaining, "97");
                    reply(socket, requestId(socket), "42");
                    assertEquals(-1, socket.getInputStream().read(), "Peer did not close the reused connection");
                } catch (IOException | InterruptedException failure) {
                    throw new CompletionException(failure);
                }
            });
            var address = endpoint(listener.getLocalPort());
            var shortCall = client.refer(Calculator.class, address, new CallOverrides(1200, null));
            var calculator = client.refer(Calculator.class, address);
            try {
                var expired = CompletableFuture.supplyAsync(
                        () -> assertThrows(RpcException.class, () -> shortCall.divide(84, 2)));
                assertTrue(firstReceived.await(5, TimeUnit.SECONDS));
                var remaining = CompletableFuture.supplyAsync(() -> calculator.add(7, 12));
                var timeout = expired.get(5, TimeUnit.SECONDS);
                assertEquals(RpcErrorCode.TIMEOUT, timeout.code());
                assertEquals(new ExecutionSummary(1, false, true), timeout.executionSummary().orElseThrow());
                assertFalse(remaining.isDone());
                firstTimedOut.countDown();
                assertEquals(19, remaining.get(5, TimeUnit.SECONDS));
                assertEquals(42, calculator.divide(84, 2));
                var report = client.shutdown();
                assertTrue(report.complete(), report.toString());
                server.get(5, TimeUnit.SECONDS);
                assertSame(report, client.shutdown());
                assertSame(timeout, expired.join());
            } finally {
                firstTimedOut.countDown();
            }
        }
    }

    @Test
    void closeStopsAnUnsentCallAndReleasesAConnectionWithASubmittedCall() throws Exception {
        var requestSeen = new CountDownLatch(1);
        var encoding = new CountDownLatch(1);
        var resumeEncoding = new Semaphore(0);
        try (var threads = Executors.newFixedThreadPool(4);
             var listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             var client = DirectConsumer.openClient()) {
            listener.setSoTimeout(5000);
            var peer = threads.submit(() -> {
                try (var socket = listener.accept()) {
                    socket.setSoTimeout(5000);
                    assertEquals(1, requestId(socket));
                    reply(socket, 1, "42");
                    assertEquals(2, requestId(socket));
                    requestSeen.countDown();
                    assertEquals(-1, socket.getInputStream().read(), "Received bytes for the unsent request");
                }
                return null;
            });
            try {
                var address = endpoint(listener.getLocalPort());
                var calculator = client.refer(Calculator.class, address);
                var probe = client.refer(SendProbe.class, address);
                assertEquals(42, calculator.divide(84, 2));
                var sent = threads.submit(() -> assertThrows(RpcException.class, () -> calculator.add(7, 12)));
                assertTrue(requestSeen.await(5, TimeUnit.SECONDS));
                var unsent = threads.submit(() -> {
                    SendInput.beforeRead.set(() -> {
                        encoding.countDown();
                        resumeEncoding.acquireUninterruptibly();
                    });
                    try {
                        return assertThrows(RpcException.class, () -> probe.send(new SendInput()));
                    } finally {
                        SendInput.beforeRead.remove();
                    }
                });
                assertTrue(encoding.await(5, TimeUnit.SECONDS));
                var closing = threads.submit(client::shutdown);
                peer.get(5, TimeUnit.SECONDS);
                assertFalse(closing.isDone(), "Encoding still owns part of the call");
                var submitted = sent.get(5, TimeUnit.SECONDS);
                assertEquals(RpcErrorCode.CLOSING, submitted.code());
                assertEquals(new ExecutionSummary(1, false, true), submitted.executionSummary().orElseThrow());

                resumeEncoding.release();
                var blocked = unsent.get(5, TimeUnit.SECONDS);
                assertEquals(RpcErrorCode.CLOSING, blocked.code());
                assertEquals(ExecutionSummary.empty(), blocked.executionSummary().orElseThrow());
                var report = closing.get(5, TimeUnit.SECONDS);
                assertTrue(report.complete(), report.toString());
                assertSame(report, client.shutdown());
            } finally {
                resumeEncoding.release();
            }
        }
    }

    public interface SendProbe { int send(SendInput input); }

    public static class SendInput {
        private static final ThreadLocal<Runnable> beforeRead = new ThreadLocal<>();
        private int value;

        public int getValue() {
            var hook = beforeRead.get();
            if (hook != null) hook.run();
            return value;
        }

        public void setValue(int value) { this.value = value; }
    }

    @Test
    void reusesOneConnectionAcrossInterfacesAndARemoteBusinessError() throws Exception {
        withProvider(DirectProvider.class, 4, port -> {
            try (var client = DirectConsumer.openClient()) {
                var calculator = client.refer(Calculator.class, endpoint(port));
                var greeting = client.refer(GreetingService.class, endpoint(port));
                assertEquals(42, calculator.divide(84, 2));
                assertEquals(RpcErrorCode.REMOTE_BUSINESS,
                        assertThrows(RpcException.class, () -> calculator.divide(84, 0)).code());
                assertEquals("Hello, SpanRPC!", greeting.greet("SpanRPC"));
                assertEquals(19, calculator.add(7, 12));
            }
        });
    }

    @Test
    void discardsTheOldReplyAndReconnectsAfterTheFailedCall() throws Exception {
        try (var listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             var client = DirectConsumer.openClient()) {
            listener.setSoTimeout(5000);
            var server = CompletableFuture.runAsync(() -> {
                try {
                    try (var first = listener.accept()) {
                        first.setSoTimeout(5000);
                        assertEquals(1, requestId(first));
                        reply(first, 1, "42");
                        assertEquals(2, requestId(first));
                        reply(first, 1, "99");
                    }
                    try (var replacement = listener.accept()) {
                        replacement.setSoTimeout(5000);
                        assertEquals(1, requestId(replacement));
                        reply(replacement, 1, "9");
                    }
                } catch (IOException failure) {
                    throw new CompletionException(failure);
                }
            });
            var calculator = client.refer(Calculator.class, endpoint(listener.getLocalPort()));
            assertEquals(42, calculator.divide(84, 2));
            var failed = assertThrows(RpcException.class, () -> calculator.add(7, 12));
            assertEquals(RpcErrorCode.COMMUNICATION, failed.code());
            assertEquals(new ExecutionSummary(1, false, true), failed.executionSummary().orElseThrow());
            assertEquals(9, calculator.add(4, 5));
            server.get(5, TimeUnit.SECONDS);
        }
    }

    private static long requestId(Socket socket) throws IOException {
        var input = socket.getInputStream();
        var wire = new WireProtocol(DirectProvider.TRANSPORT);
        var header = wire.readHeader(ByteBuffer.wrap(input.readNBytes(WireProtocol.HEADER_BYTES)));
        assertEquals(WireProtocol.REQUEST, header.kind());
        input.skipNBytes(header.routeLength() + header.bodyLength());
        return header.requestId();
    }

    private static void reply(Socket socket, long id, String value) throws IOException {
        var body = value.getBytes(StandardCharsets.UTF_8);
        var wire = new WireProtocol(DirectProvider.TRANSPORT);
        var buffer = ByteBuffer.allocate(WireProtocol.HEADER_BYTES + body.length);
        wire.writeHeader(new FrameHeader(WireProtocol.RESPONSE, WireProtocol.JSON, WireProtocol.VALUE,
                id, 0, body.length), buffer);
        buffer.put(body);
        socket.getOutputStream().write(buffer.array());
    }

    @Test
    void returnsAValueFromAnotherJvm() throws Exception {
        withProvider(port -> {
            try (var client = DirectConsumer.openClient()) {
                assertEquals(-7, client.refer(Calculator.class, endpoint(port)).divide(-51, 7));
            }
        });
    }

    @Test
    void invokesAnotherMethodOnTheSameInterface() throws Exception {
        withProvider(port -> {
            try (var client = DirectConsumer.openClient()) {
                assertEquals(19, client.refer(Calculator.class, endpoint(port)).add(7, 12));
            }
        });
    }

    @Test
    void routesAStringCallToAnotherInterface() throws Exception {
        withProvider(port -> {
            try (var client = DirectConsumer.openClient()) {
                assertEquals("Hello, 小明!", client.refer(GreetingService.class, endpoint(port)).greet("小明"));
            }
        });
    }

    @Test
    void reportsRemoteBusinessFailureWithoutSendingTheArithmeticException() throws Exception {
        withProvider(port -> {
            try (var client = DirectConsumer.openClient()) {
                var calculator = client.refer(Calculator.class, endpoint(port));
                var error = assertThrows(RpcException.class, () -> calculator.divide(84, 0));
                assertEquals(RpcErrorCode.REMOTE_BUSINESS, error.code());
                assertEquals(FailureOrigin.REMOTE, error.origin());
                assertEquals(new ExecutionSummary(1, true, false), error.executionSummary().orElseThrow());
                assertNull(error.getCause());
                assertEquals(0, error.getSuppressed().length);
            }
        });
    }

    @Test
    void usesABridgeToSelectTheDeclaredOverloadAndPreservesNull() throws Exception {
        withProvider(ProxyProvider.class, port -> {
            try (var client = DirectConsumer.openClient()) {
                Generic<String> service = client.refer(Calls.class, endpoint(port));
                assertNull(service.echo(null));
            }
        });
    }

    @Test
    void decodesVoidFromAZeroArgumentMethod() throws Exception {
        withProvider(ProxyProvider.class, port -> {
            try (var client = DirectConsumer.openClient()) {
                client.refer(Calls.class, endpoint(port)).ping();
            }
        });
    }

    @Test
    void createsReferencesOfflineAndKeepsObjectAndRejectedMethodsLocal() throws Exception {
        int port;
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        Calls service;
        try (var client = DirectConsumer.openClient()) {
            service = client.refer(Calls.class, endpoint(port));
            assertEquals(service, service);
            assertNotEquals(service, client.refer(Calls.class, endpoint(port)));
            assertEquals(System.identityHashCode(service), service.hashCode());
            assertTrue(service.toString().contains(Calls.class.getName()));
            var invalid = assertThrows(RpcException.class, service::local);
            assertEquals(RpcErrorCode.METHOD_NOT_FOUND, invalid.code());
            assertEquals(ExecutionSummary.empty(), invalid.executionSummary().orElseThrow());
            var offline = assertThrows(RpcException.class, service::ping);
            assertEquals(RpcErrorCode.CONNECTION, offline.code());
            assertEquals(new ExecutionSummary(1, false, false), offline.executionSummary().orElseThrow());
        }
        assertEquals(RpcErrorCode.CLOSING, assertThrows(RpcException.class, service::ping).code());
    }

    public interface Generic<T> { T echo(T value); }

    public interface PeerService { String describe(String name); }

    public static final class TwoWayProvider {
        public static void main(String[] args) throws Exception {
            var peer = endpoint(Integer.parseInt(args[2]));
            try (var client = DirectConsumer.openClient()) {
                var calculator = client.refer(Calculator.class, peer);
                var greeting = client.refer(GreetingService.class, peer);
                DirectProvider.serve(Integer.parseInt(args[0]), Integer.parseInt(args[1]),
                        ServiceDefinition.prepare(PeerService.class,
                                (PeerService) name -> greeting.greet(name) + " / " + calculator.divide(84, 2)));
                assertTrue(client.shutdown().complete());
            }
        }
    }

    public interface Calls extends Generic<String> {
        @Override String echo(String value);
        String echo(Integer value);
        void ping();
        default void local() { fail("Default method must not execute"); }
    }

    public static final class ProxyProvider {
        public static void main(String[] args) throws Exception {
            DirectProvider.serve(Integer.parseInt(args[0]), ServiceDefinition.prepare(Calls.class, new Calls() {
                @Override public String echo(String value) { return value; }
                @Override public String echo(Integer value) { return "integer"; }
                @Override public void ping() {}
            }));
        }
    }

    public interface Overlap {
        int slow() throws InterruptedException;
        int fast();
        void release();
    }

    public static final class OverlapProvider {
        public static void main(String[] args) throws Exception {
            var release = new CountDownLatch(1);
            DirectProvider.serve(Integer.parseInt(args[0]), Integer.parseInt(args[1]),
                    ServiceDefinition.prepare(Overlap.class, new Overlap() {
                        @Override public int slow() throws InterruptedException {
                            System.out.println("SLOW_ENTERED");
                            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Slow call not released");
                            return 11;
                        }
                        @Override public int fast() { return 22; }
                        @Override public void release() { release.countDown(); }
                    }));
        }
    }

    private static IpEndpoint endpoint(int port) { return IpEndpoint.ofLiteral("127.0.0.1", port); }

    private static void withProvider(IntConsumer call) throws Exception {
        withProvider(DirectProvider.class, call);
    }

    private static void withProvider(Class<?> entryPoint, IntConsumer call) throws Exception {
        withProvider(entryPoint, 1, call);
    }

    private static void withProvider(Class<?> entryPoint, int requestCount, IntConsumer call) throws Exception {
        withProvider(entryPoint, requestCount, (port, unused) -> call.accept(port));
    }

    @FunctionalInterface
    private interface ProviderCall {
        void run(int port, BufferedReader output) throws Exception;
    }

    private static String readLine(BufferedReader output) throws Exception {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return output.readLine();
            } catch (IOException failure) {
                throw new CompletionException(failure);
            }
        }).get(10, TimeUnit.SECONDS);
    }

    private static void withProvider(Class<?> entryPoint, int requestCount, ProviderCall call, String... arguments)
            throws Exception {
        var command = new ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        String socketDir = System.getProperty("jdk.net.unixdomain.tmpdir");
        if (socketDir != null) command.add("-Djdk.net.unixdomain.tmpdir=" + socketDir);
        command.addAll(List.of("-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                entryPoint.getName(), "0", Integer.toString(requestCount)));
        command.addAll(List.of(arguments));
        Process provider = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        var output = provider.inputReader();
        try {
            // 由系统分配端口，等待真实 bind 成功再连接，不靠提前抢占空闲端口或固定延时。
            String prefix = "READY 127.0.0.1:";
            String address = readLine(output);
            assertNotNull(address);
            assertTrue(address.startsWith(prefix), address);
            call.run(Integer.parseInt(address.substring(prefix.length())), output);
            assertTrue(provider.waitFor(10, TimeUnit.SECONDS), "Provider did not stop");
            assertEquals(0, provider.exitValue());
        } finally {
            if (provider.isAlive()) provider.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            output.close();
        }
    }
}
