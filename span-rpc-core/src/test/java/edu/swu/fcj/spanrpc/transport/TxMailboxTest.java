package edu.swu.fcj.spanrpc.transport;

import edu.swu.fcj.spanrpc.codec.*;
import edu.swu.fcj.spanrpc.config.*;
import edu.swu.fcj.spanrpc.model.*;
import edu.swu.fcj.spanrpc.protocol.*;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;

import static edu.swu.fcj.spanrpc.transport.PreparedWrite.Outcome.*;
import static edu.swu.fcj.spanrpc.transport.TransportTestSupport.*;
import edu.swu.fcj.spanrpc.transport.TxMailbox.Admission;
import static edu.swu.fcj.spanrpc.transport.TxMailbox.Admission.ACCEPTED;
import static edu.swu.fcj.spanrpc.transport.TxMailbox.Admission.EXPIRED;
import static edu.swu.fcj.spanrpc.transport.TxMailbox.Admission.FULL;
import static edu.swu.fcj.spanrpc.transport.TxMailbox.Admission.NOT_PREPARED;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(25)
public class TxMailboxTest {
    private static final BooleanSupplier RUNNING = () -> false;
    private static final TransportConfig CONFIG = new TransportConfig(2 * 1024 * 1024, 5000);

    public interface Api { void done(); String small(); List<String> large(); }

    @Test void exactOverlapAndOneLessChargeBothSourceAndTarget() throws Exception {
        try (var codec = new Frames()) {
            var measure = new Capacity(1024 * 1024);
            int needed;
            try (var probe = codec.small(1, measure)) {
                needed = measure.held.get() + probe.header().frameLength();
            }
            for (int limit : new int[]{needed, needed - 1}) {
                var capacity = new Capacity(limit);
                var admission = new WriteAdmission(1, capacity);
                var channel = new EmbeddedChannel();
                try (var mailbox = new TxMailbox(channel, 1, admission, channel.eventLoop(), size -> {
                    assertEquals(needed, capacity.held.get());
                    return Unpooled.directBuffer(size, size);
                })) {
                    var source = codec.small(1, capacity);
                    try (var prepared = mailbox.prepare(source, RUNNING)) {
                        assertThrows(IllegalStateException.class, () -> source.writeTo(ByteBuffer.allocate(128)));
                        if (limit == needed) {
                            assertNotNull(prepared);
                            assertEquals(prepared.header().frameLength(), capacity.held.get());
                            assertEquals(1, admission.outstanding());
                        } else {
                            assertNull(prepared);
                            assertEquals(0, admission.outstanding());
                        }
                    }
                    assertEquals(0, capacity.held.get());
                } finally { channel.finishAndReleaseAll(); }
            }
        }
    }

    @Test void preparationFailureAndStopReleaseAllAcquiredResponsibility() throws Exception {
        try (var codec = new Frames()) {
            var capacity = new Capacity(8192);
            var admission = new WriteAdmission(1, capacity);
            var channel = new EmbeddedChannel();
            var boom = new IllegalStateException("allocator fixture");
            var allocateCount = new AtomicInteger();
            try (var mailbox = new TxMailbox(channel, 1, admission, channel.eventLoop(), size -> {
                if (allocateCount.getAndIncrement() == 0) throw boom;
                return Unpooled.directBuffer(size, size);
            })) {
                assertSame(boom, assertThrows(IllegalStateException.class,
                        () -> mailbox.prepare(codec.small(1, capacity), RUNNING)));
                assertEquals(0, capacity.held.get());
                var checks = new AtomicInteger();
                assertNull(mailbox.prepare(codec.small(2, capacity), () -> checks.incrementAndGet() == 3));
                assertEquals(0, capacity.held.get());
                assertEquals(0, admission.outstanding());
                try (var one = mailbox.prepare(codec.empty(3), RUNNING)) {
                    assertNotNull(one);
                    assertNull(mailbox.prepare(codec.empty(4), RUNNING));
                }
                assertEquals(0, capacity.held.get());
            } finally { channel.finishAndReleaseAll(); }
        }
    }

