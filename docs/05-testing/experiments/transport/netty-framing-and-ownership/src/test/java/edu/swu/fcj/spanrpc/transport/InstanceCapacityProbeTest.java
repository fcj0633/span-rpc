package edu.swu.fcj.spanrpc.transport;

import edu.swu.fcj.spanrpc.codec.ByteCapacity;
import edu.swu.fcj.spanrpc.codec.CodecAssembly;
import edu.swu.fcj.spanrpc.codec.CodecFailure;
import edu.swu.fcj.spanrpc.config.SerializationConfig;
import edu.swu.fcj.spanrpc.config.TransportConfig;
import edu.swu.fcj.spanrpc.config.LifecycleConfig;
import edu.swu.fcj.spanrpc.error.RpcErrorCode;
import edu.swu.fcj.spanrpc.lifecycle.CleanupReport;
import edu.swu.fcj.spanrpc.lifecycle.LifecycleModel;
import edu.swu.fcj.spanrpc.model.MethodCatalog;
import edu.swu.fcj.spanrpc.model.MethodSignature;
import edu.swu.fcj.spanrpc.model.ServiceMethod;
import edu.swu.fcj.spanrpc.protocol.OutboundFrame;
import edu.swu.fcj.spanrpc.protocol.ProtocolAssembly;
import edu.swu.fcj.spanrpc.protocol.WireProtocol;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;
import io.netty.channel.IoEventLoop;
import io.netty.channel.IoEventLoopGroup;
import io.netty.channel.IoHandlerFactory;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SingleThreadIoEventLoop;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.util.concurrent.AbstractScheduledEventExecutor;
import io.netty.util.concurrent.RejectedExecutionHandlers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(25)
public class InstanceCapacityProbeTest {
    private static final TransportConfig CONFIG = new TransportConfig(1 << 20, 10_000);
    private static final int HEADER = WireProtocol.HEADER_BYTES;
    private static final BooleanSupplier RUNNING = () -> false;

    public interface Api { String echo(); }

    public interface DtoApi {
        ProbeValue result();
        void done();
    }

    public static final class ProbeValue {
        private static final ThreadLocal<Runnable> ON_SET = new ThreadLocal<>();
        private String name;

        public String getName() { return name; }

        public void setName(String name) {
            Runnable hook = ON_SET.get();
            if (hook != null) hook.run();
            this.name = name;
        }
    }

    @Test void registrationWakeTailAndTimerCancellationAreCountedSeparately() throws Exception {
        try (var fixture = new Fixture()) {
            var loop = fixture.loop;
            fixture.socket.getOutputStream().write(Arrays.copyOf(fixture.bytes(9, "timer"), HEADER + 1));
            until(() -> fixture.ledger.held() > NioEndpoint.CONNECTION_BYTES);
            var timer = loop.submit(() -> {
                assertEquals(1, loop.scheduledCount());
                return loop.schedule(() -> fail("Call timer must be cancelled"), 1, TimeUnit.MINUTES);
            }).get(5, TimeUnit.SECONDS);

            var running = new CountDownLatch(1);
            var proceed = new CountDownLatch(1);
            var tailDone = new CountDownLatch(1);
            try (var write = fixture.mailbox.prepare(fixture.reply(1, "write"), RUNNING)) {
                loop.execute(() -> { running.countDown(); await(proceed); });
                await(running);
                var held = Counts.read(loop);
                assertEquals(new Counts(0, 0, 2), held);
                assertEquals(TxMailbox.Admission.ACCEPTED, fixture.mailbox.tryAdmit(write,
                        Deadline.afterMillis(NanoClock.SYSTEM, 5000)));
                for (int i = 0; i < 16; i++) fixture.mailbox.requestDrain();
                assertEquals(new Counts(1, 0, 2), Counts.read(loop));

                var registration = fixture.endpoint.connect(fixture.address, 2000);
                assertFalse(registration.isDone());
                assertEquals(new Counts(2, 0, 2), Counts.read(loop));
                loop.executeAfterEventLoopIteration(tailDone::countDown);
                assertEquals(new Counts(2, 1, 2), Counts.read(loop));
                assertTrue(timer.cancel(false));
                assertTrue(timer.isCancelled());
                var pending = Counts.read(loop);
                assertEquals(new Counts(3, 1, 2), pending);

                proceed.countDown();
                await(tailDone);
                until(registration::isDone);
                assertTrue(registration.isSuccess());
                assertEquals(write.header().frameLength(), fixture.socket.getInputStream()
                        .readNBytes(write.header().frameLength()).length);
                loop.submit(() -> assertEquals(1, loop.scheduledCount())).get(5, TimeUnit.SECONDS);
                fixture.endpoint.close();
                assertTrue(fixture.endpoint.terminationFuture().await(5, TimeUnit.SECONDS));
                assertEquals(new Counts(0, 0, 0), Counts.read(loop));
                assertEquals(0, fixture.writes.outstanding());
                assertEquals(0, fixture.ledger.held());
                System.out.printf("G3 registered tasks: paused=%s, pending=%s, terminated=%s%n",
                        held, pending, Counts.read(loop));
            } finally { proceed.countDown(); }
        }
    }

