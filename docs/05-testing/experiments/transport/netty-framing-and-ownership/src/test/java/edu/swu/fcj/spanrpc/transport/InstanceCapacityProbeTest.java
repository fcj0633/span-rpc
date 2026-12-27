package edu.swu.fcj.spanrpc.transport;

import edu.swu.fcj.spanrpc.codec.ByteCapacity;
import edu.swu.fcj.spanrpc.codec.CodecAssembly;
import edu.swu.fcj.spanrpc.codec.CodecFailure;
import edu.swu.fcj.spanrpc.codec.StructureLimits;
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
import edu.swu.fcj.spanrpc.protocol.FrameHeader;
import edu.swu.fcj.spanrpc.protocol.ProtocolAssembly;
import edu.swu.fcj.spanrpc.protocol.WireProtocol;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;
import io.netty.channel.IoEventLoop;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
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

import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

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

    public interface BoundaryApi {
        List<String> values();
    }

    public interface NestedBoundaryApi {
        List<List<String>> nested();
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

    @Test void partialFrameAndNettyConnectDeadlineBecomeDueBeforeSameDrain() throws Exception {
        var config = new TransportConfig(CONFIG.maxFrameBytes(), 500);
        try (var fixture = new Fixture(config)) {
            // 保留真实 Netty 建连超时路径，用挂起的底层 connect 控制完成顺序。
            var connecting = new NioSocketChannel() {
                @Override protected boolean doConnect(java.net.SocketAddress remote, java.net.SocketAddress local) {
                    return false;
                }
            };
            var loop = fixture.loop;
            var paused = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            var pending = new AtomicReference<io.netty.channel.ChannelFuture>();
            try {
                assertTrue(loop.register(connecting).await(5, TimeUnit.SECONDS));
                var packet = packet(17, "\"partial\"");
                fixture.socket.getOutputStream().write(Arrays.copyOf(packet, HEADER + 1));
                until(() -> fixture.ledger.held() == NioEndpoint.CONNECTION_BYTES + packet.length);
                loop.execute(() -> {
                    assertEquals(1, loop.scheduledCount());
                    connecting.config().setConnectTimeoutMillis(200);
                    pending.set(connecting.connect(fixture.address));
                    assertFalse(pending.get().isDone());
                    assertEquals(2, loop.scheduledCount());
                    paused.countDown();
                    await(resume);
                });
                await(paused);
                // 两个期限都在暂停前开始。等待超过较长的部分帧期限后释放循环。
                Thread.sleep(600);
                assertEquals(2, loop.scheduledCount());
                assertFalse(pending.get().isDone());
                resume.countDown();
                assertTrue(pending.get().await(5, TimeUnit.SECONDS));
                assertInstanceOf(io.netty.channel.ConnectTimeoutException.class, pending.get().cause());
                assertTrue(connecting.closeFuture().await(5, TimeUnit.SECONDS));
                until(() -> fixture.ledger.held() == 0);
                assertEquals(2, loop.timerTransferBatchPeak);
                System.out.printf("G3 simultaneous partial/connect deadlines: migrated=%d main=%d residual=%d%n",
                        loop.timerTransferBatchPeak, loop.timerTransferMainPeak, fixture.ledger.held());
            } finally {
                resume.countDown();
                connecting.close();
            }
        }
    }

    @Test void explicitOwnerClosesSocketAndReturnsOnlyOwnedPermitsAfterWorkerExit() throws Exception {
        var group = new ObservedGroup();
        var loop = (ObservedLoop) group.next();
        var ledger = new Ledger(32_768);
        var rawFrame = packet(1, "\"owned\"");
        var header = new WireProtocol(CONFIG).readHeader(ByteBuffer.wrap(rawFrame));
        var admission = new FrameAdmission(2, ledger);
        var connectionPermit = ledger.tryAcquire(NioEndpoint.CONNECTION_BYTES);
        assertNotNull(connectionPermit);
        try (var listener = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress());
             var raw = java.nio.channels.SocketChannel.open((InetSocketAddress) listener.getLocalSocketAddress());
             var peer = listener.accept();
             var cleanup = Executors.newFixedThreadPool(2);
             var owned = admission.tryOpen(header);
             var delivered = admission.tryOpen(header)) {
            assertNotNull(owned);
            assertNotNull(delivered);
            var channel = new NioSocketChannel(raw);
            assertTrue(loop.register(channel).sync().isSuccess());
            assertTrue(channel.isRegistered());
            int heldBefore = NioEndpoint.CONNECTION_BYTES + 2 * rawFrame.length;
            assertEquals(heldBefore, ledger.held());
            var record = new TerminatedSocketOwner(loop, raw, owned, connectionPermit);
            assertFalse(record.tryCleanup());
            assertEquals(heldBefore, ledger.held());
            loop.execute(() -> loop.failRun = true);
            assertTrue(loop.terminationFuture().await(5, TimeUnit.SECONDS));
            assertTrue(raw.isOpen());
            assertEquals(heldBefore, ledger.held());
            var first = cleanup.submit(record::tryCleanup);
            var second = cleanup.submit(record::tryCleanup);
            assertNotEquals(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
            assertFalse(record.tryCleanup());
            assertFalse(raw.isOpen());
            peer.setSoTimeout(2000);
            assertEquals(-1, peer.getInputStream().read());
            assertThrows(IllegalStateException.class, owned::borrowBytes);
            assertEquals(rawFrame.length, delivered.borrowBytes().length);
            assertEquals(rawFrame.length, ledger.held());
            delivered.close();
            assertEquals(0, ledger.held());
            System.out.printf("G3 explicit owner: baseline=%d postSocketClose=%d final=%d%n",
                    heldBefore, rawFrame.length, ledger.held());
        } finally {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
            assertTrue(group.terminationFuture().await(5, TimeUnit.SECONDS));
        }
    }

    // 实验记录只处理在注册前已明确归属的 Socket 与许可。
    private static final class TerminatedSocketOwner {
        private final ObservedLoop worker;
        private final java.nio.channels.SocketChannel socket;
        private final FrameLease workerFrame;
        private ByteCapacity.Reservation connection;

        TerminatedSocketOwner(ObservedLoop worker, java.nio.channels.SocketChannel socket,
                              FrameLease workerFrame, ByteCapacity.Reservation connection) {
            this.worker = worker;
            this.socket = socket;
            this.workerFrame = workerFrame;
            this.connection = connection;
        }

        synchronized boolean tryCleanup() throws java.io.IOException {
            if (!worker.isTerminated() || connection == null) return false;
            socket.close();
            workerFrame.close();
            var permit = connection;
            connection = null;
            permit.release();
            return true;
        }
    }

    @Test void observeRegisteredConnectionAfterUnexpectedWorkerTermination() throws Exception {
        try (var fixture = new Fixture()) {
            var loop = fixture.loop;
            assertTrue(fixture.channel.isRegistered());
            assertEquals(NioEndpoint.CONNECTION_BYTES, fixture.ledger.held());
            loop.execute(() -> loop.failRun = true);
            assertTrue(loop.terminationFuture().await(5, TimeUnit.SECONDS));
            assertTrue(loop.isTerminated());
            boolean open = fixture.channel.isOpen();
            int retained = fixture.ledger.held();
            try {
                System.out.printf("G3 worker fault: open=%s closeFuture=%s retained=%d%n",
                        open, fixture.channel.closeFuture().isDone(), retained);
                assertTrue(open);
                assertEquals(NioEndpoint.CONNECTION_BYTES, retained);
                var close = fixture.channel.close();
                assertTrue(close.isDone());
                assertInstanceOf(RejectedExecutionException.class, close.cause());
            } finally {
                // Only dispose the underlying socket for this isolated fault fixture.
                var socketAccessor = NioSocketChannel.class.getDeclaredMethod("javaChannel");
                assertTrue(socketAccessor.trySetAccessible());
                ((java.nio.channels.SocketChannel) socketAccessor.invoke(fixture.channel)).close();
            }
            assertFalse(fixture.channel.isOpen());
            assertEquals(NioEndpoint.CONNECTION_BYTES, fixture.ledger.held());
            fixture.socket.setSoTimeout(2000);
            assertEquals(-1, fixture.socket.getInputStream().read());
        }
    }

    @Test void terminatedWorkerRequiresSeparateInboundAndNettyOutboundRelease() throws Exception {
        try (var fixture = new Fixture()) {
            var loop = fixture.loop;
            var channel = fixture.channel;
            var frame = packet(21, "\"partial\"");
            fixture.socket.getOutputStream().write(Arrays.copyOf(frame, HEADER + 1));
            until(() -> fixture.ledger.held() == NioEndpoint.CONNECTION_BYTES + frame.length);
            var receiver = channel.pipeline().context(FrameReceiver.class);
            assertNotNull(receiver);
            var outbound = channel.unsafe().outboundBuffer();
            var flushed = io.netty.buffer.Unpooled.directBuffer(32, 32).writeZero(32);
            var unflushed = io.netty.buffer.Unpooled.directBuffer(32, 32).writeZero(32);
            var flushedResult = channel.newPromise();
            var unflushedResult = channel.newPromise();
            var callbacks = new AtomicInteger();
            var flushedPermit = fixture.ledger.tryAcquire(32);
            var unflushedPermit = fixture.ledger.tryAcquire(32);
            assertNotNull(flushedPermit);
            assertNotNull(unflushedPermit);
            flushedResult.addListener(done -> {
                if (flushed.refCnt() == 0) flushedPermit.release();
                callbacks.incrementAndGet();
            });
            unflushedResult.addListener(done -> {
                if (unflushed.refCnt() == 0) unflushedPermit.release();
                callbacks.incrementAndGet();
            });
            loop.submit(() -> {
                channel.unsafe().write(flushed, flushedResult);
                outbound.addFlush();
                channel.unsafe().write(unflushed, unflushedResult);
                assertSame(flushed, outbound.current());
            }).get(5, TimeUnit.SECONDS);
            loop.execute(() -> loop.failRun = true);
            assertTrue(loop.terminationFuture().await(5, TimeUnit.SECONDS));
            assertEquals(1, flushed.refCnt());
            assertEquals(1, unflushed.refCnt());
            assertFalse(flushedResult.isDone());
            assertFalse(unflushedResult.isDone());

            // 故障夹具独占已退出 worker 的对象。Netty 私有队列入口只用于辨别责任。
            var socketAccessor = NioSocketChannel.class.getDeclaredMethod("javaChannel");
            assertTrue(socketAccessor.trySetAccessible());
            ((java.nio.channels.SocketChannel) socketAccessor.invoke(channel)).close();
            receiver.handler().handlerRemoved(receiver);
            receiver.handler().handlerRemoved(receiver);
            assertEquals(NioEndpoint.CONNECTION_BYTES + 64, fixture.ledger.held());
            assertEquals(1, flushed.refCnt());
            assertEquals(1, unflushed.refCnt());

            var failFlushed = outbound.getClass().getDeclaredMethod("failFlushed", Throwable.class, boolean.class);
            var close = outbound.getClass().getDeclaredMethod("close", Throwable.class, boolean.class);
            assertTrue(failFlushed.trySetAccessible());
            assertTrue(close.trySetAccessible());
            var detached = new java.util.concurrent.atomic.AtomicBoolean();
            java.util.concurrent.Callable<Boolean> drainOnce = () -> {
                if (!detached.compareAndSet(false, true)) return false;
                var cause = new java.nio.channels.ClosedChannelException();
                failFlushed.invoke(outbound, cause, false);
                close.invoke(outbound, cause, false);
                return true;
            };
            assertTrue(drainOnce.call());
            assertFalse(drainOnce.call());
            assertEquals(0, flushed.refCnt());
            assertEquals(0, unflushed.refCnt());
            assertInstanceOf(java.nio.channels.ClosedChannelException.class, flushedResult.cause());
            assertInstanceOf(java.nio.channels.ClosedChannelException.class, unflushedResult.cause());
            assertEquals(0, callbacks.get());
            assertEquals(NioEndpoint.CONNECTION_BYTES + 64, fixture.ledger.held());
            // Isolate the buffer receipts from the connection permit, which is still owned by NioEndpoint.
            flushedPermit.release();
            unflushedPermit.release();
            assertEquals(NioEndpoint.CONNECTION_BYTES, fixture.ledger.held());
            System.out.printf("G3 fault ownership: partial=%d outbound=64 publishedCallbacks=%d connectionResidual=%d%n",
                    frame.length, callbacks.get(), fixture.ledger.held());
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

    @Test void concentratedRegistrationsCompeteWithInvalidationAndPromiseNotifications() throws Exception {
        for (int pending : new int[]{2, 3, 4}) {
            var boss = new ObservedGroup();
            var workers = new ObservedGroup();
            var loop = (ObservedLoop) workers.next();
            var ledger = new Ledger(6 * NioEndpoint.CONNECTION_BYTES);
            var accepted = new ArrayBlockingQueue<NioSocketChannel>(6);
            var endpoint = new NioEndpoint(CONFIG, 6, 6, ledger, (channel, frame) -> {
                frame.close();
                return accepted.offer((NioSocketChannel) channel);
            }, boss, workers);
            var resume = new CountDownLatch(1);
            var paused = new CountDownLatch(1);
            var notified = new CountDownLatch(1);
            var detached = new CountDownLatch(2);
            var outcomes = new AtomicInteger();
            var rejected = new AtomicInteger();
            var sustainedRejection = new CountDownLatch(3);
            var controller = Executors.newSingleThreadExecutor();
            var sockets = new java.util.ArrayList<Socket>();
            try {
                var listener = endpoint.listen(new InetSocketAddress("127.0.0.1", 0));
                until(listener::isDone);
                assertTrue(listener.isSuccess());
                var address = (InetSocketAddress) listener.channel().localAddress();
                var live = new java.util.ArrayList<NioSocketChannel>();
                for (int i = 0; i < 2; i++) {
                    var socket = new Socket();
                    sockets.add(socket);
                    socket.connect(address, 2000);
                    socket.getOutputStream().write(packet(1, "null"));
                    var channel = accepted.poll(5, TimeUnit.SECONDS);
                    assertNotNull(channel);
                    assertSame(loop, channel.eventLoop());
                    live.add(channel);
                    var waiting = new java.util.HashMap<Integer, CompletableFuture<RpcErrorCode>>();
                    for (int id = 1; id <= 64; id++) waiting.put(id, new CompletableFuture<>());
                    loop.submit(() -> channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                        @Override public void channelInactive(ChannelHandlerContext context) {
                            for (var call : waiting.values()) {
                                if (call.complete(RpcErrorCode.CONNECTION)) outcomes.incrementAndGet();
                            }
                            waiting.clear();
                            detached.countDown();
                            context.fireChannelInactive();
                        }
                    })).get(5, TimeUnit.SECONDS);
                }
                var promise = live.getFirst().newPromise();
                promise.addListener(done -> notified.countDown());
                loop.execute(() -> { paused.countDown(); await(resume); });
                await(paused);
                for (int i = 0; i < pending; i++) {
                    var socket = new Socket();
                    sockets.add(socket);
                    socket.connect(address, 2000);
                }
                until(() -> loop.main.size() == pending);
                assertEquals((pending + 2) * NioEndpoint.CONNECTION_BYTES, ledger.held());
                if (pending < 4) promise.setSuccess();
                assertEquals(Math.min(4, pending + 1), loop.main.size());
                Runnable batch = () -> live.forEach(NioSocketChannel::close);
                Future<Integer> resumedBatch = null;
                if (pending == 2) {
                    loop.execute(batch);
                } else {
                    resumedBatch = controller.submit(() -> {
                        var limit = Deadline.afterMillis(NanoClock.SYSTEM, 5000);
                        while (!limit.expired()) {
                            try {
                                var dispatched = loop.submit(() -> {
                                    int before = loop.main.size();
                                    if (before + live.size() > 4) return 0;
                                    batch.run();
                                    return loop.main.size() - before;
                                });
                                int derived = dispatched.get(5, TimeUnit.SECONDS);
                                if (derived > 0) return derived;
                            } catch (RejectedExecutionException full) {
                                rejected.incrementAndGet();
                                sustainedRejection.countDown();
                            }
                            Thread.sleep(1);
                        }
                        throw new AssertionError("Closing batch remains owned after retry deadline");
                    });
                    await(sustainedRejection);
                }
                assertEquals(4, loop.main.size());
                resume.countDown();
                if (pending == 4) {
                    until(() -> loop.main.isEmpty());
                    promise.setSuccess();
                }
                await(notified);
                if (resumedBatch != null) assertEquals(2, resumedBatch.get(5, TimeUnit.SECONDS));
                await(detached);
                assertEquals(128, outcomes.get());
                until(() -> ledger.held() == pending * NioEndpoint.CONNECTION_BYTES);
                for (int i = 2; i < sockets.size(); i++) sockets.get(i).getOutputStream().write(packet(1, "null"));
                int remaining = pending;
                while (remaining > 0) {
                    int count = Math.min(2, remaining);
                    var batchChannels = new java.util.ArrayList<NioSocketChannel>();
                    for (int i = 0; i < count; i++) {
                        var child = accepted.poll(5, TimeUnit.SECONDS);
                        assertNotNull(child);
                        batchChannels.add(child);
                    }
                    int deferred = loop.submit(() -> {
                        int before = loop.main.size();
                        batchChannels.forEach(NioSocketChannel::close);
                        return loop.main.size() - before;
                    }).get(5, TimeUnit.SECONDS);
                    assertEquals(count, deferred);
                    remaining -= count;
                    int expected = remaining * NioEndpoint.CONNECTION_BYTES;
                    until(() -> ledger.held() == expected);
                }
                System.out.printf("G3 concentrated registrations=%d, independent retries=%d, invalidated=%d, deferred=%d, held=%d%n",
                        pending, rejected.get(), outcomes.get(), pending, ledger.held());
            } finally {
                resume.countDown();
                endpoint.close();
                controller.shutdownNow();
                assertTrue(controller.awaitTermination(5, TimeUnit.SECONDS));
                for (var socket : sockets) socket.close();
                assertTrue(endpoint.terminationFuture().await(5, TimeUnit.SECONDS));
                assertEquals(new Counts(0, 0, 0), Counts.read(loop));
                assertEquals(0, ledger.held());
            }
        }
    }

    @Test void lateCleanupRetainsConnectionUntilWorkerProcessesCloseAndConcurrentNotification() throws Exception {
        try (var fixture = new Fixture(); var controller = Executors.newSingleThreadExecutor()) {
            var loop = fixture.loop;
            var paused = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            var rejected = new CountDownLatch(3);
            var observedDeadline = new CompletableFuture<Integer>();
            var ordinaryDrained = new CountDownLatch(4);
            var batchEntered = new CountDownLatch(1);
            var externalPublished = new CountDownLatch(1);
            var notified = new CountDownLatch(1);
            var timed = new CountDownLatch(1);
            var roleClock = new AtomicLong();
            var closeDeadline = Deadline.fromStart(roleClock::get, 0, 1);
            var promise = fixture.channel.newPromise();
            promise.addListener(done -> notified.countDown());
            try {
                loop.execute(() -> { paused.countDown(); await(resume); });
                await(paused);
                for (int i = 0; i < 4; i++) loop.execute(ordinaryDrained::countDown);
                var cleanup = controller.submit(() -> {
                    var guard = Deadline.afterMillis(NanoClock.SYSTEM, 5000);
                    while (!guard.expired()) {
                        if (closeDeadline.expired()) observedDeadline.complete(fixture.ledger.held());
                        try {
                            var batch = loop.submit(() -> {
                                batchEntered.countDown();
                                await(externalPublished);
                                assertEquals(1, loop.main.size());
                                loop.schedule(timed::countDown, 0, TimeUnit.NANOSECONDS);
                                assertEquals(1, loop.scheduledCount());
                                fixture.channel.close();
                                return Counts.read(loop);
                            });
                            return batch.get(5, TimeUnit.SECONDS);
                        } catch (RejectedExecutionException full) {
                            rejected.countDown();
                        }
                        Thread.sleep(1);
                    }
                    throw new AssertionError("Cleanup retained beyond experiment guard");
                });
                await(rejected);
                roleClock.set(1_000_000);
                assertEquals(NioEndpoint.CONNECTION_BYTES, observedDeadline.get(5, TimeUnit.SECONDS));
                assertFalse(cleanup.isDone());
                assertTrue(fixture.channel.isOpen());
                resume.countDown();
                await(ordinaryDrained);
                await(batchEntered);
                promise.setSuccess();
                externalPublished.countDown();
                var queued = cleanup.get(5, TimeUnit.SECONDS);
                assertEquals(new Counts(2, 0, 1), queued);
                await(notified);
                await(timed);
                until(() -> fixture.ledger.held() == 0);
                assertFalse(fixture.endpoint.terminationFuture().isDone());
                System.out.printf("G3 deadline residual=%d, concurrent close counts=%s, late residual=%d%n",
                        observedDeadline.get(), queued, fixture.ledger.held());
            } finally {
                resume.countDown();
                externalPublished.countDown();
            }
        }
    }

    @Test void rejectedCloseTransfersResponsibilityBeforeControllerExits() throws Exception {
        try (var fixture = new Fixture();
             var controller = Executors.newSingleThreadExecutor();
             var supervisor = Executors.newSingleThreadExecutor()) {
            var paused = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            var supervisorRejected = new CountDownLatch(1);
            var handoff = new ArrayBlockingQueue<Runnable>(1);
            Runnable close = () -> assertTrue(fixture.channel.close().isSuccess());
            try {
                fixture.loop.execute(() -> { paused.countDown(); await(resume); });
                await(paused);
                for (int i = 0; i < 4; i++) fixture.loop.execute(() -> {});
                controller.submit(() -> {
                    assertThrows(RejectedExecutionException.class, () -> fixture.loop.execute(close));
                    assertTrue(handoff.offer(close));
                }).get(5, TimeUnit.SECONDS);
                controller.shutdown();
                assertTrue(controller.awaitTermination(5, TimeUnit.SECONDS));
                assertEquals(NioEndpoint.CONNECTION_BYTES, fixture.ledger.held());
                var cleanup = supervisor.submit(() -> {
                    var retained = handoff.remove();
                    var guard = Deadline.afterMillis(NanoClock.SYSTEM, 5000);
                    while (!guard.expired()) {
                        try {
                            fixture.loop.submit(retained).get(5, TimeUnit.SECONDS);
                            return null;
                        } catch (RejectedExecutionException full) {
                            supervisorRejected.countDown();
                        }
                        Thread.sleep(1);
                    }
                    throw new AssertionError("Supervisor still owns the rejected close");
                });
                await(supervisorRejected);
                assertFalse(cleanup.isDone());
                resume.countDown();
                cleanup.get(5, TimeUnit.SECONDS);
                until(() -> fixture.ledger.held() == 0);
                assertTrue(handoff.isEmpty());
                System.out.println("G3 rejected close: transferred before controller termination; residual=0");
            } finally { resume.countDown(); }
        }
    }

    @Test void lateUnregisteredChildIsReleasedWhenWorkerAlreadyTerminated() throws Exception {
        var boss = new ObservedGroup();
        var workers = new ObservedGroup();
        var ledger = new Ledger(NioEndpoint.CONNECTION_BYTES);
        var admitted = new CountDownLatch(1);
        var released = new CountDownLatch(1);
        ByteCapacity observed = bytes -> {
            var permit = ledger.tryAcquire(bytes);
            if (permit == null) return null;
            admitted.countDown();
            return () -> {
                permit.release();
                released.countDown();
            };
        };
        try (var endpoint = new NioEndpoint(CONFIG, 1, 1, observed, (channel, frame) -> {
            fail("Terminated worker must not receive a frame");
            return false;
        }, boss, workers); var peer = new Socket()) {
            var listener = endpoint.listen(new InetSocketAddress("127.0.0.1", 0));
            until(listener::isDone);
            assertTrue(listener.isSuccess());
            workers.shutdownGracefully(0, 1, TimeUnit.SECONDS);
            assertTrue(workers.terminationFuture().await(5, TimeUnit.SECONDS));
            peer.connect((InetSocketAddress) listener.channel().localAddress(), 2000);
            peer.setSoTimeout(5000);
            await(admitted);
            await(released);
            assertEquals(-1, peer.getInputStream().read());
            assertEquals(0, ledger.held());
        } finally {
            assertTrue(boss.terminationFuture().await(5, TimeUnit.SECONDS));
        }
        System.out.println("G3 worker previously terminated: late child registration refused, permit released");
    }

    @Test void cleanupRecordSurvivesTwoFailedExecutorsUntilPhysicalRelease() throws Exception {
        try (var fixture = new Fixture(); var recovery = Executors.newSingleThreadExecutor()) {
            var paused = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            var retained = new AtomicReference<Runnable>(() -> fixture.channel.close());
            var retryRejected = new CountDownLatch(1);
            try {
                fixture.loop.execute(() -> { paused.countDown(); await(resume); });
                await(paused);
                for (int i = 0; i < 4; i++) fixture.loop.execute(() -> {});
                for (int failurePoint = 0; failurePoint < 2; failurePoint++) {
                    try (var controller = Executors.newSingleThreadExecutor()) {
                        int point = failurePoint;
                        var failed = controller.submit(() -> {
                            Runnable close = retained.get();
                            if (point == 1) {
                                assertThrows(RejectedExecutionException.class, () -> fixture.loop.execute(close));
                            }
                            throw new IllegalStateException("Injected control failure");
                        });
                        assertInstanceOf(IllegalStateException.class,
                                assertThrows(ExecutionException.class, () -> failed.get(5, TimeUnit.SECONDS)).getCause());
                        controller.shutdown();
                        assertTrue(controller.awaitTermination(5, TimeUnit.SECONDS));
                    }
                    assertNotNull(retained.get());
                    assertEquals(NioEndpoint.CONNECTION_BYTES, fixture.ledger.held());
                }
                var cleaned = recovery.submit(() -> {
                    var guard = Deadline.afterMillis(NanoClock.SYSTEM, 5000);
                    while (!guard.expired()) {
                        try {
                            fixture.loop.submit(retained.get()).get(5, TimeUnit.SECONDS);
                            until(() -> fixture.ledger.held() == 0);
                            retained.set(null);
                            return null;
                        } catch (RejectedExecutionException full) {
                            retryRejected.countDown();
                        }
                        Thread.sleep(1);
                    }
                    throw new AssertionError("Cleanup record remained retained");
                });
                await(retryRejected);
                resume.countDown();
                cleaned.get(5, TimeUnit.SECONDS);
                assertNull(retained.get());
                assertEquals(0, fixture.ledger.held());
                System.out.println("G3 two injected control failures: record kept through both terminations; residual=0");
            } finally { resume.countDown(); }
        }
    }

    @Test void acceptedBatchSurvivesControllerExitWithRegistrationsNotificationAndTimerTransfer() throws Exception {
        var boss = new ObservedGroup();
        var workers = new ObservedGroup() {
            @Override int mainCapacity() { return 8; }
        };
        var loop = (ObservedLoop) workers.next();
        var ledger = new Ledger(4 * NioEndpoint.CONNECTION_BYTES + 4096);
        var accepted = new ArrayBlockingQueue<NioSocketChannel>(4);
        var endpoint = new NioEndpoint(CONFIG, 4, 4, ledger, (channel, frame) -> {
            frame.close();
            return accepted.offer((NioSocketChannel) channel);
        }, boss, workers);
        var controller = Executors.newSingleThreadExecutor();
        var executing = new CountDownLatch(1);
        var sourcesPublished = new CountDownLatch(1);
        var notified = new CountDownLatch(1);
        var due = new CountDownLatch(1);
        try (endpoint; var codec = CodecAssembly.openDefault(SerializationConfig.defaults());
             var a = new Socket(); var b = new Socket(); var c = new Socket(); var d = new Socket()) {
            var listener = endpoint.listen(new InetSocketAddress("127.0.0.1", 0));
            until(listener::isDone);
            assertTrue(listener.isSuccess());
            var address = (InetSocketAddress) listener.channel().localAddress();
            byte[] frame = packet(1, "null");
            a.connect(address, 2000);
            b.connect(address, 2000);
            a.getOutputStream().write(frame);
            b.getOutputStream().write(frame);
            var first = accepted.poll(5, TimeUnit.SECONDS);
            var second = accepted.poll(5, TimeUnit.SECONDS);
            assertNotNull(first);
            assertNotNull(second);
            assertSame(loop, first.eventLoop());
            assertSame(loop, second.eventLoop());
            var writes = new WriteAdmission(2, ledger);
            var firstMailbox = loop.submit(() -> TxMailbox.attach(first, 1, writes)).get(5, TimeUnit.SECONDS);
            var secondMailbox = loop.submit(() -> TxMailbox.attach(second, 1, writes)).get(5, TimeUnit.SECONDS);
            var catalog = MethodCatalog.inspect(Api.class);
            var method = catalog.find(new MethodSignature("echo", List.of())).orElseThrow();
            var protocol = new ProtocolAssembly(CONFIG, codec);
            var directory = protocol.prepare(catalog);
            byte[] partial = packet(2, "\"pending\"");
            a.getOutputStream().write(Arrays.copyOf(partial, HEADER + 1));
            b.getOutputStream().write(Arrays.copyOf(partial, HEADER + 1));
            int liveWithFrames = 2 * (NioEndpoint.CONNECTION_BYTES + partial.length);
            until(() -> ledger.held() == liveWithFrames);
            try (var firstWrite = firstMailbox.prepare(protocol.writeValue(directory, method, 3, "one", ledger, RUNNING), RUNNING);
                 var secondWrite = secondMailbox.prepare(protocol.writeValue(directory, method, 4, "two", ledger, RUNNING), RUNNING)) {
                var deadline = Deadline.afterMillis(NanoClock.SYSTEM, 5000);
                assertEquals(TxMailbox.Admission.ACCEPTED, firstMailbox.tryAdmit(firstWrite, deadline));
                assertEquals(TxMailbox.Admission.ACCEPTED, secondMailbox.tryAdmit(secondWrite, deadline));
                int beforeRegistrations = ledger.held();
                var promise = first.newPromise();
                promise.addListener(done -> notified.countDown());
                var batch = controller.submit(() -> loop.submit(() -> {
                    loop.schedule(due::countDown, 0, TimeUnit.NANOSECONDS);
                    executing.countDown();
                    await(sourcesPublished);
                    assertEquals(new Counts(5, 0, 3), Counts.read(loop));
                    assertTrue(first.close().isSuccess());
                    assertTrue(second.close().isSuccess());
                    return Counts.read(loop);
                })).get(5, TimeUnit.SECONDS);
                await(executing);
                controller.shutdown();
                assertTrue(controller.awaitTermination(5, TimeUnit.SECONDS));
                try {
                    c.connect(address, 2000);
                    d.connect(address, 2000);
                    until(() -> loop.main.size() == 2 && ledger.held() == beforeRegistrations + 2 * NioEndpoint.CONNECTION_BYTES);
                    promise.setSuccess();
                    firstMailbox.requestDrain();
                    secondMailbox.requestDrain();
                } finally { sourcesPublished.countDown(); }
                assertEquals(new Counts(7, 0, 3), batch.get(5, TimeUnit.SECONDS));
                await(notified);
                await(due);
                assertTrue(loop.timerTransferMainPeak > 0);
                assertTrue(loop.timerTransferMainPeak <= 8);
                until(() -> ledger.held() == 2 * NioEndpoint.CONNECTION_BYTES);
                c.getOutputStream().write(frame);
                d.getOutputStream().write(frame);
                assertNotNull(accepted.poll(5, TimeUnit.SECONDS));
                assertNotNull(accepted.poll(5, TimeUnit.SECONDS));
                endpoint.close();
                assertTrue(endpoint.terminationFuture().await(5, TimeUnit.SECONDS));
                assertEquals(new Counts(0, 0, 0), Counts.read(loop));
                assertEquals(0, ledger.held());
                assertEquals(0, writes.outstanding());
                assertTrue(firstWrite.outcome().isPresent());
                assertTrue(secondWrite.outcome().isPresent());
                System.out.printf("G3 worker concentrated: registrations=2 mailboxWakes=2 notification=1 deregistrations=2 partialTimers=2 dueTimer=1 timerTransferMainPeak=%d residual=0%n",
                        loop.timerTransferMainPeak);
            }
        } finally {
            sourcesPublished.countDown();
            controller.shutdownNow();
        }
    }

    @Test void fullOrdinaryQueueStillAllowsServerRegistrationAndCoalescedControls() throws Exception {
        runControlCompetition(false, false);
    }

    @Test void workerShutdownCanCancelAnAlreadyDueTimerWhileOtherControlsSucceed() throws Exception {
        runControlCompetition(true, false);
    }

    @Test void shutdownControlCanSettleTheDeadlineWithoutRelyingOnTheTimerCallback() throws Exception {
        runControlCompetition(true, true);
    }

    private void runControlCompetition(boolean shutdownBeforeDrain, boolean adjudicateFromControl) throws Exception {
        var ledger = new Ledger();
        var accepted = new ArrayBlockingQueue<NioSocketChannel>(3);
        var boss = new ObservedGroup();
        var workers = new ObservedGroup();
        var loop = (ObservedLoop) workers.next();
        var paused = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var timeout = new CountDownLatch(1);
        var timeoutOutcome = new AtomicReference<RpcErrorCode>();
        var roleTime = new AtomicLong();
        var callDeadline = Deadline.fromStart(roleTime::get, 0, 1);
        Runnable settleDeadline = () -> {
            if (callDeadline.expired() && timeoutOutcome.compareAndSet(null, RpcErrorCode.TIMEOUT)) timeout.countDown();
        };
        var closed = new CountDownLatch(2);
        var alreadyCompleted = new AtomicReference<>("accepted result");
        var handedOff = new ArrayBlockingQueue<String>(1);
        var ordinary = new Semaphore(2);
        var closeSuccess = new AtomicInteger();
        var endpoint = new NioEndpoint(CONFIG, 3, 2, ledger, (channel, frame) -> {
            frame.close();
            assertTrue(accepted.offer((NioSocketChannel) channel));
            return true;
        }, boss, workers);
        try (endpoint) {
            var listener = endpoint.listen(new InetSocketAddress("127.0.0.1", 0));
            until(listener::isDone);
            assertTrue(listener.isSuccess());
            var address = (InetSocketAddress) listener.channel().localAddress();
            try (var firstPeer = new Socket(); var secondPeer = new Socket(); var latePeer = new Socket()) {
                byte[] probe = packet(1, "null");
                firstPeer.connect(address, 2000);
                secondPeer.connect(address, 2000);
                firstPeer.getOutputStream().write(probe);
                secondPeer.getOutputStream().write(probe);
                var first = accepted.poll(5, TimeUnit.SECONDS);
                var second = accepted.poll(5, TimeUnit.SECONDS);
                assertNotNull(first);
                assertNotNull(second);
                assertSame(loop, first.eventLoop());
                assertSame(loop, second.eventLoop());
                loop.execute(() -> {
                    loop.schedule(settleDeadline, 0, TimeUnit.NANOSECONDS);
                    paused.countDown();
                    await(resume);
                });
                try {
                    await(paused);
                    roleTime.set(1_000_000);
                    assertEquals(new Counts(0, 0, 1), Counts.read(loop));
                    assertTrue(submitOrdinary(loop, ordinary));
                    assertTrue(submitOrdinary(loop, ordinary));
                    assertFalse(submitOrdinary(loop, ordinary));
                    latePeer.connect(address, 2000);
                    until(() -> ledger.held() == 3 * NioEndpoint.CONNECTION_BYTES && loop.main.size() == 3);
                    assertEquals(new Counts(3, 0, 1), Counts.read(loop));
                    // 已有关闭和交付责任驻留在对应连接/结果槽；只向 worker 发布一次控制任务。
                    var control = loop.submit(() -> {
                        if (adjudicateFromControl) settleDeadline.run();
                        for (var channel : List.of(first, second)) {
                            channel.close().addListener(done -> {
                                if (done.isSuccess()) closeSuccess.incrementAndGet();
                                closed.countDown();
                            });
                        }
                        var result = alreadyCompleted.getAndSet(null);
                        assertNotNull(result);
                        assertTrue(handedOff.offer(result));
                    });
                    var busy = Counts.read(loop);
                    assertEquals(new Counts(4, 0, 1), busy);
                    var unmerged = first.close();
                    assertTrue(unmerged.isDone());
                    assertInstanceOf(RejectedExecutionException.class, unmerged.cause());
                    assertFalse(control.isDone());
                    if (shutdownBeforeDrain) {
                        endpoint.close();
                        assertTrue(boss.terminationFuture().await(5, TimeUnit.SECONDS));
                        until(loop::isShuttingDown);
                    }
                    resume.countDown();
                    control.get(5, TimeUnit.SECONDS);
                    await(closed);
                    assertEquals(2, closeSuccess.get());
                    assertEquals("accepted result", handedOff.poll());
                    assertNull(alreadyCompleted.get());
                    assertNull(handedOff.poll());
                    assertEquals(2, ordinary.availablePermits());
                    if (shutdownBeforeDrain) {
                        latePeer.setSoTimeout(5000);
                        assertEquals(-1, latePeer.getInputStream().read());
                        assertTrue(accepted.isEmpty());
                    } else {
                        await(timeout);
                        latePeer.getOutputStream().write(probe);
                        assertNotNull(accepted.poll(5, TimeUnit.SECONDS));
                        until(() -> ledger.held() == NioEndpoint.CONNECTION_BYTES);
                    }
                    endpoint.close();
                    assertTrue(endpoint.terminationFuture().await(5, TimeUnit.SECONDS));
                    if (!shutdownBeforeDrain || adjudicateFromControl) {
                        await(timeout);
                        assertEquals(RpcErrorCode.TIMEOUT, timeoutOutcome.get());
                    } else {
                        assertNull(timeoutOutcome.get());
                    }
                    assertEquals(new Counts(0, 0, 0), Counts.read(loop));
                    assertEquals(0, ledger.held());
                    System.out.printf("G1/G3 multi-source shutdownBeforeDrain=%s, controlDeadline=%s, peak=%s, close=%d, deadline=%s, delivered=1%n",
                            shutdownBeforeDrain, adjudicateFromControl, busy, closeSuccess.get(), timeoutOutcome.get());
                } finally { resume.countDown(); }
            }
        } finally {
            resume.countDown();
            endpoint.close();
            assertTrue(endpoint.terminationFuture().await(5, TimeUnit.SECONDS));
        }
    }

    private static boolean submitOrdinary(ObservedLoop loop, Semaphore credits) {
        if (!credits.tryAcquire()) return false;
        try {
            loop.execute(credits::release);
            return true;
        } catch (RejectedExecutionException rejected) {
            credits.release();
            throw rejected;
        }
    }

    @Test void checkedBoundaryInputsBoundCombinedFrameWorkValueAndDirectoryResponsibilities() throws Exception {
        var limits = new StructureLimits(4, 8, 12, 64, 32);
        var transport = new TransportConfig(1624, 5000);
        var stage = new StageSlots(2, 2, 2);
        String body = stringList(8, 64);
        body += " ".repeat(transport.maxFrameBytes() - HEADER - body.getBytes(StandardCharsets.UTF_8).length);
        byte[] exact = packet(11, body);
        assertEquals(transport.maxFrameBytes(), exact.length);
        var ledger = new Ledger(2 * exact.length);
        var frames = new FrameAdmission(2, ledger);
        var smaller = new Ledger(2 * exact.length - 1);
        var constrained = new FrameAdmission(2, smaller);
        try (var one = loadFrame(constrained, exact); var rejected = constrained.tryOpen(one.header())) {
            assertNull(rejected);
            assertEquals(exact.length, smaller.held());
        }
        try (var retry = loadFrame(constrained, exact)) { assertEquals(exact.length, smaller.held()); }
        assertEquals(0, smaller.held());
        try (var codec = CodecAssembly.openDefault(new SerializationConfig(limits))) {
            var protocol = new ProtocolAssembly(transport, codec);
            var directories = new DirectorySlots(protocol);
            try (var values = directories.prepare(BoundaryApi.class, "values");
                 var nested = directories.prepare(NestedBoundaryApi.class, "nested");
                 var workers = Executors.newFixedThreadPool(2)) {
                assertEquals(new DirectoryCounts(2, 2, 0), directories.snapshot());
                assertNull(directories.prepare(Api.class, "echo"));
                try (var a = loadFrame(frames, exact); var b = loadFrame(frames, exact);
                     var firstUse = values.borrow(); var secondUse = values.borrow()) {
                    try (var refused = frames.tryOpen(a.header())) { assertNull(refused); }
                    assertEquals(2 * exact.length, ledger.held());
                    var first = assertAdmitted(stage);
                    var second = assertAdmitted(stage);
                    assertNull(stage.tryAdmit());
                    var ready = new CountDownLatch(2);
                    var decode = new CountDownLatch(1);
                    var f1 = workers.submit(() -> { ready.countDown(); await(decode); return measure(firstUse, a); });
                    var f2 = workers.submit(() -> { ready.countDown(); await(decode); return measure(secondUse, b); });
                    try {
                        await(ready);
                        assertEquals(new Stages(2, 2, 2), stage.snapshot());
                        decode.countDown();
                        var firstResult = f1.get(5, TimeUnit.SECONDS);
                        var secondResult = f2.get(5, TimeUnit.SECONDS);
                        var x = firstResult.values();
                        var y = secondResult.values();
                        assertNotSame(x, y);
                        assertEquals(Collections.nCopies(8, "中".repeat(64)), x);
                        assertEquals(x, y);
                        first.workDone();
                        second.workDone();
                        assertEquals(new Stages(0, 2, 2), stage.snapshot());
                        assertNull(stage.tryAdmit());
                        values.close();
                        assertNull(values.borrow());
                        assertEquals(new DirectoryCounts(2, 2, 2), directories.snapshot());
                        first.dispose();
                        second.dispose();
                        System.out.printf("G3 boundary allocation samples per decode: %d B and %d B%n",
                                firstResult.allocatedBytes(), secondResult.allocatedBytes());
                    } finally { decode.countDown(); }
                }
                assertEquals(0, ledger.held());
                assertEquals(new DirectoryCounts(1, 1, 0), directories.snapshot());
                try (var retry = directories.prepare(BoundaryApi.class, "values"); var use = retry.borrow()) {
                    assertLimit(frames, use, stringList(9, 1));
                    assertLimit(frames, use, stringList(1, 65));
                    try (var sized = loadFrame(frames, packet(13, body + " "))) {
                        assertThrows(edu.swu.fcj.spanrpc.protocol.ProtocolException.class, () -> use.decode(sized));
                    }
                    try (var good = loadFrame(frames, exact)) { assertEquals(8, ((List<?>) use.decode(good)).size()); }
                }
                try (var use = nested.borrow();
                     var legal = loadFrame(frames, packet(14, "[" + stringList(5, 1) + "," + stringList(4, 1) + "]"))) {
                    assertEquals(2, ((List<?>) use.decode(legal)).size());
                    assertLimit(frames, use, "[" + stringList(5, 1) + "," + stringList(5, 1) + "]");
                }
                assertEquals(new Stages(0, 0, 0), stage.snapshot());
                assertEquals(0, ledger.held());
                System.out.printf("G3 bounds: frames=%d B, work=2, recovered UTF-16 units=%d, directories=2, methods=2%n",
                        2 * exact.length, 2 * 8 * 64);
            }
            assertEquals(new DirectoryCounts(0, 0, 0), directories.snapshot());
        }
    }

    private record DecodeSample(List<?> values, long allocatedBytes) {}

    private static DecodeSample measure(DirectorySlots.Use use, FrameLease frame) throws CodecFailure {
        var bean = ManagementFactory.getThreadMXBean();
        if (bean instanceof com.sun.management.ThreadMXBean allocation && allocation.isThreadAllocatedMemoryEnabled()) {
            long start = allocation.getCurrentThreadAllocatedBytes();
            var result = (List<?>) use.decode(frame);
            return new DecodeSample(result, allocation.getCurrentThreadAllocatedBytes() - start);
        }
        return new DecodeSample((List<?>) use.decode(frame), -1);
    }

    private static void assertLimit(FrameAdmission frames, DirectorySlots.Use use, String json) throws Exception {
        try (var frame = loadFrame(frames, packet(12, json))) {
            assertEquals(CodecFailure.Reason.LIMIT, assertThrows(CodecFailure.class, () -> use.decode(frame)).reason());
        }
    }

    private static FrameLease loadFrame(FrameAdmission frames, byte[] bytes) {
        var header = new WireProtocol(CONFIG).readHeader(ByteBuffer.wrap(bytes));
        var frame = frames.tryOpen(header);
        assertNotNull(frame);
        System.arraycopy(bytes, 0, frame.borrowBytes(), 0, bytes.length);
        return frame;
    }

    private static String stringList(int items, int chars) {
        String value = "\"" + "中".repeat(chars) + "\"";
        return Collections.nCopies(items, value).stream().collect(Collectors.joining(",", "[", "]"));
    }

    private static byte[] packet(long id, String body) {
        var bytes = body.getBytes(StandardCharsets.UTF_8);
        var frame = ByteBuffer.allocate(HEADER + bytes.length);
        new WireProtocol(CONFIG).writeHeader(
                new FrameHeader(WireProtocol.RESPONSE, WireProtocol.JSON, WireProtocol.VALUE, id, 0, bytes.length), frame);
        frame.put(bytes);
        return frame.array();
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

    record Stages(int work, int value, int delivery) {}

    static final class StageSlots {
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
        volatile int timerTransferMainPeak;
        volatile int timerTransferBatchPeak;
        boolean failRun;

        ObservedLoop(IoEventLoopGroup parent, Executor executor, IoHandlerFactory factory,
                     Queue<Runnable> main, Queue<Runnable> tail) {
            super(parent, executor, factory, main, tail, RejectedExecutionHandlers.reject());
            this.main = main;
            this.tail = tail;
        }

        @Override protected boolean fetchFromScheduledTaskQueue(Queue<Runnable> taskQueue) {
            int before = scheduledCount();
            boolean transferred = super.fetchFromScheduledTaskQueue(taskQueue);
            int moved = before - scheduledCount();
            if (moved > 0) {
                timerTransferMainPeak = Math.max(timerTransferMainPeak, main.size());
                timerTransferBatchPeak = Math.max(timerTransferBatchPeak, moved);
            }
            return transferred;
        }

        @Override protected int runIo() {
            if (failRun) throw new IllegalStateException("Injected worker failure");
            return super.runIo();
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

    private static class ObservedGroup extends MultiThreadIoEventLoopGroup {
        ObservedGroup() { super(1, NioIoHandler.newFactory()); }

        int mainCapacity() { return 4; }

        @Override protected IoEventLoop newChild(Executor executor, IoHandlerFactory factory, Object... args) {
            return new ObservedLoop(this, executor, factory, new ArrayBlockingQueue<>(mainCapacity()), new ArrayBlockingQueue<>(2));
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Ledger ledger = new Ledger();
        final WriteAdmission writes = new WriteAdmission(2, ledger);
        final ObservedGroup group = new ObservedGroup();
        final ObservedLoop loop = (ObservedLoop) group.next();
        private final ArrayBlockingQueue<FrameLease> inbound = new ArrayBlockingQueue<>(3);
        final NioEndpoint endpoint;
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
            this(CONFIG);
        }

        Fixture(TransportConfig config) throws Exception {
            endpoint = new NioEndpoint(config, 2, 3, ledger, (channel, frame) -> inbound.offer(frame), null, group);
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

    static final class Ledger implements ByteCapacity {
        private final int limit;
        private int held;

        Ledger() { this(32_768); }

        Ledger(int limit) { this.limit = limit; }

        @Override public synchronized Reservation tryAcquire(int bytes) {
            if (bytes > limit - held) return null;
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