    @Test void fullExpiredAndClosedRejectWithoutTakingOriginalOwnership() throws Exception {
        var capacity = new Capacity(128);
        var admission = new WriteAdmission(3, capacity);
        var clock = new AtomicLong();
        var channel = new EmbeddedChannel();
        try (var codec = new Frames(); var mailbox = new TxMailbox(channel, 1, admission, command -> fail(),
                size -> Unpooled.directBuffer(size, size));
             var first = mailbox.prepare(codec.empty(1), RUNNING);
             var second = mailbox.prepare(codec.empty(2), RUNNING)) {
            var deadline = Deadline.afterMillis(clock::get, 1);
            clock.set(1_000_000);
            assertEquals(EXPIRED, mailbox.tryAdmit(first, deadline));
            assertEquals(ACCEPTED, mailbox.tryAdmit(first, Deadline.afterMillis(clock::get, 1)));
            assertEquals(NOT_PREPARED, mailbox.tryAdmit(first, deadline));
            assertEquals(FULL, mailbox.tryAdmit(second, Deadline.afterMillis(clock::get, 1)));
            first.close(); // queued ownership remains with the mailbox
            assertEquals(48, capacity.held.get());
            mailbox.close();
            assertEquals(PreparedWrite.Outcome.CLOSED, first.outcome().orElseThrow());
            assertEquals(Admission.CLOSED, mailbox.tryAdmit(second, deadline));
            assertEquals(24, capacity.held.get());
        } finally { channel.finishAndReleaseAll(); }
        assertEquals(0, capacity.held.get());
    }

    @Test void finalSampleAndCloseShareTheSameOwnershipBoundary() throws Exception {
        var capacity = new Capacity(128);
        var sampled = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var closing = new CountDownLatch(1);
        var clock = new AtomicLong();
        var threads = Executors.newFixedThreadPool(2);
        var channel = new EmbeddedChannel();
        try (var codec = new Frames(); var mailbox = new TxMailbox(channel, 1, new WriteAdmission(1, capacity),
                command -> fail(), size -> Unpooled.directBuffer(size, size));
             var frame = mailbox.prepare(codec.empty(1), RUNNING)) {
            var deadline = Deadline.fromStart(() -> {
                long time = clock.get();
                sampled.countDown();
                awaitLatch(resume);
                return time;
            }, 0, 1);
            var offer = threads.submit(() -> mailbox.tryAdmit(frame, deadline));
            assertTrue(sampled.await(5, TimeUnit.SECONDS));
            clock.set(1_000_000);
            var close = threads.submit(() -> { closing.countDown(); mailbox.close(); });
            assertTrue(closing.await(5, TimeUnit.SECONDS));
            assertFalse(close.isDone());
            resume.countDown();
            assertEquals(ACCEPTED, offer.get(5, TimeUnit.SECONDS));
            close.get(5, TimeUnit.SECONDS);
            assertEquals(PreparedWrite.Outcome.CLOSED, frame.outcome().orElseThrow());
            assertEquals(0, capacity.held.get());
        } finally {
            resume.countDown();
            threads.shutdownNow();
            assertTrue(threads.awaitTermination(5, TimeUnit.SECONDS));
            channel.finishAndReleaseAll();
        }
    }

    @Test void rejectedWakeupAndUnexpectedPipelineReleaseUnwrittenFrames() throws Exception {
        for (boolean rejectWake : new boolean[]{true, false}) {
            var capacity = new Capacity(128);
            var scheduled = new ArrayBlockingQueue<Runnable>(1);
            var channel = new EmbeddedChannel();
            try (var codec = new Frames(); var mailbox = new TxMailbox(channel, 1, new WriteAdmission(1, capacity),
                    action -> {
                        if (rejectWake) throw new RejectedExecutionException();
                        assertTrue(scheduled.offer(action));
                    }, size -> Unpooled.directBuffer(size, size));
                 var frame = mailbox.prepare(codec.empty(1), RUNNING)) {
                assertEquals(ACCEPTED, mailbox.tryAdmit(frame, timely()));
                if (!rejectWake) channel.pipeline().addFirst(new ChannelInboundHandlerAdapter());
                mailbox.requestDrain();
                if (!rejectWake) scheduled.remove().run();
                assertEquals(rejectWake ? WAKE_FAILED : WRITE_FAILED, frame.outcome().orElseThrow());
                assertEquals(0, capacity.held.get());
                assertFalse(channel.isOpen());
            } finally { channel.finishAndReleaseAll(); }
        }
    }