    @Test void comparePhysicalQueueCapWithOneSlotReservedForActualChannelClose() throws Exception {
        for (int ordinaryLimit : new int[]{4, 3}) {
            try (var fixture = new Fixture()) {
                var loop = fixture.loop;
                var running = new CountDownLatch(1);
                var proceed = new CountDownLatch(1);
                try {
                    loop.execute(() -> { running.countDown(); await(proceed); });
                    await(running);
                    for (int i = 0; i < ordinaryLimit; i++) loop.execute(() -> {});
                    for (int i = 0; i < 2; i++) loop.executeAfterEventLoopIteration(() -> {});
                    assertEquals(new Counts(ordinaryLimit, 2, 0), Counts.read(loop));
                    assertThrows(RejectedExecutionException.class, () -> loop.executeAfterEventLoopIteration(() -> {}));
                    var close = fixture.channel.close();
                    assertEquals(new Counts(4, 2, 0), Counts.read(loop));
                    assertThrows(RejectedExecutionException.class, () -> loop.execute(() -> {}));
                    assertTrue(fixture.channel.isOpen());
                    assertEquals(NioEndpoint.CONNECTION_BYTES, fixture.ledger.held());
                    if (ordinaryLimit == 4) {
                        assertTrue(close.isDone());
                        assertInstanceOf(RejectedExecutionException.class, close.cause());
                        proceed.countDown();
                        until(() -> loop.pendingTasks() == 0);
                        close = fixture.channel.close();
                    } else {
                        assertFalse(close.isDone());
                        proceed.countDown();
                    }
                    assertTrue(close.await(5, TimeUnit.SECONDS));
                    assertTrue(close.isSuccess());
                    until(() -> fixture.ledger.held() == 0);
                } finally { proceed.countDown(); }
            }
        }
        System.out.println("G3 stock close rejected at main=4, tail=2; with 1 main slot reserved, close was admitted");
    }

