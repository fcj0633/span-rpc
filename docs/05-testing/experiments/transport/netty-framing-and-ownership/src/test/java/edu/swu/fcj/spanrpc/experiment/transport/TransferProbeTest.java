package edu.swu.fcj.spanrpc.experiment.transport;

import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.*;
import io.netty.channel.*;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static edu.swu.fcj.spanrpc.experiment.transport.WireProbe.*;
import static org.junit.jupiter.api.Assertions.*;

class TransferProbeTest {
    // Test-only bounded physical responsibility. Direct non-pooled buffer, no derived references.
    static final class Envelope {
        final ByteBuf bytes;
        final Ledger ledger;
        final int size;
        Envelope(Ledger ledger, int size) {
            this.ledger = ledger; this.size = size;
            ledger.reserve(size);
            try { bytes = Unpooled.directBuffer(size, size).writeZero(size); }
            catch (Throwable failure) { ledger.release(size); throw failure; }
        }
        void discard() { assertTrue(bytes.release()); ledger.release(size); }
        void nettyReleased() { assertEquals(0, bytes.refCnt()); ledger.release(size); }
    }

    static final class Attempt {
        final Deadline deadline;
        boolean registered = true, connectionValid = true, submitted, terminal;
        Attempt(NanoClock clock, int millis) { deadline = Deadline.afterMillis(clock, millis); }
    }

    // Only the synchronized candidate boundary can see the slot and attempt flags.
    static final class Mailbox {
        final Envelope[] slots;
        int head, count;
        boolean closing;
        Mailbox(int size) { slots = new Envelope[size]; }
        synchronized boolean offer(Attempt call, Envelope envelope, Runnable afterSample) {
            if (closing || !call.registered || !call.connectionValid || call.terminal || call.submitted
                    || count == slots.length || call.deadline.expired()) return false;
            // Barrier is test injection only. No allocation, callback or failing action in production candidate.
            afterSample.run();
            slots[(head + count) % slots.length] = envelope;
            count++; call.submitted = true;
            return true;
        }
        synchronized Envelope poll() {
            if (count == 0) return null;
            Envelope value = slots[head]; slots[head] = null;
            head = (head + 1) % slots.length; count--;
            return value;
        }
        synchronized void finish(Attempt call) { call.terminal = true; }
        void failWakeup() {
            synchronized (this) { closing = true; }
            Envelope envelope;
            while ((envelope = poll()) != null) envelope.discard();
        }
    }

