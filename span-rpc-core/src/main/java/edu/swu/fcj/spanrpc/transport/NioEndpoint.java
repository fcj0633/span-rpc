package edu.swu.fcj.spanrpc.transport;

import edu.swu.fcj.spanrpc.codec.ByteCapacity;
import edu.swu.fcj.spanrpc.config.TransportConfig;
import edu.swu.fcj.spanrpc.protocol.WireProtocol;
import edu.swu.fcj.spanrpc.time.NanoClock;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.*;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.ImmediateEventExecutor;
import java.net.InetSocketAddress;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** 局部物理传输端点。连接关联、写入接管及角色生命周期由后续任务协调。 */
public final class NioEndpoint implements AutoCloseable {
    public static final int READ_BYTES = 8192;
    public static final int CONNECTION_BYTES = READ_BYTES + WireProtocol.HEADER_BYTES;
    private static final UnpooledByteBufAllocator ALLOCATOR = new UnpooledByteBufAllocator(true);

    private final TransportConfig config;
    private final ByteCapacity capacity;
    private final FrameAdmission frames;
    private final FrameReceiver.Sink sink;
    private final EventLoopGroup acceptor;
    private final EventLoopGroup workers;
    private final Semaphore connections;
    private boolean closing;
    private boolean listening;

    public static NioEndpoint open(TransportConfig config, boolean server, int ioThreads, int maxConnections,
                                   int maxFrames, ByteCapacity capacity, FrameReceiver.Sink sink) {
        Objects.requireNonNull(config);
        Objects.requireNonNull(capacity);
        Objects.requireNonNull(sink);
        if (ioThreads <= 0 || maxConnections <= 0 || maxFrames <= 0) {
            throw new IllegalArgumentException("Transport limits must be positive");
        }
        var workers = new MultiThreadIoEventLoopGroup(ioThreads, NioIoHandler.newFactory());
        EventLoopGroup acceptor = null;
        try {
            acceptor = server ? new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory()) : null;
            return new NioEndpoint(config, maxConnections, maxFrames, capacity, sink, acceptor, workers);
        } catch (RuntimeException | Error failure) {
            if (acceptor != null) acceptor.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
            workers.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
            throw failure;
        }
    }

    NioEndpoint(TransportConfig config, int maxConnections, int maxFrames, ByteCapacity capacity,
                FrameReceiver.Sink sink, EventLoopGroup acceptor, EventLoopGroup workers) {
        this.config = config;
        this.capacity = capacity;
        this.sink = sink;
        this.acceptor = acceptor;
        this.workers = workers;
        connections = new Semaphore(maxConnections);
        frames = new FrameAdmission(maxFrames, capacity);
    }

    public ChannelFuture listen(InetSocketAddress address) {
        Objects.requireNonNull(address);
        synchronized (this) {
            if (closing || listening || acceptor == null) throw new IllegalStateException("Listener unavailable");
            listening = true;
        }
        var listener = new NioServerSocketChannel();
        try {
            listener.config().setRecvByteBufAllocator(new FixedRecvByteBufAllocator(1).maxMessagesPerRead(1));
            listener.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                @Override public void channelRead(ChannelHandlerContext ctx, Object message) {
                    if (message instanceof NioSocketChannel child) accept(child);
                    else ReferenceCountUtil.release(message);
                }

                @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                    ctx.close();
                }
            });
            return registerThen(listener, acceptor, address, true, null);
        } catch (RuntimeException | Error failure) {
            abort(listener);
            throw failure;
        }
    }

    public ChannelFuture connect(InetSocketAddress address, int connectTimeoutMillis) {
        Objects.requireNonNull(address);
        if (connectTimeoutMillis <= 0) throw new IllegalArgumentException("connectTimeoutMillis must be positive");
        ConnectionPermit permit = tryAcquireConnection();
        if (permit == null) throw new IllegalStateException("Connection admission refused");
        NioSocketChannel channel = null;
        try {
            channel = new NioSocketChannel();
            channel.config().setConnectTimeoutMillis(connectTimeoutMillis);
            install(channel, permit);
            return registerThen(channel, workers, address, false, permit);
        } catch (RuntimeException | Error failure) {
            if (channel == null) permit.close();
            else {
                abort(channel);
                permit.releaseIfClosed(channel);
            }
            throw failure;
        }
    }

    private void accept(NioSocketChannel child) {
        ConnectionPermit permit = null;
        try {
            permit = tryAcquireConnection();
            if (permit == null) {
                abort(child);
                return;
            }
            install(child, permit);
            ConnectionPermit owner = permit;
            register(workers.next(), child, future -> {
                if (!future.isSuccess()) {
                    abort(child);
                    owner.releaseIfClosed(child);
                } else if (isClosing()) child.close();
            });
        } catch (RuntimeException | Error failure) {
            abort(child);
            if (permit != null) permit.releaseIfClosed(child);
            throw failure;
        }
    }

    private static void register(EventLoop loop, Channel channel, Consumer<ChannelFuture> complete) {
        // 先安装监听，请求被拒绝时清理不依赖向已退出的 worker 再投递。
        var registration = new DefaultChannelPromise(channel, ImmediateEventExecutor.INSTANCE);
        registration.addListener(done -> complete.accept(registration));
        loop.register(registration);
    }

    private ChannelFuture registerThen(Channel channel, EventLoopGroup group, InetSocketAddress address,
                                       boolean bind, ConnectionPermit permit) {
        EventLoop loop = group.next();
        // Registration and socket-operation promises are kept separate so the caller cannot cancel registration.
        var result = new DefaultChannelPromise(channel, ImmediateEventExecutor.INSTANCE);
        result.setUncancellable();
        register(loop, channel, registration -> {
            if (!registration.isSuccess()) {
                abort(channel);
                if (permit != null) permit.releaseIfClosed(channel);
                result.tryFailure(registration.cause());
                return;
            }
            if (isClosing()) {
                channel.close().addListener(closed -> result.tryFailure(new IllegalStateException("Endpoint is closing")));
                return;
            }
            var operation = bind ? channel.bind(address, result) : channel.connect(address, result);
            operation.addListener(done -> { if (!done.isSuccess()) channel.close(); });
        });
        return result;
    }

    private void install(NioSocketChannel channel, ConnectionPermit permit) {
        channel.config().setAllocator(ALLOCATOR);
        channel.config().setRecvByteBufAllocator(new FixedRecvByteBufAllocator(READ_BYTES).maxMessagesPerRead(1));
        channel.config().setTcpNoDelay(true);
        // Pipeline destroys handlers from tail to head. FrameReceiver finishes before the read/header permit.
        channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
            @Override public void handlerRemoved(ChannelHandlerContext ctx) {
                permit.releaseIfClosed(ctx.channel());
            }
        }, new FrameReceiver(config, frames, NanoClock.SYSTEM, sink));
    }

    private ConnectionPermit tryAcquireConnection() {
        synchronized (this) {
            if (closing || !connections.tryAcquire()) return null;
        }
        ByteCapacity.Reservation reservation;
        try {
            reservation = capacity.tryAcquire(CONNECTION_BYTES);
        } catch (RuntimeException | Error failure) {
            connections.release();
            throw failure;
        }
        if (reservation == null) {
            connections.release();
            return null;
        }
        return new ConnectionPermit(reservation);
    }

    private synchronized boolean isClosing() { return closing; }

    /** Close for a raw child that has not reached a worker, or use the registered loop. */
    private static void abort(Channel channel) {
        if (!channel.isOpen()) return;
        if (channel.isRegistered()) channel.close();
        else channel.unsafe().closeForcibly();
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closing) return;
            closing = true;
        }
        if (acceptor == null) stopWorkers();
        else acceptor.shutdownGracefully(0, 2, TimeUnit.SECONDS).addListener(done -> stopWorkers());
    }

    private void stopWorkers() { workers.shutdownGracefully(0, 2, TimeUnit.SECONDS); }

    public Future<?> terminationFuture() { return workers.terminationFuture(); }

    public boolean terminatedSuccessfully() {
        return workers.terminationFuture().isSuccess()
                && (acceptor == null || acceptor.terminationFuture().isSuccess());
    }

    private final class ConnectionPermit {
        private final ByteCapacity.Reservation reservation;
        private final AtomicBoolean released = new AtomicBoolean();

        ConnectionPermit(ByteCapacity.Reservation reservation) { this.reservation = reservation; }

        void releaseIfClosed(Channel channel) {
            if (!channel.isOpen()) close();
        }

        void close() {
            if (released.compareAndSet(false, true)) {
                reservation.release();
                connections.release();
            }
        }
    }
}
