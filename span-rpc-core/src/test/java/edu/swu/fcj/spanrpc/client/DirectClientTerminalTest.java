package edu.swu.fcj.spanrpc.client;

import edu.swu.fcj.spanrpc.config.CallOverrides;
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
import edu.swu.fcj.spanrpc.server.DirectServer;
import edu.swu.fcj.spanrpc.server.ServiceDefinition;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

public class DirectClientTerminalTest {
    private static final int CALL_MILLIS = 10_000;
    private static final ThreadLocal<DecodeGate> DECODING = new ThreadLocal<>();

    public interface Probe { Reply call(); }

    public static class Reply {
        private int value;

        public int getValue() { return value; }

        public void setValue(int value) {
            var gate = DECODING.get();
            if (gate != null) {
                gate.entered.countDown();
                gate.resume.acquireUninterruptibly();
            }
            this.value = value;
        }
    }

    private static final class DecodeGate {
        final CountDownLatch entered = new CountDownLatch(1);
        final Semaphore resume = new Semaphore(0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void keepsTheFirstTerminalEventWhenResponseRecoveryIsDelayed(boolean deadlineFirst) throws Exception {
        var clock = new AtomicLong();
        var gate = new DecodeGate();
        var invoked = new AtomicInteger();
        var transport = new TransportConfig(16 * 1024, 5000);
        var config = ClientConfig.create(RegistryMode.DIRECT, null, null, new CallOverrides(CALL_MILLIS, null),
                null, new LifecycleConfig(5000, 5000, 15_000), transport);
        try (var server = new DirectServer(new InetSocketAddress("127.0.0.1", 0), transport,
                SerializationConfig.defaults(), LifecycleConfig.defaults(), ServiceDefinition.prepare(Probe.class,
                (Probe) () -> {
                    invoked.incrementAndGet();
                    var reply = new Reply();
                    reply.setValue(17);
                    return reply;
                }));
             var client = new DirectClient(config, null, clock::get)) {
            var address = server.start();
            var probe = client.refer(Probe.class, IpEndpoint.ofLiteral("127.0.0.1", address.getPort()));
            client.start();
            try {
                var result = CompletableFuture.supplyAsync(() -> {
                    DECODING.set(gate);
                    try {
                        return assertThrows(RpcException.class, probe::call);
                    } finally {
                        DECODING.remove();
                    }
                });
                assertTrue(gate.entered.await(5, TimeUnit.SECONDS), "Response recovery did not reach the setter");
                if (deadlineFirst) clock.set(TimeUnit.MILLISECONDS.toNanos(CALL_MILLIS));
                var closing = CompletableFuture.supplyAsync(client::shutdown);
                var guard = Deadline.afterMillis(NanoClock.SYSTEM, 5000);
                while (client.state() == LifecycleState.RUNNING && !guard.expired()) Thread.sleep(5);
                assertEquals(LifecycleState.CLOSING, client.state());
                assertFalse(closing.isDone(), "Response lease is still owned by the call");
                if (!deadlineFirst) clock.set(TimeUnit.MILLISECONDS.toNanos(CALL_MILLIS));
                gate.resume.release();

                var outcome = result.get(5, TimeUnit.SECONDS);
                assertEquals(deadlineFirst ? RpcErrorCode.TIMEOUT : RpcErrorCode.CLOSING, outcome.code());
                assertEquals(new ExecutionSummary(1, false, true), outcome.executionSummary().orElseThrow());
                var report = closing.get(5, TimeUnit.SECONDS);
                assertTrue(report.complete(), report.toString());
                assertSame(report, client.shutdown());
                assertSame(outcome, result.join());
                var rejected = assertThrows(RpcException.class, probe::call);
                assertEquals(RpcErrorCode.CLOSING, rejected.code());
                assertEquals(ExecutionSummary.empty(), rejected.executionSummary().orElseThrow());
                assertEquals(1, invoked.get());
            } finally {
                gate.resume.release();
            }
            assertTrue(server.shutdown().complete());
        }
    }
}
