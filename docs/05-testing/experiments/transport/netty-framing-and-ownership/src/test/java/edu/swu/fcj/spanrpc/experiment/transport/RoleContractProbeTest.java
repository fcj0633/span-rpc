package edu.swu.fcj.spanrpc.experiment.transport;

import edu.swu.fcj.spanrpc.codec.*;
import edu.swu.fcj.spanrpc.config.*;
import edu.swu.fcj.spanrpc.error.ExecutionEvidence;
import edu.swu.fcj.spanrpc.lifecycle.*;
import edu.swu.fcj.spanrpc.model.*;
import edu.swu.fcj.spanrpc.protocol.*;
import edu.swu.fcj.spanrpc.time.*;
import edu.swu.fcj.spanrpc.transport.*;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.SingleThreadIoEventLoop;
import io.netty.channel.socket.nio.NioSocketChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(25)
public class RoleContractProbeTest {
    private static final TransportConfig CONFIG = new TransportConfig(1 << 20, 10_000);
    private static final WireProtocol WIRE = new WireProtocol(CONFIG);
    private static final int HEADER = WireProtocol.HEADER_BYTES;
    private static final int READ_ENVELOPE = NioEndpoint.CONNECTION_BYTES;
    private static final BooleanSupplier RUNNING = () -> false;

    public interface Api { void ping(); String echo(); }

    @Test void interruptedWaitAfterHandoffKeepsThePhysicalWriteAndOneTerminal() throws Exception {
        var role = new Role(new Clock());
        try (var network = new Network(new Ledger(32_768)); var peer = network.connect()) {
            var call = role.register(role.publish(peer), 1);
            var waiting = new CountDownLatch(1);
            var waitResult = new CompletableFuture<Outcome>();
            try (var frame = peer.mailbox.prepare(network.request(1), RUNNING)) {
                assertEquals(TxMailbox.Admission.ACCEPTED, role.submit(call, frame));
                var waiter = Thread.ofPlatform().start(() -> {
                    try {
                        waiting.countDown();
                        new CompletableFuture<>().get();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        waitResult.complete(role.finish(call, Result.INTERRUPTED, null, 0));
                    } catch (ExecutionException failure) {
                        waitResult.completeExceptionally(failure);
                    }
                });
                try {
                    await(waiting);
                    waiter.interrupt();
                    var terminal = waitResult.get(5, TimeUnit.SECONDS);
                    assertEquals(new Outcome(Result.INTERRUPTED, ExecutionEvidence.UNKNOWN), terminal);
                    assertEquals(READ_ENVELOPE + frame.header().frameLength(), network.ledger.held());
                    peer.mailbox.requestDrain();
                    assertEquals(1, peer.readRequest(frame.header().frameLength()));
                    until(() -> frame.outcome().isPresent());
                    until(() -> network.ledger.held() == READ_ENVELOPE);
                    assertSame(terminal, role.finish(call, Result.SUCCESS, call.generation, 1));
                } finally {
                    waiter.interrupt();
                    assertTrue(waiter.join(java.time.Duration.ofSeconds(5)));
                }
            }
        }
    }

    @Test void fullRealMailboxRejectsSecondHandoffWithoutPublishingItsFrame() throws Exception {
        var role = new Role(new Clock());
        try (var network = new Network(new Ledger(32_768)); var peer = network.connect(1)) {
            var generation = role.publish(peer);
            var first = role.register(generation, 1);
            var second = role.register(generation, 2);
            try (var queued = peer.mailbox.prepare(network.request(1), RUNNING);
                 var rejected = peer.mailbox.prepare(network.request(2), RUNNING)) {
                assertEquals(TxMailbox.Admission.ACCEPTED, role.submit(first, queued));
                assertEquals(TxMailbox.Admission.FULL, role.submit(second, rejected));
                assertFalse(second.committed);
                var terminal = role.finish(second, Result.INTERRUPTED, null, 0);
                assertEquals(new Outcome(Result.INTERRUPTED, ExecutionEvidence.NOT_EXECUTED), terminal);
                assertEquals(2, network.writes.outstanding());
                rejected.close();
                assertEquals(1, network.writes.outstanding());
                peer.mailbox.requestDrain();
                assertEquals(1, peer.readRequest(queued.header().frameLength()));
                until(() -> network.ledger.held() == READ_ENVELOPE);
                assertSame(terminal, role.finish(second, Result.SUCCESS, generation, 2));
                assertEquals(0, network.writes.outstanding());
            }
        }
    }