    @Test void realNioWritesInOrderAndRejectedBatchRescheduleDoesNotOrphanLastFrame() throws Exception {
        try (var codec = new Frames(); var peer = new Peer()) {
            var capacity = new Capacity(4096);
            var admission = new WriteAdmission(17, capacity);
            var wakes = new AtomicInteger();
            var channel = peer.channel;
            var mailbox = channel.eventLoop().submit(() -> new TxMailbox(channel, 17, admission, action -> {
                if (wakes.incrementAndGet() != 1) throw new RejectedExecutionException();
                channel.eventLoop().execute(action);
            }, size -> Unpooled.directBuffer(size, size))).get(5, TimeUnit.SECONDS);
            try (mailbox) {
                var frames = new ArrayList<PreparedWrite>();
                for (int i = 1; i <= 17; i++) {
                    var frame = mailbox.prepare(codec.empty(i), RUNNING);
                    frames.add(frame);
                    assertEquals(ACCEPTED, mailbox.tryAdmit(frame, timely()));
                    assertFalse(frame.promise.cancel(false));
                }
                assertEquals(17 * 24, capacity.held.get());
                mailbox.requestDrain();
                byte[] bytes = peer.socket.getInputStream().readNBytes(16 * 24);
                assertEquals(16 * 24, bytes.length);
                var input = ByteBuffer.wrap(bytes);
                var wire = new WireProtocol(CONFIG);
                for (int i = 1; i <= 16; i++) assertEquals(i, wire.readHeader(input).requestId());
                await(() -> capacity.held.get() == 0 && frames.getLast().outcome().isPresent());
                for (var frame : frames.subList(0, 16)) assertEquals(WRITTEN, frame.outcome().orElseThrow());
                assertEquals(WAKE_FAILED, frames.getLast().outcome().orElseThrow());
                assertEquals(2, wakes.get());
                assertEquals(0, admission.outstanding());
            }
        }
    }

    @Test void failedNettyWriteAndConcurrentCloseReturnCapacityExactlyOnce() throws Exception {
        try (var codec = new Frames(); var peer = new Peer()) {
            var capacity = new Capacity(128);
            var admission = new WriteAdmission(2, capacity);
            var mailbox = peer.attach(2, admission);
            var secondWrite = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            var writes = new AtomicInteger();
            try (mailbox; var first = mailbox.prepare(codec.empty(1), RUNNING);
                 var second = mailbox.prepare(codec.empty(2), RUNNING)) {
                var channel = peer.channel;
                channel.eventLoop().submit(() -> channel.config().setMessageSizeEstimator(() -> msg -> {
                    if (writes.incrementAndGet() == 1) return 24;
                    secondWrite.countDown();
                    awaitLatch(resume);
                    throw new IllegalStateException("test write rejection");
                })).sync();
                assertEquals(ACCEPTED, mailbox.tryAdmit(first, timely()));
                assertEquals(ACCEPTED, mailbox.tryAdmit(second, timely()));
                mailbox.requestDrain();
                assertTrue(secondWrite.await(5, TimeUnit.SECONDS));
                assertTrue(first.outcome().isEmpty());
                assertEquals(48, capacity.held.get());
                mailbox.close();
                assertEquals(48, capacity.held.get());
                resume.countDown();
                assertEquals(24, peer.socket.getInputStream().readNBytes(24).length);
                channel.close().sync();
                await(() -> first.outcome().isPresent() && second.outcome().isPresent());
                assertEquals(WRITTEN, first.outcome().orElseThrow());
                assertEquals(WRITE_FAILED, second.outcome().orElseThrow());
                assertEquals(0, admission.outstanding());
                assertEquals(0, capacity.held.get());
            } finally {
                resume.countDown();
            }
        }
    }