    @Test void actualRecoveryWorkValuesAndDeliveryKeepSlotsAcrossShutdown() throws Exception {
        try (var fixture = new Fixture()) {
            var slots = new StageSlots(2, 3, 3);
            var workers = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
            var ready = new ArrayBlockingQueue<Delivery>(3);
            var started = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            try {
                var completed = slots.tryAdmit();
                try (var source = fixture.receive(1, "ready")) {
                    workers.submit(() -> ready.add(new Delivery(fixture.decode(source), completed)))
                            .get(5, TimeUnit.SECONDS);
                    completed.workDone();
                }
                var running = slots.tryAdmit();
                var input = fixture.receive(2, "running");
                var runningJob = workers.submit(() -> {
                    try (input) {
                        started.countDown();
                        await(resume);
                        assertEquals("running", fixture.decode(input));
                    } finally {
                        running.workDone();
                        running.dispose();
                    }
                    return null;
                });
                await(started);
                var queued = slots.tryAdmit();
                try (var waiting = fixture.receive(3, "queued")) {
                    Runnable job = () -> {
                        try (waiting) { fail("Queued frame must be removed before execution: " + waiting.header()); }
                        finally {
                            queued.workDone();
                            queued.dispose();
                        }
                    };
                    workers.execute(job);
                    assertEquals(1, workers.getQueue().size());
                    assertEquals(new Stages(2, 3, 3), slots.snapshot());
                    assertNull(slots.tryAdmit());
                    assertEquals(new Stages(2, 3, 3), slots.snapshot());

                    slots.seal();
                    fixture.endpoint.close();
                    assertTrue(fixture.endpoint.terminationFuture().await(5, TimeUnit.SECONDS));
                    int frameResidue = input.header().frameLength() + waiting.header().frameLength();
                    assertEquals(frameResidue, fixture.ledger.held());
                    assertTrue(workers.remove(job));
                    workers.shutdown();
                    waiting.close();
                    queued.workDone();
                    queued.dispose();

                    var report = slots.snapshot();
                    assertEquals(new Stages(1, 2, 2), report);
                    assertEquals(input.header().frameLength(), fixture.ledger.held());
                    try (var delivery = ready.remove()) {
                        assertEquals("ready", delivery.value());
                        assertEquals(report, slots.snapshot());
                    }
                    assertEquals(new Stages(1, 1, 1), slots.snapshot());
                    assertNull(slots.tryAdmit());

                    resume.countDown();
                    runningJob.get(5, TimeUnit.SECONDS);
                    assertEquals(new Stages(0, 0, 0), slots.snapshot());
                    assertEquals(0, fixture.ledger.held());
                    assertEquals(new Stages(1, 2, 2), report);
                    System.out.printf("G3 stage limits=%s, close=%s, retained frame bytes=%d%n",
                            new Stages(2, 3, 3), report, input.header().frameLength());
                }
            } finally {
                resume.countDown();
                workers.shutdown();
                assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test void saturatedRoleKeepsClaimedResponseAndDirectoryUntilFaultedRecoveryActuallyExits() throws Exception {
        var clock = new AtomicLong();
        var lifecycle = new LifecycleModel(clock::get, new LifecycleConfig(100, 10, 1));
        assertTrue(lifecycle.finishStart(lifecycle.beginStart(), null));
        try (var fixture = new Fixture()) {
            var directories = new DirectorySlots(fixture.protocol);
            var work = new StageSlots(2, 3, 3);
            var workers = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
            var enteredSetter = new CountDownLatch(1);
            var faultNow = new CountDownLatch(1);
            var loopPaused = new CountDownLatch(1);
            var runControl = new CountDownLatch(1);
            var tailDone = new CountDownLatch(2);
            try (var strings = directories.prepare(Api.class, "echo");
                 var dto = directories.prepare(DtoApi.class, "result")) {
                assertEquals(new DirectoryCounts(2, 3, 0), directories.snapshot());
                assertNull(directories.prepare(Api.class, "echo"));

                var delivered = assertAdmitted(work);
                var ready = workers.submit(() -> {
                    try (var use = strings.borrow(); var frame = fixture.receive(bytes(use.reply(1, "ready", fixture.ledger)))) {
                        return new Delivery((String) use.decode(frame), delivered);
                    } finally { delivered.workDone(); }
                }).get(5, TimeUnit.SECONDS);
                try (ready) {
                    var value = new ProbeValue();
                    value.setName("retained");
                    try (var running = claim(fixture, dto, work, 2, value);
                         var queued = claim(fixture, dto, work, 3, value)) {
                        var executing = workers.submit(() -> {
                            try (running) {
                                ProbeValue.ON_SET.set(() -> {
                                    enteredSetter.countDown();
                                    await(faultNow);
                                    throw new IllegalStateException("Injected DTO setter fault");
                                });
                                var fault = assertThrows(CodecFailure.class, running::decode);
                                assertEquals(CodecFailure.Reason.ACCESS, fault.reason());
                                assertFalse(running.end(RpcErrorCode.CONVERSION));
                            } finally { ProbeValue.ON_SET.remove(); }
                        });
                        try {
                            await(enteredSetter);
                            Runnable pendingRecovery = () -> {
                                try (queued) { fail("Recovery escaped the queue for " + queued.frame.header().requestId()); }
                            };
                            workers.execute(pendingRecovery);
                            assertEquals(1, workers.getQueue().size());
                            assertEquals(new Stages(2, 3, 3), work.snapshot());
                            assertEquals(new DirectoryCounts(2, 3, 2), directories.snapshot());
                            assertNull(work.tryAdmit());
                            assertNull(directories.prepare(DtoApi.class, "result"));

                            byte[] partial = bytes(dto.reply(4, value, fixture.ledger));
                            int beforePartial = fixture.ledger.held();
                            fixture.socket.getOutputStream().write(Arrays.copyOf(partial, HEADER + 1));
                            until(() -> fixture.ledger.held() == beforePartial + partial.length);
                            var loop = fixture.loop;
                            var timer = loop.submit(() -> {
                                assertEquals(1, loop.scheduledCount());
                                return loop.schedule(() -> fail("Queued call timer must be cancelled"), 1, TimeUnit.MINUTES);
                            }).get(5, TimeUnit.SECONDS);
                            try (var write = fixture.mailbox.prepare(strings.reply(5, "pending-write", fixture.ledger), RUNNING)) {
                                loop.execute(() -> { loopPaused.countDown(); await(runControl); });
                                await(loopPaused);
                                assertEquals(TxMailbox.Admission.ACCEPTED, fixture.mailbox.tryAdmit(write,
                                        Deadline.afterMillis(NanoClock.SYSTEM, 5000)));
                                fixture.mailbox.requestDrain();
                                var registering = fixture.endpoint.connect(fixture.address, 2000);
                                assertTrue(timer.cancel(false));
                                loop.executeAfterEventLoopIteration(tailDone::countDown);
                                loop.executeAfterEventLoopIteration(tailDone::countDown);
                                assertEquals(new Counts(3, 2, 2), Counts.read(loop));
                                int occupied = 2 * NioEndpoint.CONNECTION_BYTES + running.frame.header().frameLength()
                                        + queued.frame.header().frameLength() + partial.length + write.header().frameLength();
                                assertEquals(occupied, fixture.ledger.held());
                                var owner = lifecycle.beginClose();
                                work.seal();
                                directories.seal();
                                strings.close();
                                dto.close();
                                assertNull(dto.borrow());
                                assertTrue(running.end(RpcErrorCode.CLOSING));
                                assertTrue(queued.end(RpcErrorCode.CLOSING));
                                var closed = fixture.channel.close();
                                assertFalse(closed.isDone());
                                var peak = Counts.read(loop);
                                assertEquals(new Counts(4, 2, 2), peak);
                                assertThrows(RejectedExecutionException.class, () -> loop.execute(() -> {}));
                                assertThrows(RejectedExecutionException.class, () -> loop.executeAfterEventLoopIteration(() -> {}));

                                runControl.countDown();
                                assertTrue(closed.await(5, TimeUnit.SECONDS));
                                assertTrue(closed.isSuccess());
                                await(tailDone);
                                until(registering::isDone);
                                assertTrue(registering.isSuccess());
                                fixture.endpoint.close();
                                assertTrue(fixture.endpoint.terminationFuture().await(5, TimeUnit.SECONDS));
                                assertEquals(new Counts(0, 0, 0), Counts.read(loop));
                                assertEquals(0, fixture.writes.outstanding());
                                assertTrue(write.outcome().isPresent());
                                assertTrue(workers.remove(pendingRecovery));
                                queued.close();
                                workers.shutdown();
                                fixture.codec.close();

                                clock.set(1_000_000);
                                assertTrue(owner.deadline().expired());
                                var residue = snapshot(fixture, work, directories);
                                assertEquals(new Residue(new Stages(1, 2, 2), new DirectoryCounts(1, 2, 1), 2,
                                        running.frame.header().frameLength()), residue);
                                // 运行中的领取、已恢复待交付结果、退休目录和待关闭组件是四个所有者。
                                // Codec 的活动使用与运行中的领取重叠，只在分项观察中出现。
                                int runningOwner = executing.isDone() ? 0 : 1;
                                int waitingDelivery = ready.closed ? 0 : 1;
                                long componentOwner = residue.codecResponsibilities() - runningOwner;
                                var report = lifecycle.finishClose(owner, new CleanupReport(
                                        runningOwner + waitingDelivery + residue.directories().directories() + componentOwner, 0));
                                assertEquals("ready", ready.value());
                                ready.close();
                                assertEquals(new Stages(1, 1, 1), work.snapshot());
                                faultNow.countDown();
                                executing.get(5, TimeUnit.SECONDS);
                                assertEquals(RpcErrorCode.CLOSING, queued.terminal.get());
                                assertEquals(RpcErrorCode.CLOSING, running.terminal.get());
                                assertEquals(new Residue(new Stages(0, 0, 0), new DirectoryCounts(0, 0, 0), 0, 0),
                                        snapshot(fixture, work, directories));
                                assertSame(report, lifecycle.finishClose(owner, new CleanupReport(0, 0)));
                                assertEquals(4, report.remainingLocalResponsibilities());
                                System.out.printf("G1/G3 joint saturation: peak=%s, admittedBytes=%d, close=%s, final report=%s%n",
                                        peak, occupied, residue, report);
                            }
                        } finally {
                            running.end(RpcErrorCode.CLOSING);
                            faultNow.countDown();
                            runControl.countDown();
                            executing.get(5, TimeUnit.SECONDS);
                        }
                    } finally {
                        faultNow.countDown();
                        runControl.countDown();
                    }
                }
            } finally {
                faultNow.countDown();
                runControl.countDown();
                workers.shutdown();
                assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test void valueAndDeliveryLimitsIndependentlyRejectWithoutTakingWork() {
        for (var limits : List.of(new Stages(3, 1, 3), new Stages(3, 3, 1))) {
            var slots = new StageSlots(limits.work(), limits.value(), limits.delivery());
            var permit = slots.tryAdmit();
            assertNotNull(permit);
            permit.workDone();
            assertEquals(new Stages(0, 1, 1), slots.snapshot());
            assertNull(slots.tryAdmit());
            assertEquals(new Stages(0, 1, 1), slots.snapshot());
            permit.dispose();
            var recovered = slots.tryAdmit();
            assertNotNull(recovered);
            recovered.workDone();
            recovered.dispose();
            assertEquals(new Stages(0, 0, 0), slots.snapshot());
        }
    }

    private static RecoveryClaim claim(Fixture fixture, DirectorySlots.Directory directory, StageSlots work,
                                       long id, ProbeValue value) throws Exception {
        var permit = assertAdmitted(work);
        var directoryUse = directory.borrow();
        assertNotNull(directoryUse);
        FrameLease frame = null;
        try {
            frame = fixture.receive(bytes(directoryUse.reply(id, value, fixture.ledger)));
            assertEquals(id, frame.header().requestId());
            assertEquals(WireProtocol.RESPONSE, frame.header().kind());
            assertEquals(WireProtocol.JSON, frame.header().encoding());
            assertEquals(WireProtocol.VALUE, frame.header().status());
            return new RecoveryClaim(frame, directoryUse, permit);
        } catch (Exception | AssertionError failure) {
            if (frame != null) frame.close();
            directoryUse.close();
            permit.workDone();
            permit.dispose();
            throw failure;
        }
    }

    private static byte[] bytes(OutboundFrame frame) throws CodecFailure {
        try (frame) {
            var buffer = ByteBuffer.allocate(frame.header().frameLength());
            frame.writeTo(buffer);
            return buffer.array();
        }
    }

    private static StageSlots.Permit assertAdmitted(StageSlots work) {
        var permit = work.tryAdmit();
        assertNotNull(permit);
        return permit;
    }

    private record Residue(Stages stages, DirectoryCounts directories, long codecResponsibilities, int bytes) {}

    private static Residue snapshot(Fixture fixture, StageSlots work, DirectorySlots directories) {
        return new Residue(work.snapshot(), directories.snapshot(),
                fixture.codec.cleanupSnapshot().remainingLocalResponsibilities(), fixture.ledger.held());
    }

    private static final class RecoveryClaim implements AutoCloseable {
        private final AtomicReference<RpcErrorCode> terminal = new AtomicReference<>();
        private final DirectorySlots.Use directory;
        private final StageSlots.Permit permit;
        private FrameLease frame;

        RecoveryClaim(FrameLease frame, DirectorySlots.Use directory, StageSlots.Permit permit) {
            this.frame = frame;
            this.directory = directory;
            this.permit = permit;
        }

        Object decode() throws CodecFailure { return directory.decode(frame); }

        boolean end(RpcErrorCode code) { return terminal.compareAndSet(null, code); }

        @Override public synchronized void close() {
            if (frame == null) return;
            frame.close();
            frame = null;
            directory.close();
            permit.workDone();
            permit.dispose();
        }
    }

    private record DirectoryCounts(int directories, int methods, int borrowers) {}

    // 隔离保有量模型，实际准备与解码均由生产 ProtocolAssembly 执行。
    private static final class DirectorySlots {
        private final ProtocolAssembly protocol;
        private int directories;
        private int methods;
        private int borrowers;
        private boolean sealed;

        DirectorySlots(ProtocolAssembly protocol) { this.protocol = protocol; }

        Directory prepare(Class<?> type, String name) {
            synchronized (this) {
                if (sealed || directories == 2) return null;
                directories++;
            }
            try {
                var catalog = MethodCatalog.inspect(type);
                var prepared = protocol.prepare(catalog);
                var method = catalog.find(new MethodSignature(name, List.of())).orElseThrow();
                var directory = new Directory(prepared, method);
                synchronized (this) {
                    if (sealed) {
                        directories--;
                        return null;
                    }
                    methods += prepared.entries().size();
                    return directory;
                }
            } catch (RuntimeException | Error failure) {
                synchronized (this) { directories--; }
                throw failure;
            }
        }

        synchronized void seal() { sealed = true; }

        synchronized DirectoryCounts snapshot() {
            return new DirectoryCounts(directories, methods, borrowers);
        }

        final class Directory implements AutoCloseable {
            private ProtocolAssembly.PreparedService prepared;
            private ServiceMethod method;
            private int uses;
            private boolean retired;

            Directory(ProtocolAssembly.PreparedService prepared, ServiceMethod method) {
                this.prepared = prepared;
                this.method = method;
            }

            Use borrow() {
                synchronized (DirectorySlots.this) {
                    if (sealed || retired) return null;
                    uses++;
                    borrowers++;
                    return new Use(this);
                }
            }

            OutboundFrame reply(long id, Object value, Ledger capacity) throws CodecFailure {
                try (var use = borrow()) {
                    assertNotNull(use);
                    return use.reply(id, value, capacity);
                }
            }

            @Override public void close() {
                synchronized (DirectorySlots.this) {
                    retired = true;
                    releaseIfUnused();
                }
            }

            private void releaseIfUnused() {
                if (!retired || uses != 0 || prepared == null) return;
                methods -= prepared.entries().size();
                prepared = null;
                method = null;
                directories--;
            }
        }

        final class Use implements AutoCloseable {
            private Directory owner;

            Use(Directory owner) { this.owner = owner; }

            Object decode(FrameLease frame) throws CodecFailure {
                var bytes = frame.borrowBytes();
                return protocol.readValue(owner.prepared, owner.method, bytes, 0, bytes.length, RUNNING);
            }

            OutboundFrame reply(long id, Object value, Ledger capacity) throws CodecFailure {
                return protocol.writeValue(owner.prepared, owner.method, id, value, capacity, RUNNING);
            }

            @Override public void close() {
                synchronized (DirectorySlots.this) {
                    if (owner == null) return;
                    owner.uses--;
                    borrowers--;
                    owner.releaseIfUnused();
                    owner = null;
                }
            }
        }
    }

    private record Stages(int work, int value, int delivery) {}

    private static final class StageSlots {
        private final int workLimit, valueLimit, deliveryLimit;
        private int work, value, delivery;
        private boolean sealed;

        StageSlots(int workLimit, int valueLimit, int deliveryLimit) {
            this.workLimit = workLimit;
            this.valueLimit = valueLimit;
            this.deliveryLimit = deliveryLimit;
        }

        synchronized Permit tryAdmit() {
            if (sealed || work == workLimit || value == valueLimit || delivery == deliveryLimit) return null;
            work++;
            value++;
            delivery++;
            return new Permit();
        }

        synchronized void seal() { sealed = true; }

        synchronized Stages snapshot() { return new Stages(work, value, delivery); }

        final class Permit {
            private boolean working = true;
            private boolean held = true;

            void workDone() {
                synchronized (StageSlots.this) {
                    assertTrue(working);
                    working = false;
                    work--;
                }
            }

            void dispose() {
                synchronized (StageSlots.this) {
                    assertTrue(held);
                    assertFalse(working);
                    held = false;
                    value--;
                    delivery--;
                }
            }
        }
    }

    private static final class Delivery implements AutoCloseable {
        private String value;
        private final StageSlots.Permit permit;
        private boolean closed;

        Delivery(String value, StageSlots.Permit permit) {
            this.value = value;
            this.permit = permit;
        }

        String value() { return value; }

        @Override public void close() {
            if (closed) return;
            closed = true;
            value = null;
            permit.dispose();
        }
    }

    private record Counts(int main, int tail, int scheduled) {
        static Counts read(ObservedLoop loop) {
            return new Counts(loop.main.size(), loop.tail.size(), loop.scheduledCount());
        }
    }

    // 固定 Netty 版本实验，只读观察定时堆；活跃时仅在 EventLoop 或闩锁暂停窗口读取。
    private static final class ObservedLoop extends SingleThreadIoEventLoop {
        private static final Field SCHEDULED = scheduledField();
        final Queue<Runnable> main;
        final Queue<Runnable> tail;

        ObservedLoop(IoEventLoopGroup parent, Executor executor, IoHandlerFactory factory,
                     Queue<Runnable> main, Queue<Runnable> tail) {
            super(parent, executor, factory, main, tail, RejectedExecutionHandlers.reject());
            this.main = main;
            this.tail = tail;
        }

        int scheduledCount() {
            try {
                var heap = (Collection<?>) SCHEDULED.get(this);
                return heap == null ? 0 : heap.size();
            } catch (IllegalAccessException error) { throw new AssertionError(error); }
        }

        private static Field scheduledField() {
            try {
                var field = AbstractScheduledEventExecutor.class.getDeclaredField("scheduledTaskQueue");
                assertTrue(field.trySetAccessible());
                return field;
            } catch (NoSuchFieldException error) { throw new AssertionError(error); }
        }
    }

    private static final class ObservedGroup extends MultiThreadIoEventLoopGroup {
        ObservedGroup() { super(1, NioIoHandler.newFactory()); }

        @Override protected IoEventLoop newChild(Executor executor, IoHandlerFactory factory, Object... args) {
            return new ObservedLoop(this, executor, factory, new ArrayBlockingQueue<>(4), new ArrayBlockingQueue<>(2));
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Ledger ledger = new Ledger();
        final WriteAdmission writes = new WriteAdmission(2, ledger);
        final ObservedGroup group = new ObservedGroup();
        final ObservedLoop loop = (ObservedLoop) group.next();
        private final ArrayBlockingQueue<FrameLease> inbound = new ArrayBlockingQueue<>(3);
        final NioEndpoint endpoint = new NioEndpoint(CONFIG, 2, 3, ledger, (channel, frame) -> inbound.offer(frame), null, group);
        final ServerSocket listener = new ServerSocket();
        final InetSocketAddress address;
        final NioSocketChannel channel;
        final Socket socket;
        final TxMailbox mailbox;
        private final CodecAssembly codec = CodecAssembly.openDefault(SerializationConfig.defaults());
        private final ProtocolAssembly protocol = new ProtocolAssembly(CONFIG, codec);
        private final DirectorySlots stringDirectories = new DirectorySlots(protocol);
        private DirectorySlots.Directory stringDirectory;

        Fixture() throws Exception {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            listener.setSoTimeout(5000);
            address = (InetSocketAddress) listener.getLocalSocketAddress();
            var connected = endpoint.connect(address, 2000);
            assertTrue(connected.await(5, TimeUnit.SECONDS));
            assertTrue(connected.isSuccess());
            channel = (NioSocketChannel) connected.channel();
            socket = listener.accept();
            socket.setSoTimeout(5000);
            mailbox = loop.submit(() -> TxMailbox.attach(channel, 2, writes)).get(5, TimeUnit.SECONDS);
        }

        OutboundFrame reply(long id, String value) throws CodecFailure {
            return stringDirectory().reply(id, value, ledger);
        }

        byte[] bytes(long id, String value) throws Exception {
            return InstanceCapacityProbeTest.bytes(reply(id, value));
        }

        FrameLease receive(long id, String value) throws Exception {
            return receive(bytes(id, value));
        }

        FrameLease receive(byte[] bytes) throws Exception {
            socket.getOutputStream().write(bytes);
            var frame = inbound.poll(5, TimeUnit.SECONDS);
            assertNotNull(frame);
            return frame;
        }

        String decode(FrameLease frame) throws CodecFailure {
            try (var use = stringDirectory().borrow()) {
                assertNotNull(use);
                return (String) use.decode(frame);
            }
        }

        private synchronized DirectorySlots.Directory stringDirectory() {
            if (stringDirectory == null) stringDirectory = stringDirectories.prepare(Api.class, "echo");
            return stringDirectory;
        }

        @Override public void close() throws Exception {
            endpoint.close();
            try {
                assertTrue(endpoint.terminationFuture().await(5, TimeUnit.SECONDS));
                FrameLease frame;
                while ((frame = inbound.poll()) != null) frame.close();
            } finally {
                if (stringDirectory != null) stringDirectory.close();
                try (codec; listener; socket) { }
            }
        }
    }

    private static final class Ledger implements ByteCapacity {
        private int held;

        @Override public synchronized Reservation tryAcquire(int bytes) {
            if (bytes > 32_768 - held) return null;
            held += bytes;
            return () -> release(bytes);
        }

        private synchronized void release(int bytes) {
            held -= bytes;
            assertTrue(held >= 0);
        }

        synchronized int held() { return held; }
    }

    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static void until(BooleanSupplier condition) throws Exception {
        var deadline = Deadline.afterMillis(NanoClock.SYSTEM, 5000);
        while (!condition.getAsBoolean() && !deadline.expired()) Thread.sleep(2);
        assertTrue(condition.getAsBoolean());
    }
}
