package edu.swu.fcj.spanrpc.transport;

import edu.swu.fcj.spanrpc.codec.ByteCapacity;
import edu.swu.fcj.spanrpc.codec.CodecAssembly;
import edu.swu.fcj.spanrpc.codec.CodecFailure;
import edu.swu.fcj.spanrpc.config.SerializationConfig;
import edu.swu.fcj.spanrpc.config.TransportConfig;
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
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(25)
public class InstanceCapacityProbeTest {
    private static final TransportConfig CONFIG = new TransportConfig(1 << 20, 10_000);
    private static final int HEADER = WireProtocol.HEADER_BYTES;
    private static final BooleanSupplier RUNNING = () -> false;

    public interface Api { String echo(); }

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

        Delivery(String value, StageSlots.Permit permit) {
            this.value = value;
            this.permit = permit;
        }

        String value() { return value; }

        @Override public void close() {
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
        private final MethodCatalog catalog = MethodCatalog.inspect(Api.class);
        private final ProtocolAssembly.PreparedService service = protocol.prepare(catalog);
        private final ServiceMethod method =
                catalog.find(new MethodSignature("echo", List.of())).orElseThrow();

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
            return protocol.writeValue(service, method, id, value, ledger, RUNNING);
        }

        byte[] bytes(long id, String value) throws Exception {
            try (var reply = reply(id, value)) {
                var buffer = ByteBuffer.allocate(reply.header().frameLength());
                reply.writeTo(buffer);
                return buffer.array();
            }
        }

        FrameLease receive(long id, String value) throws Exception {
            socket.getOutputStream().write(bytes(id, value));
            var frame = inbound.poll(5, TimeUnit.SECONDS);
            assertNotNull(frame);
            return frame;
        }

        String decode(FrameLease frame) throws CodecFailure {
            var data = frame.borrowBytes();
            return (String) protocol.readValue(service, method, data, 0, data.length, RUNNING);
        }

        @Override public void close() throws Exception {
            endpoint.close();
            try {
                assertTrue(endpoint.terminationFuture().await(5, TimeUnit.SECONDS));
                FrameLease frame;
                while ((frame = inbound.poll()) != null) frame.close();
            } finally {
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