    @Test void finalSampleAndPhysicalHandoffAreObservedUnderSameBoundary() throws Exception {
        var clock = new AtomicLong();
        var ledger = new Ledger(128);
        var box = new Mailbox(1);
        var call = new Attempt(clock::get, 1);
        var buffer = new Envelope(ledger, 64);
        var sampled = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var finishEntered = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> send = pool.submit(() -> box.offer(call, buffer, () -> {
                sampled.countDown();
                try { assertTrue(resume.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
            }));
            assertTrue(sampled.await(5, TimeUnit.SECONDS));
            clock.set(1_000_000);
            Future<?> timeout = pool.submit(() -> { finishEntered.countDown(); box.finish(call); });
            assertTrue(finishEntered.await(5, TimeUnit.SECONDS));
            assertFalse(timeout.isDone());
            resume.countDown();
            assertTrue(send.get(5, TimeUnit.SECONDS)); timeout.get(5, TimeUnit.SECONDS);
            assertTrue(call.submitted && call.terminal);
            assertEquals(64, ledger.held.get()); // terminal does not release transport
            assertSame(buffer, box.poll()); buffer.discard();
            var expired = new Attempt(clock::get, 1); clock.addAndGet(1_000_000);
            var other = new Envelope(ledger, 64);
            assertFalse(box.offer(expired, other, () -> fail("expired sample")));
            assertFalse(expired.submitted); other.discard();
            var finished = new Attempt(clock::get, 1); box.finish(finished);
            other = new Envelope(ledger, 64);
            assertFalse(box.offer(finished, other, () -> fail("terminal")));
            other.discard();
            assertEquals(0, ledger.held.get());
        } finally { resume.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS)); }
        System.out.println("G1-1 real direct buffer handoff, barrier after sample, terminal blocked, pre-cutoff commit retained; expired/terminal rejected");
    }

    @Test void capacityAndConnectionStateAndRejectedWakeupKeepOwnership() throws Exception {
        var ledger = new Ledger(128);
        var mailbox = new Mailbox(1);
        var accepted = new Attempt(() -> 0, 1);
        var first = new Envelope(ledger, 64);
        assertTrue(mailbox.offer(accepted, first, () -> {}));
        var second = new Envelope(ledger, 64);
        var rejected = new Attempt(() -> 0, 1);
        assertFalse(mailbox.offer(rejected, second, () -> fail("full")));
        second.discard(); assertEquals(64, ledger.held.get());
        var invalid = new Attempt(() -> 0, 1); invalid.connectionValid = false;
        second = new Envelope(ledger, 64);
        assertFalse(new Mailbox(1).offer(invalid, second, () -> fail("invalid")));
        second.discard();
        var group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        var loop = group.next();
        group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        assertThrows(RejectedExecutionException.class, () -> loop.execute(() -> {}));
        mailbox.failWakeup();
        assertTrue(accepted.submitted); assertFalse(rejected.submitted);
        assertEquals(0, ledger.held.get());
        System.out.println("G1-2 mailbox full/invalid rejection retained old owner; real Netty rejected wakeup drains accepted responsibility");
    }

    private static class Pair implements AutoCloseable {
        final EventLoopGroup serverGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory()), clientGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        final Channel listener;
        final List<Channel> clients = new ArrayList<>();
        final List<Channel> accepted = new CopyOnWriteArrayList<>();
        Pair(boolean read, ChannelHandler inbound) throws Exception {
            listener = new ServerBootstrap().group(serverGroup).channel(NioServerSocketChannel.class)
                    .childOption(ChannelOption.AUTO_READ, read)
                    .childOption(ChannelOption.ALLOCATOR, new UnpooledByteBufAllocator(true))
                    .childOption(ChannelOption.RCVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(8192).maxMessagesPerRead(1))
                    .childOption(ChannelOption.SO_RCVBUF, 4096)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override protected void initChannel(SocketChannel channel) {
                            accepted.add(channel);
                            if (inbound != null) channel.pipeline().addLast(inbound);
                        }
                    }).bind(new InetSocketAddress("127.0.0.1", 0)).sync().channel();
        }
        Channel connect(ChannelHandler inbound) throws Exception {
            Channel client = new Bootstrap().group(clientGroup).channel(NioSocketChannel.class)
                    .option(ChannelOption.SO_SNDBUF, 4096)
                    .option(ChannelOption.ALLOCATOR, new UnpooledByteBufAllocator(true))
                    .option(ChannelOption.RCVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(8192).maxMessagesPerRead(1))
                    .option(ChannelOption.WRITE_BUFFER_WATER_MARK, new WriteBufferWaterMark(8192, 16384))
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override protected void initChannel(SocketChannel channel) {
                            if (inbound != null) channel.pipeline().addLast(inbound);
                        }
                    }).connect(listener.localAddress()).sync().channel();
            clients.add(client); return client;
        }
        @Override public void close() throws Exception {
            for (Channel c : clients) c.close().sync();
            for (Channel c : accepted) c.close().sync();
            listener.close().sync();
            clientGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
            serverGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
        }
    }

    @ChannelHandler.Sharable
    static final class Echo extends ChannelInboundHandlerAdapter {
        @Override public void channelRead(ChannelHandlerContext ctx, Object message) {
            ByteBuf buffer = (ByteBuf) message;
            assertEquals(8192, buffer.capacity());
            ctx.writeAndFlush(buffer);
        }
    }

    static ChannelFuture write(Channel channel, Envelope envelope, CountDownLatch released, AtomicReference<Throwable> failure) {
        ChannelPromise promise = channel.newPromise();
        assertTrue(promise.setUncancellable());
        promise.addListener(result -> {
            try { envelope.nettyReleased(); } catch (Throwable e) { failure.compareAndSet(null, e); }
            finally { released.countDown(); }
        });
        channel.writeAndFlush(envelope.bytes, promise);
        return promise;
    }

    @Test void actualNioMultipleClientsFastResponseAndPhysicalWriteRelease() throws Exception {
        var ledger = new Ledger(4096);
        try (var pair = new Pair(true, new Echo())) {
            var received = new ConcurrentHashMap<Channel, Long>();
            var expected = new ConcurrentHashMap<Channel, Long>();
            var responses = new CountDownLatch(2);
            var frameLedger = new Ledger(4096);
            List<Channel> channels = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                var handler = new ChannelInitializer<SocketChannel>() {
                    @Override protected void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast(new Decoder(1024, 2000, frameLedger, NanoClock.SYSTEM));
                        ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                            @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                try (var frame = (Frame) msg) {
                                    assertEquals(expected.get(ctx.channel()), frame.header.id());
                                    received.put(ctx.channel(), frame.header.id());
                                } finally { responses.countDown(); }
                            }
                        });
                    }
                };
                channels.add(pair.connect(handler));
            }
            var release = new CountDownLatch(2);
            var failure = new AtomicReference<Throwable>();
            for (Channel ch : channels) {
                expected.put(ch, 1L); // before actual send, identical numeric request ID isolated by channel
                byte[] wire = frame(RESPONSE, VALUE, 1, new byte[0], new byte[]{'1'});
                var envelope = new Envelope(ledger, wire.length);
                envelope.bytes.setBytes(0, wire);
                var mailbox = new Mailbox(1);
                assertTrue(mailbox.offer(new Attempt(NanoClock.SYSTEM, 5000), envelope, () -> {}));
                ch.eventLoop().submit(() -> write(ch, mailbox.poll(), release, failure)).sync();
            }
            assertTrue(responses.await(5, TimeUnit.SECONDS));
            assertTrue(release.await(5, TimeUnit.SECONDS)); assertNull(failure.get());
            assertEquals(2, received.size()); assertEquals(0, ledger.held.get()); assertEquals(0, frameLedger.held.get());
            System.out.println("G1-3 actual NIO loopback 2 channels, same ID isolated, registration precedes send, promise listener refCnt=0");
        }
    }

    @Test void realPartialFrameTimerClosesSilentPeerAndReturnsExactArray() throws Exception {
        var ledger = new Ledger(1024);
        var decoder = new Decoder(1024, 500, ledger, NanoClock.SYSTEM);
        try (var pair = new Pair(true, decoder)) {
            Channel ch = pair.connect(null);
            byte[] header = header(RESPONSE, JSON, VALUE, 1, 0, 100);
            ch.writeAndFlush(Unpooled.wrappedBuffer(header)).sync();
            assertTrue(ch.closeFuture().await(5, TimeUnit.SECONDS));
            assertEquals("timeout", decoder.rejected);
            assertEquals(124, ledger.peak.get());
            assertEquals(0, ledger.held.get());
        }
        System.out.println("F7 real TCP partial header advertises 100 body bytes, silent peer closed by 500 ms test deadline, 124-byte array returned");
    }

    @Test void coalescedWakeupAndClosedChannelWriteFailureUseRealNetty() throws Exception {
        var ledger = new Ledger(1024);
        try (var pair = new Pair(true, null)) {
            Channel ch = pair.connect(null);
            var mailbox = new Mailbox(4);
            AtomicBoolean scheduled = new AtomicBoolean();
            AtomicInteger wakeups = new AtomicInteger();
            var released = new CountDownLatch(4);
            var failure = new AtomicReference<Throwable>();
            var loopEntered = new CountDownLatch(1);
            var loopResume = new CountDownLatch(1);
            Runnable drain = () -> {
                for (;;) {
                    Envelope item = mailbox.poll();
                    if (item != null) write(ch, item, released, failure);
                    else {
                        synchronized (mailbox) {
                            if (mailbox.count == 0) {
                                scheduled.set(false);
                                return;
                            }
                        }
                    }
                }
            };
            try {
                ch.eventLoop().execute(() -> {
                    loopEntered.countDown();
                    try { assertTrue(loopResume.await(5, TimeUnit.SECONDS)); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                });
                assertTrue(loopEntered.await(5, TimeUnit.SECONDS));
                for (int i = 0; i < 4; i++) {
                    var packet = new Envelope(ledger, 32);
                    assertTrue(mailbox.offer(new Attempt(NanoClock.SYSTEM, 5000), packet, () -> {}));
                    if (scheduled.compareAndSet(false, true)) {
                        wakeups.incrementAndGet();
                        ch.eventLoop().execute(drain);
                    }
                }
                assertEquals(1, wakeups.get()); assertEquals(128, ledger.held.get());
            } finally { loopResume.countDown(); }
            assertTrue(released.await(5, TimeUnit.SECONDS));
            ch.eventLoop().submit(() -> {}).sync();
            assertFalse(scheduled.get()); assertNull(failure.get()); assertEquals(0, ledger.held.get());
            ch.close().sync();
            var late = new Envelope(ledger, 32);
            var failed = new CountDownLatch(1);
            var write = ch.eventLoop().submit(() -> write(ch, late, failed, failure)).get(5, TimeUnit.SECONDS);
            assertTrue(failed.await(5, TimeUnit.SECONDS));
            assertFalse(write.isSuccess()); assertNull(failure.get()); assertEquals(0, ledger.held.get());
            System.out.println("G1-4 4 accepted direct buffers, single real wakeup, closed channel write failure refCnt=0");
        }
    }

    @Test void cancelledUnflushedPromiseDoesNotProveByteBufRelease() throws Exception {
        try (var pair = new Pair(true, null)) {
            Channel channel = pair.connect(null);
            channel.eventLoop().submit(() -> {
                var buf = Unpooled.directBuffer(16, 16).writeZero(16);
                ChannelPromise promise = channel.newPromise();
                channel.write(buf, promise);
                assertEquals(1, buf.refCnt());
                assertTrue(promise.cancel(false));
                assertTrue(promise.isDone());
                assertEquals(1, buf.refCnt());
                channel.flush();
                assertEquals(0, buf.refCnt());
            }).sync();
            System.out.println("G3-1 NIO unflushed cancelled promise done with refCnt=1, actual flush refCnt=0");
        }
    }

    @Test void slowPeerBoundedPendingAndOrdinaryQueueSaturationStillPermitControlRelease() throws Exception {
        final int size = 1024 * 1024, count = 8;
        var ledger = new Ledger((long) size * count);
        var workerEntered = new CountDownLatch(1);
        var workerRelease = new CountDownLatch(1);
        var worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1),
                new ThreadPoolExecutor.AbortPolicy());
        try (var pair = new Pair(false, null)) {
            var channel = pair.connect(null);
            worker.execute(() -> {
                workerEntered.countDown();
                try { workerRelease.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertTrue(workerEntered.await(5, TimeUnit.SECONDS));
            worker.execute(() -> {});
            assertThrows(RejectedExecutionException.class, () -> worker.execute(() -> {}));
            var released = new CountDownLatch(count);
            var failure = new AtomicReference<Throwable>();
            var futures = new ArrayList<ChannelFuture>();
            for (int i = 0; i < count; i++) {
                var envelope = new Envelope(ledger, size);
                var mailbox = new Mailbox(1);
                assertTrue(mailbox.offer(new Attempt(NanoClock.SYSTEM, 5000), envelope, () -> {}));
                Future<ChannelFuture> submitted = channel.eventLoop().submit(() -> write(channel, mailbox.poll(), released, failure));
                futures.add(submitted.get(5, TimeUnit.SECONDS));
            }
            long outstanding = futures.stream().filter(f -> !f.isDone()).count();
            assertTrue(outstanding > 0, "slow peer must leave a pending write");
            assertFalse(channel.isWritable());
            if (ledger.held.get() == ledger.limit) assertThrows(IllegalStateException.class, () -> new Envelope(ledger, 1));
            assertTrue(ledger.held.get() > 0);
            var control = new AtomicBoolean();
            channel.eventLoop().submit(() -> control.set(true)).sync();
            assertTrue(control.get());
            channel.close().sync(); assertTrue(released.await(5, TimeUnit.SECONDS));
            assertNull(failure.get()); assertEquals(0, ledger.held.get());
            System.out.println("G3-2 slow peer pending=" + outstanding + "/" + count + ", peak=" + ledger.peak.get()
                    + ", worker queue full, control progressed, close released all");
        } finally { workerRelease.countDown(); worker.shutdownNow(); assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS)); }
    }
}