    @Test void finalSampleThroughRealHandoffAndClosingHaveOneOrder() throws Exception {
        var clock = new Clock();
        var role = new Role(clock);
        try (var network = new Network(new Ledger(32_768)); var peer = network.connect()) {
            var call = role.register(role.publish(peer), 1);
            var sampled = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            var closing = new CountDownLatch(1);
            var executor = Executors.newFixedThreadPool(2);
            try (var frame = peer.mailbox.prepare(network.request(1), RUNNING)) {
                clock.onSample.set(() -> { sampled.countDown(); await(resume); });
                var send = executor.submit(() -> role.submit(call, frame));
                await(sampled);
                clock.now.set(1_000_000);
                var close = executor.submit(() -> { closing.countDown(); return role.beginClose(); });
                await(closing);
                until(() -> role.gate.hasQueuedThreads());
                assertFalse(close.isDone());
                resume.countDown();
                assertEquals(TxMailbox.Admission.ACCEPTED, send.get(5, TimeUnit.SECONDS));
                close.get(5, TimeUnit.SECONDS);
                var terminal = role.finish(call, Result.CLOSING, null, 0);
                assertEquals(new Outcome(Result.TIMEOUT, ExecutionEvidence.UNKNOWN), terminal);
                assertEquals(READ_ENVELOPE + frame.header().frameLength(), network.ledger.held());
                peer.mailbox.requestDrain();
                assertEquals(1, peer.readRequest(frame.header().frameLength()));
                until(() -> frame.outcome().isPresent());
                assertEquals(PreparedWrite.Outcome.WRITTEN, frame.outcome().orElseThrow());
                assertSame(terminal, role.finish(call, Result.DISCONNECTED, null, 0));
                assertEquals(READ_ENVELOPE, network.ledger.held());
            } finally {
                resume.countDown();
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test void closeOrInterruptBeforeHandoffKeepsTheOriginalOwner() throws Exception {
        for (var ending : List.of(Result.CLOSING, Result.INTERRUPTED, Result.TIMEOUT)) {
            var clock = new Clock();
            var role = new Role(clock);
            try (var network = new Network(new Ledger(32_768)); var peer = network.connect()) {
                var call = role.register(role.publish(peer), 1);
                try (var frame = peer.mailbox.prepare(network.request(1), RUNNING)) {
                    if (ending == Result.CLOSING) role.beginClose();
                    if (ending == Result.TIMEOUT) clock.now.set(1_000_000);
                    if (ending != Result.TIMEOUT) role.finish(call, ending, null, 0);
                    assertEquals(ending == Result.TIMEOUT ? TxMailbox.Admission.EXPIRED : TxMailbox.Admission.CLOSED,
                            role.submit(call, frame));
                    assertEquals(new Outcome(ending, ExecutionEvidence.NOT_EXECUTED),
                            role.finish(call, ending, null, 0));
                    assertTrue(frame.outcome().isEmpty());
                    assertEquals(1, network.writes.outstanding());
                }
                assertEquals(0, network.writes.outstanding());
                assertEquals(READ_ENVELOPE, network.ledger.held());
            }
        }
    }

    @Test void fastSocketResponseRecoveryMustBeatDeadlineAndClose() throws Exception {
        for (var ending : List.of(Result.SUCCESS, Result.TIMEOUT, Result.CLOSING)) {
            var clock = new Clock();
            var role = new Role(clock);
            try (var network = new Network(new Ledger(32_768)); var peer = network.connect()) {
                var generation = role.publish(peer);
                var call = role.register(generation, 1);
                sendRequest(role, call, peer, network);
                peer.send(network.replyBytes(1));
                try (var received = network.receive().frame()) {
                    assertTrue(role.matches(call, generation, received));
                    if (ending == Result.TIMEOUT) clock.now.set(1_000_000);
                    if (ending == Result.CLOSING) role.beginClose();
                    network.recover(received);
                    var terminal = role.finish(call, Result.SUCCESS, generation, 1);
                    assertEquals(ending, terminal.result());
                    assertSame(terminal, role.finish(call, Result.DISCONNECTED, null, 0));
                    assertFalse(role.matches(call, generation, received));
                }
            }
        }
    }

    @Test void retiredGenerationCanFinishExistingIdButItsFeedbackCannotAffectReplacement() throws Exception {
        var role = new Role(new Clock());
        try (var network = new Network(new Ledger(32_768)); var old = network.connect(); var replacement = network.connect()) {
            var former = role.publish(old);
            var invalidated = role.observeInactive(former, () -> {});
            var oldCall = role.register(former, 1);
            var doomed = role.register(former, 2);
            role.retire(former);
            assertNull(role.register(former, 3));
            var current = role.publish(replacement);
            var newCall = role.register(current, 1);
            sendRequest(role, oldCall, old, network);
            sendRequest(role, newCall, replacement, network);
            old.send(network.replyBytes(1));
            var delayed = network.receive();
            try (var response = delayed.frame()) {
                assertSame(old.channel, delayed.channel());
                assertFalse(role.matches(newCall, former, response));
                assertNull(role.finish(newCall, Result.SUCCESS, former, 1));
                assertTrue(role.matches(oldCall, former, response));
                network.recover(response);
                assertEquals(Result.SUCCESS, role.finish(oldCall, Result.SUCCESS, former, 1).result());
            }
            old.socket.close();
            assertEquals(1, invalidated.get(5, TimeUnit.SECONDS));
            try (var frame = old.mailbox.prepare(network.request(2), RUNNING)) {
                assertEquals(TxMailbox.Admission.CLOSED, role.submit(doomed, frame));
            }
            assertEquals(new Outcome(Result.DISCONNECTED, ExecutionEvidence.NOT_EXECUTED), doomed.outcome);
            assertSame(current, role.current);
            assertTrue(replacement.channel.isActive());
            replacement.send(network.replyBytes(1));
            var live = network.receive();
            try (var response = live.frame()) {
                assertSame(replacement.channel, live.channel());
                assertTrue(role.matches(newCall, current, response));
                network.recover(response);
                assertEquals(Result.SUCCESS, role.finish(newCall, Result.SUCCESS, current, 1).result());
            }
        }
    }

    @Test void physicalSocketCloseCanPrecedeHandoffWhileLogicalInvalidationWaits() throws Exception {
        var clock = new Clock();
        var role = new Role(clock);
        try (var network = new Network(new Ledger(32_768)); var peer = network.connect()) {
            var generation = role.publish(peer);
            var invalidated = role.observeInactive(generation, () -> {});
            var call = role.register(generation, 1);
            var sampled = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            var executor = Executors.newSingleThreadExecutor();
            try (var frame = peer.mailbox.prepare(network.request(1), RUNNING)) {
                clock.onSample.set(() -> { sampled.countDown(); await(resume); });
                var send = executor.submit(() -> role.submit(call, frame));
                await(sampled);
                peer.channel.close();
                assertTrue(peer.channel.closeFuture().await(5, TimeUnit.SECONDS));
                assertFalse(peer.channel.isActive());
                resume.countDown();
                assertEquals(TxMailbox.Admission.ACCEPTED, send.get(5, TimeUnit.SECONDS));
                assertEquals(1, invalidated.get(5, TimeUnit.SECONDS));
                assertEquals(new Outcome(Result.DISCONNECTED, ExecutionEvidence.UNKNOWN), call.outcome);
                assertEquals(-1, peer.socket.getInputStream().read());
                until(() -> frame.outcome().isPresent() && network.ledger.held() == 0);
                assertEquals(PreparedWrite.Outcome.CLOSED, frame.outcome().orElseThrow());
                System.out.println("G1 closeFuture done before handoff; logical invalidation after handoff; peer got EOF");
            } finally {
                resume.countDown();
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test void nettyInactiveDetachesWaitersBeforeTerminalAndDoesNotHoldTheRoleGate() throws Exception {
        var clock = new Clock();
        var role = new Role(clock);
        try (var network = new Network(new Ledger(32_768)); var peer = network.connect()) {
            var generation = role.publish(peer);
            var call = role.register(generation, 1);
            var completed = role.register(generation, 2);
            var detached = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            var invalidated = role.observeInactive(generation, () -> { detached.countDown(); await(resume); });
            try (var frame = peer.mailbox.prepare(network.request(1), RUNNING)) {
                sendRequest(role, completed, peer, network);
                peer.send(network.replyBytes(2));
                try (var reply = network.receive().frame()) {
                    assertTrue(role.matches(completed, generation, reply));
                    network.recover(reply);
                    assertEquals(Result.SUCCESS, role.finish(completed, Result.SUCCESS, generation, 2).result());
                }
                peer.socket.close();
                await(detached);
                assertFalse(invalidated.isDone());
                assertEquals(0, generation.pending.size());
                assertNull(role.current);
                assertNull(role.register(generation, 3));
                assertEquals(TxMailbox.Admission.CLOSED, role.submit(call, frame));
                assertNull(call.outcome);
                role.beginClose();
                clock.now.set(1_000_000);
                resume.countDown();
                assertEquals(1, invalidated.get(5, TimeUnit.SECONDS));
                assertEquals(new Outcome(Result.TIMEOUT, ExecutionEvidence.NOT_EXECUTED), call.outcome);
                assertEquals(Result.SUCCESS, completed.outcome.result());
            } finally { resume.countDown(); }
        }
    }

    @Test void responseClaimedBeforeNettyInactiveCanRecoverUnderTheOriginalDeadline() throws Exception {
        for (var ending : List.of(Result.SUCCESS, Result.TIMEOUT, Result.CLOSING)) {
            var clock = new Clock();
            var role = new Role(clock);
            try (var network = new Network(new Ledger(32_768)); var peer = network.connect()) {
                var generation = role.publish(peer);
                var invalidated = role.observeInactive(generation, () -> {});
                var call = role.register(generation, 1);
                sendRequest(role, call, peer, network);
                peer.send(network.replyBytes(1));
                var received = network.receive();
                try (var frame = received.frame()) {
                    assertSame(peer.channel, received.channel());
                    assertTrue(role.claimResponse(call, generation, frame));
                    peer.socket.close();
                    assertEquals(1, invalidated.get(5, TimeUnit.SECONDS));
                    assertEquals(0, generation.pending.size());
                    assertNull(call.outcome);
                    assertFalse(role.claimResponse(call, generation, frame));
                    if (ending == Result.TIMEOUT) clock.now.set(1_000_000);
                    if (ending == Result.CLOSING) role.beginClose();
                    network.recover(frame);
                    var result = role.finish(call, Result.SUCCESS, generation, frame.header().requestId());
                    assertEquals(ending, result.result());
                    assertSame(result, role.finish(call, Result.DISCONNECTED, null, 0));
                }
            }
        }
    }

    @Test void delayedWakeRequestLeavesAcceptedWorkPendingOnAHealthyLoop() throws Exception {
        var role = new Role(new Clock());
        try (var network = new Network(new Ledger(32_768)); var peer = network.connect()) {
            var call = role.register(role.publish(peer), 1);
            try (var frame = peer.mailbox.prepare(network.request(1), RUNNING)) {
                assertEquals(TxMailbox.Admission.ACCEPTED, role.submit(call, frame));
                peer.channel.eventLoop().submit(() -> {}).get(5, TimeUnit.SECONDS);
                assertTrue(peer.channel.isWritable());
                assertTrue(frame.outcome().isEmpty());
                assertEquals(1, network.writes.outstanding());
                peer.mailbox.requestDrain();
                assertEquals(1, peer.readRequest(frame.header().frameLength()));
                until(() -> network.writes.outstanding() == 0);
            }
        }
    }

    @Test void pendingTasksIncludesTailButOmitsARegisteredFutureTimer() throws Exception {
        try (var network = new Network(new Ledger(32_768)); var peer = network.connect()) {
            var loop = (SingleThreadIoEventLoop) peer.channel.eventLoop();
            var timer = loop.submit(() -> {
                int baseline = loop.pendingTasks();
                var scheduled = loop.schedule(() -> fail("Timer must be cancelled"), 1, TimeUnit.MINUTES);
                assertFalse(scheduled.isDone());
                assertEquals(baseline, loop.pendingTasks());
                return scheduled;
            }).get(5, TimeUnit.SECONDS);
            var enter = new CountDownLatch(1);
            var proceed = new CountDownLatch(1);
            var ran = new CountDownLatch(1);
            try {
                loop.execute(() -> { enter.countDown(); await(proceed); });
                await(enter);
                int baseline = loop.pendingTasks();
                loop.executeAfterEventLoopIteration(ran::countDown);
                assertEquals(baseline + 1, loop.pendingTasks());
                assertFalse(timer.isDone());
                proceed.countDown();
                await(ran);
                assertTrue(loop.submit(() -> timer.cancel(false)).get(5, TimeUnit.SECONDS));
                assertTrue(timer.isCancelled());
                System.out.println("G3 task probe: tail pending delta=1, registered future timer delta=0");
            } finally { proceed.countDown(); }
        }
    }

    @Test void queuedWakeDuringShutdownAndLateFrameReleaseRemainAccounted() throws Exception {
        var ledger = new Ledger(32_768);
        var clock = new Clock();
        var role = new Role(clock);
        try (var network = new Network(ledger); var peer = network.connect()) {
            var call = role.register(role.publish(peer), 1);
            peer.send(network.replyBytes(8));
            try (var received = network.receive().frame(); var frame = peer.mailbox.prepare(network.request(1), RUNNING)) {
                var proceed = new CountDownLatch(1);
                var busy = new CountDownLatch(1);
                var ordinaryBusy = new CountDownLatch(1);
                var ordinaryProceed = new CountDownLatch(1);
                var ordinary = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
                var loop = (SingleThreadIoEventLoop) peer.channel.eventLoop();
                try {
                    ordinary.execute(() -> { ordinaryBusy.countDown(); await(ordinaryProceed); });
                    await(ordinaryBusy);
                    ordinary.execute(() -> {});
                    assertThrows(RejectedExecutionException.class, () -> ordinary.execute(() -> {}));
                    loop.execute(() -> { busy.countDown(); await(proceed); });
                    await(busy);
                    int before = loop.pendingTasks();
                    assertEquals(TxMailbox.Admission.ACCEPTED, role.submit(call, frame));
                    for (int i = 0; i < 32; i++) peer.mailbox.requestDrain();
                    assertEquals(before + 1, loop.pendingTasks());
                    var owner = role.beginClose();
                    network.endpoint.close();
                    assertTrue(loop.isShuttingDown());
                    clock.now.addAndGet(1_000_000);
                    assertTrue(owner.deadline().expired());
                    assertEquals(Result.TIMEOUT, role.finish(call, Result.CLOSING, null, 0).result());
                    assertEquals(1, network.writes.outstanding());
                    assertFalse(network.endpoint.terminationFuture().isDone());
                    assertEquals(READ_ENVELOPE + received.header().frameLength() + frame.header().frameLength(), ledger.held());
                    int local = network.writes.outstanding() + (peer.channel.isOpen() ? 1 : 0) + 1;
                    var report = role.lifecycle.finishClose(owner, new CleanupReport(local, 1));
                    assertEquals(3, report.remainingLocalResponsibilities());
                    proceed.countDown();
                    assertTrue(network.endpoint.terminationFuture().await(5, TimeUnit.SECONDS));
                    assertTrue(frame.outcome().isPresent());
                    assertEquals(0, network.writes.outstanding());
                    assertEquals(received.header().frameLength(), ledger.held());
                    received.close();
                    assertEquals(0, ledger.held());
                    assertSame(report, role.lifecycle.finishClose(owner, new CleanupReport(0, 0)));
                    System.out.printf("G3 wake delta=1, close responsibilities=%d, late release completed, pending=%d%n",
                            report.remainingLocalResponsibilities(), loop.pendingTasks());
                } finally {
                    proceed.countDown();
                    ordinaryProceed.countDown();
                    ordinary.shutdown();
                    assertTrue(ordinary.awaitTermination(5, TimeUnit.SECONDS));
                }
            }
        }
    }

    @Test void sharedLedgerAccountsConnectionsPartialAndFullReadEncodingAndDirectWrite() throws Exception {
        int overlap;
        byte[] inbound;
        try (var measure = new Network(new Ledger(32_768))) {
            try (var sample = measure.reply(7, "span")) {
                overlap = measure.ledger.held() + sample.header().frameLength();
            }
            inbound = measure.valueBytes(9, "data");
        }
        for (int delta : new int[]{-1, 0}) {
            int readBase = 2 * READ_ENVELOPE + 2 * inbound.length;
            int limit = readBase + overlap + delta;
            var ledger = new Ledger(limit);
            try (var network = new Network(ledger); var first = network.connect(); var second = network.connect()) {
                first.send(inbound);
                try (var delivered = network.receive().frame()) {
                    second.send(Arrays.copyOf(inbound, HEADER + 1));
                    until(() -> ledger.held() == readBase);
                    assertThrows(IllegalStateException.class, network::connect);
                    try (var pending = first.mailbox.prepare(network.reply(7, "span"), RUNNING)) {
                        if (delta < 0) {
                            assertNull(pending);
                            assertEquals(readBase, ledger.held());
                        } else {
                            assertNotNull(pending);
                            assertEquals(limit, ledger.peak());
                            assertEquals(readBase + pending.header().frameLength(), ledger.held());
                        }
                    }
                    if (delta < 0) {
                        second.send(Arrays.copyOfRange(inbound, HEADER + 1, inbound.length));
                        try (var completed = network.receive().frame()) {
                            assertEquals(inbound.length, completed.header().frameLength());
                        }
                        try (var retried = first.mailbox.prepare(network.reply(7, "span"), RUNNING)) {
                            assertNotNull(retried);
                        }
                    }
                    network.endpoint.close();
                    assertTrue(network.endpoint.terminationFuture().await(5, TimeUnit.SECONDS));
                    assertEquals(delivered.header().frameLength(), ledger.held());
                    System.out.printf("G3 ledger limit=%d, peak=%d, residual=%d%n", limit, ledger.peak(), ledger.held());
                }
                assertEquals(0, ledger.held());
            }
        }
    }

    private static void sendRequest(Role role, Attempt call, Peer peer, Network network) throws Exception {
        try (var frame = peer.mailbox.prepare(network.request(call.id), RUNNING)) {
            assertEquals(TxMailbox.Admission.ACCEPTED, role.submit(call, frame));
            peer.mailbox.requestDrain();
            assertEquals(call.id, peer.readRequest(frame.header().frameLength()));
        }
    }

    private enum Result { SUCCESS, TIMEOUT, CLOSING, INTERRUPTED, DISCONNECTED }

    private record Outcome(Result result, ExecutionEvidence evidence) {}

    private static final class Clock implements NanoClock {
        final AtomicLong now = new AtomicLong();
        final AtomicReference<Runnable> onSample = new AtomicReference<>();

        @Override public long nanoTime() {
            long value = now.get();
            Runnable hook = onSample.getAndSet(null);
            if (hook != null) hook.run();
            return value;
        }
    }

    private static final class Generation {
        final Peer peer;
        Map<Long, Attempt> pending = new HashMap<>();
        long lastId;
        boolean retired;
        boolean invalid;

        Generation(Peer peer) { this.peer = peer; }
    }

    private static final class Attempt {
        final Generation generation;
        final long id;
        final Deadline deadline;
        boolean committed;
        boolean responseClaimed;
        Outcome outcome;

        Attempt(Generation generation, long id, Deadline deadline) {
            this.generation = generation;
            this.id = id;
            this.deadline = deadline;
        }
    }

    // 隔离夹具只表达本轮边界。角色、调用、地址槽之间使用固定锁序。
    private static final class Role {
        private final ReentrantReadWriteLock gate = new ReentrantReadWriteLock();
        private final Object slot = new Object();
        private final Clock clock;
        final LifecycleModel lifecycle;
        Generation current;

        Role(Clock clock) {
            this.clock = clock;
            lifecycle = new LifecycleModel(clock, new LifecycleConfig(100, 10, 1));
            assertTrue(lifecycle.finishStart(lifecycle.beginStart(), null));
        }

        Generation publish(Peer peer) {
            synchronized (slot) {
                current = new Generation(peer);
                return current;
            }
        }

        Attempt register(Generation generation, long id) {
            var read = gate.readLock();
            read.lock();
            try {
                synchronized (slot) {
                    if (lifecycle.state() != LifecycleState.RUNNING || generation != current
                            || generation.retired || generation.invalid || id <= generation.lastId) return null;
                    var attempt = new Attempt(generation, id, Deadline.afterMillis(clock, 1));
                    generation.pending.put(id, attempt);
                    generation.lastId = id;
                    return attempt;
                }
            } finally { read.unlock(); }
        }

        void retire(Generation generation) {
            synchronized (slot) { generation.retired = true; }
        }

        CompletableFuture<Integer> observeInactive(Generation generation, Runnable afterDetach) throws Exception {
            var invalidated = new CompletableFuture<Integer>();
            var channel = generation.peer.channel;
            channel.eventLoop().submit(() -> channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                @Override public void channelInactive(ChannelHandlerContext context) {
                    try {
                        Map<Long, Attempt> detached = detach(generation);
                        afterDetach.run();
                        for (var call : detached.values()) finish(call, Result.DISCONNECTED, null, 0);
                        invalidated.complete(detached.size());
                    } catch (RuntimeException | AssertionError failure) {
                        invalidated.completeExceptionally(failure);
                    } finally { context.fireChannelInactive(); }
                }
            })).get(5, TimeUnit.SECONDS);
            return invalidated;
        }

        private Map<Long, Attempt> detach(Generation generation) {
            var read = gate.readLock();
            read.lock();
            try {
                synchronized (slot) {
                    if (generation.invalid) return Map.of();
                    generation.invalid = true;
                    if (current == generation) current = null;
                    var detached = generation.pending;
                    generation.pending = Map.of();
                    return detached;
                }
            } finally { read.unlock(); }
        }

        CloseRequest beginClose() {
            var write = gate.writeLock();
            write.lock();
            try { return lifecycle.beginClose(); }
            finally { write.unlock(); }
        }

        TxMailbox.Admission submit(Attempt call, PreparedWrite frame) {
            var read = gate.readLock();
            read.lock();
            try {
                synchronized (call) {
                    synchronized (slot) {
                        if (lifecycle.state() != LifecycleState.RUNNING || call.outcome != null || call.committed
                                || call.generation.pending.get(call.id) != call
                                || call.generation.invalid || call.id != frame.header().requestId()) {
                            return TxMailbox.Admission.CLOSED;
                        }
                        var result = call.generation.peer.mailbox.tryAdmit(frame, call.deadline);
                        if (result == TxMailbox.Admission.ACCEPTED) call.committed = true;
                        return result;
                    }
                }
            } finally { read.unlock(); }
        }

        boolean matches(Attempt call, Generation origin, FrameLease response) {
            synchronized (call) {
                synchronized (slot) {
                    return matchesLocked(call, origin, response);
                }
            }
        }

        private boolean matchesLocked(Attempt call, Generation origin, FrameLease response) {
            return call.outcome == null && call.committed && origin == call.generation && !origin.invalid
                    && origin.pending.get(response.header().requestId()) == call
                    && response.header().kind() == WireProtocol.RESPONSE
                    && response.header().encoding() == WireProtocol.JSON;
        }

        boolean claimResponse(Attempt call, Generation origin, FrameLease response) {
            var read = gate.readLock();
            read.lock();
            try {
                synchronized (call) {
                    synchronized (slot) {
                        if (call.responseClaimed || lifecycle.state() != LifecycleState.RUNNING
                                || call.deadline.expired() || !matchesLocked(call, origin, response)) return false;
                        call.responseClaimed = true;
                        return true;
                    }
                }
            } finally { read.unlock(); }
        }

        Outcome finish(Attempt call, Result observed, Generation origin, long id) {
            var read = gate.readLock();
            read.lock();
            try {
                synchronized (call) {
                    synchronized (slot) {
                        if (call.outcome != null) return call.outcome;
                        if (observed == Result.SUCCESS && (!call.committed || origin != call.generation
                                || id != call.id || (origin.invalid && !call.responseClaimed))) return null;
                        boolean expired = call.deadline.expired();
                        boolean closing = lifecycle.state() != LifecycleState.RUNNING;
                        if (observed == Result.DISCONNECTED && call.responseClaimed && !expired && !closing) return null;
                        Result terminal = expired ? Result.TIMEOUT : closing ? Result.CLOSING : observed;
                        var evidence = terminal == Result.SUCCESS ? ExecutionEvidence.ENTERED
                                : call.committed ? ExecutionEvidence.UNKNOWN : ExecutionEvidence.NOT_EXECUTED;
                        call.outcome = new Outcome(terminal, evidence);
                        if (!call.generation.invalid) call.generation.pending.remove(call.id, call);
                        return call.outcome;
                    }
                }
            } finally { read.unlock(); }
        }
    }

    private record Received(NioSocketChannel channel, FrameLease frame) {}

    private static final class Network implements AutoCloseable {
        final Ledger ledger;
        final WriteAdmission writes;
        final NioEndpoint endpoint;
        private final ServerSocket listener;
        private final BlockingQueue<Received> inbound = new ArrayBlockingQueue<>(2);
        private final CodecAssembly codec = CodecAssembly.openDefault(SerializationConfig.defaults());
        private final ProtocolAssembly protocol = new ProtocolAssembly(CONFIG, codec);
        private final MethodCatalog catalog = MethodCatalog.inspect(Api.class);
        private final ProtocolAssembly.PreparedService service = protocol.prepare(catalog);
        private final ServiceMethod ping = catalog.find(new MethodSignature("ping", List.of())).orElseThrow();
        private final ServiceMethod echo = catalog.find(new MethodSignature("echo", List.of())).orElseThrow();

        Network(Ledger ledger) throws Exception {
            this.ledger = ledger;
            writes = new WriteAdmission(2, ledger);
            listener = new ServerSocket();
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            listener.setSoTimeout(5000);
            endpoint = NioEndpoint.open(CONFIG, false, 1, 2, 2, ledger,
                    (channel, frame) -> inbound.offer(new Received((NioSocketChannel) channel, frame)));
        }

        Peer connect() throws Exception {
            return connect(2);
        }

        Peer connect(int mailboxSlots) throws Exception {
            var connection = endpoint.connect((InetSocketAddress) listener.getLocalSocketAddress(), 2000);
            assertTrue(connection.await(5, TimeUnit.SECONDS));
            assertTrue(connection.isSuccess());
            var channel = (NioSocketChannel) connection.channel();
            var socket = listener.accept();
            socket.setSoTimeout(5000);
            var mailbox = channel.eventLoop().submit(() -> TxMailbox.attach(channel, mailboxSlots, writes)).get(5, TimeUnit.SECONDS);
            return new Peer(socket, channel, mailbox);
        }

        OutboundFrame request(long id) throws CodecFailure {
            return protocol.writeArguments(service, ping, id, new Object[0], ledger, RUNNING);
        }

        OutboundFrame reply(long id, String value) throws CodecFailure {
            return protocol.writeValue(service, echo, id, value, ledger, RUNNING);
        }

        byte[] valueBytes(long id, String value) throws CodecFailure {
            try (var frame = reply(id, value)) { return bytes(frame); }
        }

        byte[] replyBytes(long id) throws CodecFailure {
            try (var frame = protocol.writeVoid(service, ping, id)) { return bytes(frame); }
        }

        private static byte[] bytes(OutboundFrame frame) {
            var buffer = ByteBuffer.allocate(frame.header().frameLength());
            frame.writeTo(buffer);
            return buffer.array();
        }

        Received receive() throws InterruptedException {
            var item = inbound.poll(5, TimeUnit.SECONDS);
            assertNotNull(item);
            return item;
        }

        void recover(FrameLease frame) {
            byte[] data = frame.borrowBytes();
            protocol.readVoid(service, ping, data, 0, data.length);
        }

        @Override public void close() throws Exception {
            endpoint.close();
            try {
                assertTrue(endpoint.terminationFuture().await(5, TimeUnit.SECONDS));
                Received leftover;
                while ((leftover = inbound.poll()) != null) leftover.frame.close();
            } finally {
                try { listener.close(); } finally { codec.close(); }
            }
        }
    }

    private record Peer(Socket socket, NioSocketChannel channel, TxMailbox mailbox) implements AutoCloseable {
        void send(byte[] data) throws Exception { socket.getOutputStream().write(data); }

        long readRequest(int size) throws Exception {
            byte[] data = socket.getInputStream().readNBytes(size);
            assertEquals(size, data.length);
            return WIRE.readHeader(ByteBuffer.wrap(data)).requestId();
        }

        @Override public void close() throws Exception {
            mailbox.close();
            socket.close();
        }
    }

    private static final class Ledger implements ByteCapacity {
        private final int limit;
        private int held;
        private int peak;

        Ledger(int limit) { this.limit = limit; }

        @Override public synchronized Reservation tryAcquire(int bytes) {
            if (bytes > limit - held) return null;
            held += bytes;
            peak = Math.max(peak, held);
            return new Reservation() {
                private boolean released;

                @Override public void release() {
                    synchronized (Ledger.this) {
                        assertFalse(released);
                        released = true;
                        held -= bytes;
                        assertTrue(held >= 0);
                    }
                }
            };
        }

        synchronized int held() { return held; }
        synchronized int peak() { return peak; }
    }

    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }

    private static void until(BooleanSupplier condition) throws InterruptedException {
        var deadline = Deadline.afterMillis(NanoClock.SYSTEM, 5000);
        while (!condition.getAsBoolean() && !deadline.expired()) Thread.sleep(2);
        assertTrue(condition.getAsBoolean());
    }
}
