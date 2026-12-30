package edu.swu.fcj.spanrpc.examples.direct;

import edu.swu.fcj.spanrpc.config.IpEndpoint;
import edu.swu.fcj.spanrpc.error.ExecutionSummary;
import edu.swu.fcj.spanrpc.error.FailureOrigin;
import edu.swu.fcj.spanrpc.error.RpcErrorCode;
import edu.swu.fcj.spanrpc.error.RpcException;
import edu.swu.fcj.spanrpc.protocol.FrameHeader;
import edu.swu.fcj.spanrpc.protocol.WireProtocol;
import edu.swu.fcj.spanrpc.server.ServiceDefinition;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

import static org.junit.jupiter.api.Assertions.*;

class DirectRpcTest {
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
        var wire = new WireProtocol(DirectPeer.TRANSPORT);
        var header = wire.readHeader(ByteBuffer.wrap(input.readNBytes(WireProtocol.HEADER_BYTES)));
        assertEquals(WireProtocol.REQUEST, header.kind());
        input.skipNBytes(header.routeLength() + header.bodyLength());
        return header.requestId();
    }

    private static void reply(Socket socket, long id, String value) throws IOException {
        var body = value.getBytes(StandardCharsets.UTF_8);
        var wire = new WireProtocol(DirectPeer.TRANSPORT);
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

    private static IpEndpoint endpoint(int port) { return IpEndpoint.ofLiteral("127.0.0.1", port); }

    private static void withProvider(IntConsumer call) throws Exception {
        withProvider(DirectProvider.class, call);
    }

    private static void withProvider(Class<?> entryPoint, IntConsumer call) throws Exception {
        withProvider(entryPoint, 1, call);
    }

    private static void withProvider(Class<?> entryPoint, int requestCount, IntConsumer call) throws Exception {
        var command = new ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        String socketDir = System.getProperty("jdk.net.unixdomain.tmpdir");
        if (socketDir != null) command.add("-Djdk.net.unixdomain.tmpdir=" + socketDir);
        command.addAll(List.of("-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                entryPoint.getName(), "0", Integer.toString(requestCount)));
        Process provider = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            // 由系统分配端口，等待真实 bind 成功再连接，不靠提前抢占空闲端口或固定延时。
            String prefix = "READY 127.0.0.1:";
            String address = CompletableFuture.supplyAsync(() -> provider.inputReader().lines()
                    .filter(line -> line.startsWith(prefix)).findFirst().orElseThrow())
                    .get(10, TimeUnit.SECONDS);
            call.accept(Integer.parseInt(address.substring(prefix.length())));
            assertTrue(provider.waitFor(10, TimeUnit.SECONDS), "Provider did not stop");
            assertEquals(0, provider.exitValue());
        } finally {
            if (provider.isAlive()) provider.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
    }
}