    @Test void unconfirmedReservationReleaseKeepsSlotAndDoesNotRetry() throws Exception {
        var channel = new EmbeddedChannel();
        var releases = new AtomicInteger();
        var admission = new WriteAdmission(1, bytes -> () -> {
            releases.incrementAndGet();
            throw new IllegalStateException("test release failure");
        });
        try (var codec = new Frames(); var mailbox = new TxMailbox(channel, 1, admission,
                command -> fail(), size -> Unpooled.directBuffer(size, size));
             var frame = mailbox.prepare(codec.empty(1), RUNNING)) {
            assertEquals(ACCEPTED, mailbox.tryAdmit(frame, timely()));
            mailbox.close();
            frame.close();
            assertEquals(PreparedWrite.Outcome.RELEASE_UNCERTAIN, frame.outcome().orElseThrow());
            assertEquals(1, releases.get());
            assertEquals(1, admission.outstanding());
        } finally { channel.finishAndReleaseAll(); }
    }

    @Test void concurrentProducersAndWritabilityRecoveryDoNotLoseWakeup() throws Exception {
        try (var codec = new Frames(); var peer = new Peer()) {
            var capacity = new Capacity(64 * 24);
            var mailbox = peer.attach(64, new WriteAdmission(64, capacity));
            var channel = peer.channel;
            var pool = Executors.newFixedThreadPool(4);
            try (mailbox) {
                channel.eventLoop().submit(() -> channel.unsafe().outboundBuffer().setUserDefinedWritability(1, false)).sync();
                for (int id = 1; id <= 4; id++) {
                    var first = mailbox.prepare(codec.empty(id), RUNNING);
                    assertEquals(ACCEPTED, mailbox.tryAdmit(first, timely()));
                    mailbox.requestDrain();
                }
                assertEquals(4 * 24, capacity.held.get());
                var start = new CountDownLatch(1);
                var sends = new ArrayList<Future<?>>();
                for (int worker = 0; worker < 4; worker++) {
                    int base = 5 + worker * 15;
                    sends.add(pool.submit(() -> {
                        awaitLatch(start);
                        for (int i = 0; i < 15; i++) {
                            try (var frame = mailbox.prepare(codec.empty(base + i), RUNNING)) {
                                assertEquals(ACCEPTED, mailbox.tryAdmit(frame, timely()));
                                mailbox.requestDrain();
                            } catch (CodecFailure ex) { throw new AssertionError(ex); }
                        }
                    }));
                }
                start.countDown();
                channel.eventLoop().submit(() -> channel.unsafe().outboundBuffer().setUserDefinedWritability(1, true)).sync();
                for (var send : sends) send.get(5, TimeUnit.SECONDS);
                byte[] bytes = peer.socket.getInputStream().readNBytes(64 * 24);
                assertEquals(64 * 24, bytes.length);
                var in = ByteBuffer.wrap(bytes);
                var wire = new WireProtocol(CONFIG);
                var seen = new java.util.HashSet<Long>();
                while (in.hasRemaining()) assertTrue(seen.add(wire.readHeader(in).requestId()));
                await(() -> capacity.held.get() == 0);
            } finally {
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test void slowReaderCloseReleasesBothNettyAndQueuedCapacityWhileOrdinaryWorkerIsFull() throws Exception {
        try (var codec = new Frames(); var peer = new Peer()) {
            int budget = 12 * 1024 * 1024;
            var capacity = new Capacity(budget);
            var admission = new WriteAdmission(4, capacity);
            var mailbox = peer.attach(4, admission);
            var channel = peer.channel;
            var ordinary = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(1), new ThreadPoolExecutor.AbortPolicy());
            var entered = new CountDownLatch(1);
            var unlock = new CountDownLatch(1);
            try (mailbox) {
                ordinary.execute(() -> { entered.countDown(); awaitLatch(unlock); });
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                ordinary.execute(() -> {});
                assertThrows(RejectedExecutionException.class, () -> ordinary.execute(() -> {}));
                var frames = new ArrayList<PreparedWrite>();
                int bytes = 0;
                for (int i = 1; i <= 4; i++) {
                    var frame = mailbox.prepare(codec.large(i, capacity), RUNNING);
                    assertNotNull(frame);
                    bytes += frame.header().frameLength();
                    frames.add(frame);
                    assertEquals(ACCEPTED, mailbox.tryAdmit(frame, timely()));
                }
                assertEquals(bytes, capacity.held.get());
                assertNull(mailbox.prepare(codec.empty(5), RUNNING));
                mailbox.requestDrain();
                await(() -> !channel.isWritable());
                channel.eventLoop().submit(() -> {}).sync();
                assertEquals(4, admission.outstanding());
                assertEquals(bytes, capacity.held.get());
                assertTrue(frames.stream().allMatch(frame -> frame.outcome().isEmpty()));
                channel.close().sync();
                await(() -> admission.outstanding() == 0 && frames.stream().allMatch(frame -> frame.outcome().isPresent()));
                assertEquals(0, capacity.held.get());
                assertTrue(frames.stream().anyMatch(frame -> frame.outcome().orElseThrow() == WRITE_FAILED));
                assertTrue(frames.stream().anyMatch(frame -> frame.outcome().orElseThrow() == PreparedWrite.Outcome.CLOSED));
                System.out.printf("NET03 slow write: %d bytes held with four responsibilities; released to zero%n", bytes);
            } finally {
                unlock.countDown();
                ordinary.shutdown();
                assertTrue(ordinary.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    private static Deadline timely() { return Deadline.afterMillis(NanoClock.SYSTEM, 5000); }

    private static void await(BooleanSupplier until) throws InterruptedException {
        var deadline = timely();
        while (!until.getAsBoolean() && !deadline.expired()) Thread.sleep(5);
        assertTrue(until.getAsBoolean());
    }

    private static void awaitLatch(CountDownLatch latch) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(interrupted); }
    }

    private static final class Frames implements AutoCloseable {
        private final CodecAssembly codec = CodecAssembly.openDefault(SerializationConfig.defaults());
        private final ProtocolAssembly protocol = new ProtocolAssembly(CONFIG, codec);
        private final MethodCatalog catalog = MethodCatalog.inspect(Api.class);
        private final ProtocolAssembly.PreparedService service = protocol.prepare(catalog);

        private ServiceMethod method(String name) { return catalog.find(new MethodSignature(name, List.of())).orElseThrow(); }

        OutboundFrame empty(long id) { return protocol.writeVoid(service, method("done"), id); }

        OutboundFrame small(long id, Capacity capacity) throws CodecFailure {
            return protocol.writeValue(service, method("small"), id, "span", capacity, RUNNING);
        }

        OutboundFrame large(long id, Capacity capacity) throws CodecFailure {
            return protocol.writeValue(service, method("large"), id, Collections.nCopies(8, "中".repeat(49_000)),
                    capacity, RUNNING);
        }

        @Override public void close() { codec.close(); }
    }

    private static final class Peer implements AutoCloseable {
        private final ServerSocket server = new ServerSocket();
        private final NioEndpoint endpoint = NioEndpoint.open(CONFIG, false, 1, 1, 1, new Capacity(1 << 20),
                (ch, lease) -> false);
        final NioSocketChannel channel;
        final java.net.Socket socket;

        Peer() throws Exception {
            server.setReceiveBufferSize(4096);
            server.bind(new InetSocketAddress("127.0.0.1", 0));
            channel = (NioSocketChannel) endpoint.connect((InetSocketAddress) server.getLocalSocketAddress(), 1000)
                    .sync().channel();
            socket = server.accept();
            socket.setSoTimeout(5000);
            channel.eventLoop().submit(() -> channel.config().setSendBufferSize(4096)).sync();
        }

        TxMailbox attach(int slots, WriteAdmission admission) throws Exception {
            return channel.eventLoop().submit(() -> TxMailbox.attach(channel, slots, admission)).get(5, TimeUnit.SECONDS);
        }

        @Override public void close() throws Exception {
            try (server; socket) {
                endpoint.close();
                assertTrue(endpoint.terminationFuture().await(5, TimeUnit.SECONDS));
            }
        }
    }
}
