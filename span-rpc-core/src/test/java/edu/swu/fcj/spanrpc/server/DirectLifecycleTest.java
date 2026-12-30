package edu.swu.fcj.spanrpc.server;

import edu.swu.fcj.spanrpc.client.DirectClient;
import edu.swu.fcj.spanrpc.config.ClientConfig;
import edu.swu.fcj.spanrpc.config.IpEndpoint;
import edu.swu.fcj.spanrpc.config.LifecycleConfig;
import edu.swu.fcj.spanrpc.config.RegistryMode;
import edu.swu.fcj.spanrpc.config.SerializationConfig;
import edu.swu.fcj.spanrpc.config.TransportConfig;
import edu.swu.fcj.spanrpc.error.ExecutionSummary;
import edu.swu.fcj.spanrpc.error.RpcErrorCode;
import edu.swu.fcj.spanrpc.error.RpcException;
import edu.swu.fcj.spanrpc.lifecycle.LifecycleState;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class DirectLifecycleTest {
    public interface Probe { int call(); }
    private static final TransportConfig TRANSPORT = new TransportConfig(16 * 1024, 5000);

    @Test void referencesAreLocalUntilExplicitStartAndTheInstanceCannotRestart() {
        try (var client = client()) {
            var probe = client.refer(Probe.class, IpEndpoint.ofLiteral("127.0.0.1", 1));
            assertEquals(LifecycleState.CREATED, client.state());
            assertEquals(RpcErrorCode.NOT_READY, assertThrows(RpcException.class, probe::call).code());
            client.start();
            assertEquals(LifecycleState.RUNNING, client.state());
            assertThrows(RpcException.class, client::start);
            var report = client.shutdown();
            assertTrue(report.complete());
            assertSame(report, client.shutdown());
            assertEquals(LifecycleState.CLOSED, client.state());
            assertEquals(RpcErrorCode.CLOSING, assertThrows(RpcException.class, probe::call).code());
            assertThrows(RpcException.class, client::start);
        }
    }

    @Test void failedBindRollsBackTheEndpoint() throws Exception {
        try (var occupied = new ServerSocket()) {
            occupied.bind(new InetSocketAddress("127.0.0.1", 0));
            try (var server = server(occupied.getLocalPort(), 5000, () -> 10)) {
                assertEquals(RpcErrorCode.NOT_READY, assertThrows(RpcException.class, server::start).code());
                assertEquals(LifecycleState.START_FAILED, server.state());
                assertTrue(server.cleanupSnapshot().complete());
                assertThrows(RpcException.class, server::start);
                assertTrue(server.shutdown().complete());
            }
        }
    }

    @Test void clientCloseEndsTheSubmittedWaitAndReleasesTransport() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new Semaphore(0);
        try (var server = server(0, 5000, () -> {
            entered.countDown();
            release.acquireUninterruptibly();
            return 17;
        }); var client = client()) {
            var probe = client.refer(Probe.class, endpoint(server.start()));
            client.start();
            try {
                var response = CompletableFuture.supplyAsync(() -> assertThrows(RpcException.class, probe::call));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var closed = client.shutdown();
                assertTrue(closed.complete(), closed.toString());
                var aborted = response.get(2, TimeUnit.SECONDS);
                assertEquals(RpcErrorCode.CLOSING, aborted.code());
                assertEquals(new ExecutionSummary(1, false, true), aborted.executionSummary().orElseThrow());
                assertEquals(RpcErrorCode.CLOSING, assertThrows(RpcException.class, probe::call).code());
                assertSame(closed, client.shutdown());
            } finally {
                release.release();
            }
            assertTrue(server.shutdown().complete());
        }
    }

    @Test void serverStopsNewWorkAndReportsTheRunningTaskUntilItActuallyExits() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new Semaphore(0);
        var calls = new AtomicInteger();
        try (var server = server(0, 350, () -> {
            calls.incrementAndGet();
            entered.countDown();
            release.acquireUninterruptibly();
            return 17;
        }); var client = client()) {
            var address = server.start();
            client.start();
            var probe = client.refer(Probe.class, endpoint(address));
            try {
                var first = CompletableFuture.supplyAsync(() -> assertThrows(RpcException.class, probe::call));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var closing = CompletableFuture.supplyAsync(server::shutdown);
                await(() -> server.state() != LifecycleState.RUNNING);
                assertThrows(RpcException.class, probe::call);
                var report = closing.get(3, TimeUnit.SECONDS);
                assertFalse(report.complete(), report.toString());
                assertSame(report, server.shutdown());
                assertEquals(1, calls.get());
                assertEquals(new ExecutionSummary(1, false, true),
                        first.get(3, TimeUnit.SECONDS).executionSummary().orElseThrow());
            } finally {
                release.release();
            }
            await(() -> server.cleanupSnapshot().complete());
            try (var rebound = new ServerSocket()) {
                rebound.bind(address);
            }
            assertFalse(server.shutdown().complete());
        }
    }

    private static DirectClient client() {
        return new DirectClient(ClientConfig.create(RegistryMode.DIRECT, null, null, null, null,
                LifecycleConfig.defaults(), TRANSPORT));
    }

    private static DirectServer server(int port, int closeMillis, Probe target) {
        return new DirectServer(new InetSocketAddress("127.0.0.1", port), TRANSPORT,
                SerializationConfig.defaults(), new LifecycleConfig(5000, 5000, closeMillis),
                ServiceDefinition.prepare(Probe.class, target));
    }

    private static IpEndpoint endpoint(InetSocketAddress address) {
        return IpEndpoint.ofLiteral(address.getAddress().getHostAddress(), address.getPort());
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        var deadline = Deadline.afterMillis(NanoClock.SYSTEM, 5000);
        while (!condition.getAsBoolean() && !deadline.expired()) Thread.sleep(10);
        assertTrue(condition.getAsBoolean());
    }
}
