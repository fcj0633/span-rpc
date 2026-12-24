package edu.swu.fcj.spanrpc.transport;

import edu.swu.fcj.spanrpc.config.TransportConfig;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import static edu.swu.fcj.spanrpc.transport.TransportTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class NioEndpointTest {
    private static final InetSocketAddress LOOPBACK = new InetSocketAddress("127.0.0.1", 0);

    @Test void twoRealClientsAndOneEndpointExchangeSplitAndCoalescedFrames() throws Exception {
        var config = new TransportConfig(1024, 3000);
        var serverCapacity = new Capacity(64 * 1024);
        var clientCapacity = new Capacity(32 * 1024);
        var received = new ArrayBlockingQueue<FrameLease>(4);
        var server = NioEndpoint.open(config, true, 1, 2, 4, serverCapacity, (ch, lease) -> {
            try (lease) {
                var reply = Unpooled.directBuffer(lease.header().frameLength(), lease.header().frameLength());
                reply.writeBytes(lease.readOnlyBytes());
                ch.writeAndFlush(reply);
                return true;
            }
        });
        var client = NioEndpoint.open(config, false, 1, 1, 4, clientCapacity, (ch, lease) -> received.offer(lease));
        try {
            var address = (InetSocketAddress) server.listen(LOOPBACK).sync().channel().localAddress();
            var nio = client.connect(address, 1000).sync().channel();
            var observedRead = new AtomicInteger();
            nio.pipeline().addBefore(nio.pipeline().context(FrameReceiver.class).name(), "test-read",
                    new ChannelInboundHandlerAdapter() {
                        @Override public void channelRead(ChannelHandlerContext ctx, Object message) {
                            observedRead.accumulateAndGet(((ByteBuf) message).capacity(), Math::max);
                            ctx.fireChannelRead(message);
                        }
                    });
            try (var raw = socket(address)) {
                byte[] a = frame(1, 31), b = frame(2, 24), c = frame(3, 47);
                raw.getOutputStream().write(a, 0, 7);
                byte[] combined = ByteBuffer.allocate(a.length - 7 + b.length + c.length)
                        .put(a, 7, a.length - 7).put(b).put(c).array();
                raw.getOutputStream().write(combined);
                assertArrayEquals(ByteBuffer.allocate(a.length + b.length + c.length).put(a).put(b).put(c).array(),
                        raw.getInputStream().readNBytes(a.length + b.length + c.length));
                nio.writeAndFlush(Unpooled.wrappedBuffer(a)).sync();
                FrameLease reply = received.poll(5, TimeUnit.SECONDS);
                assertNotNull(reply);
                try (reply) { assertArrayEquals(a, reply.borrowBytes()); }
                assertEquals(NioEndpoint.READ_BYTES, observedRead.get());
            }
        } finally {
            stop(client);
            stop(server);
        }
        assertEquals(0, serverCapacity.held.get());
        assertEquals(0, clientCapacity.held.get());
    }

    @Test void maximumFrameAndPartialFrameTimeoutUseActualTcp() throws Exception {
        int maximum = TransportConfig.MAX_FRAME_BYTES;
        var capacity = new Capacity(maximum + NioEndpoint.CONNECTION_BYTES);
        var frames = new ArrayBlockingQueue<FrameLease>(1);
        var server = NioEndpoint.open(new TransportConfig(maximum, 5000), true, 1, 1, 1, capacity,
                (ch, lease) -> frames.offer(lease));
        try {
            var address = (InetSocketAddress) server.listen(LOOPBACK).sync().channel().localAddress();
            try (var socket = socket(address)) {
                byte[] exact = frame(7, maximum);
                socket.getOutputStream().write(exact);
                FrameLease lease = frames.poll(10, TimeUnit.SECONDS);
                assertNotNull(lease);
                try (lease) {
                    assertEquals(maximum + NioEndpoint.CONNECTION_BYTES, capacity.held.get());
                    assertArrayEquals(exact, lease.borrowBytes());
                }
            }
        } finally { stop(server); }
        assertEquals(0, capacity.held.get());

        var timeoutCapacity = new Capacity(32 * 1024);
        var slow = NioEndpoint.open(new TransportConfig(1024, 500), true, 1, 1, 1, timeoutCapacity,
                (ch, lease) -> fail("partial frame must never be delivered"));
        try {
            var address = (InetSocketAddress) slow.listen(LOOPBACK).sync().channel().localAddress();
            try (var socket = socket(address)) {
                byte[] wire = frame(1, 64);
                socket.getOutputStream().write(wire, 0, 24);
                await(() -> timeoutCapacity.held.get() == NioEndpoint.CONNECTION_BYTES + 64);
                assertEquals(-1, socket.getInputStream().read());
                await(() -> timeoutCapacity.held.get() == 0);
            }
        } finally { stop(slow); }
    }

    @Test void acceptedChildIsBoundBeforeWorkerAndFailedRegistrationReturnsReservation() throws Exception {
        var config = new TransportConfig(1024, 3000);
        var capacity = new Capacity(64 * 1024);
        var entries = new AtomicInteger();
        var endpoint = NioEndpoint.open(config, true, 1, 1, 1, capacity, (ch, lease) -> {
            entries.incrementAndGet();
            lease.close();
            return true;
        });
        try {
            var address = (InetSocketAddress) endpoint.listen(LOOPBACK).sync().channel().localAddress();
            try (var first = socket(address)) {
                await(() -> capacity.held.get() == NioEndpoint.CONNECTION_BYTES);
                try (var extra = socket(address)) { assertEquals(-1, extra.getInputStream().read()); }
                assertEquals(1, capacity.acquired.get());
                assertEquals(0, entries.get());
                first.getOutputStream().write(frame(1, 24));
                await(() -> entries.get() == 1);
            }
            await(() -> capacity.held.get() == 0);
            try (var next = socket(address)) {
                next.getOutputStream().write(frame(2, 24));
                await(() -> entries.get() == 2);
            }
        } finally { stop(endpoint); }
        assertEquals(0, capacity.held.get());

        var boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        var stopped = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        stopped.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
        var rejected = new NioEndpoint(config, 1, 1, capacity, (ch, lease) -> fail(), boss, stopped);
        try {
            var address = (InetSocketAddress) rejected.listen(LOOPBACK).sync().channel().localAddress();
            int before = capacity.acquired.get();
            try (var peer = socket(address)) { assertEquals(-1, peer.getInputStream().read()); }
            await(() -> capacity.acquired.get() == before + 1 && capacity.held.get() == 0);
        } finally {
            stop(rejected);
            assertTrue(boss.terminationFuture().await(5, TimeUnit.SECONDS));
        }
    }

    @Test void closingEndpointCancelsLateRegisteredChildBeforeItReads() throws Exception {
        var capacity = new Capacity(32 * 1024);
        var boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        var worker = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        var entered = new CountDownLatch(1);
        var unblock = new CountDownLatch(1);
        var observed = new AtomicInteger();
        var endpoint = new NioEndpoint(new TransportConfig(1024, 1000), 1, 1, capacity,
                (channel, lease) -> {
                    observed.incrementAndGet();
                    lease.close();
                    return true;
                }, boss, worker);
        try {
            worker.next().execute(() -> {
                entered.countDown();
                try { unblock.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var address = (InetSocketAddress) endpoint.listen(LOOPBACK).sync().channel().localAddress();
            try (var socket = socket(address)) {
                await(() -> capacity.held.get() == NioEndpoint.CONNECTION_BYTES);
                socket.getOutputStream().write(frame(1, 24));
                endpoint.close();
                unblock.countDown();
                assertEquals(-1, socket.getInputStream().read());
            }
        } finally {
            unblock.countDown();
            stop(endpoint);
        }
        assertEquals(0, observed.get());
        assertEquals(0, capacity.held.get());
    }

    private static Socket socket(InetSocketAddress address) throws Exception {
        var socket = new Socket();
        socket.connect(address, 1000);
        socket.setSoTimeout(5000);
        return socket;
    }

    private static void await(BooleanSupplier state) throws InterruptedException {
        long start = System.nanoTime();
        while (!state.getAsBoolean() && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5)) Thread.sleep(5);
        assertTrue(state.getAsBoolean());
    }

    private static void stop(NioEndpoint endpoint) throws InterruptedException {
        endpoint.close();
        assertTrue(endpoint.terminationFuture().await(5, TimeUnit.SECONDS));
    }
}
