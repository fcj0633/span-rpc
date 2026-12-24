package edu.swu.fcj.spanrpc.transport;

import edu.swu.fcj.spanrpc.config.TransportConfig;
import edu.swu.fcj.spanrpc.protocol.ProtocolException;
import edu.swu.fcj.spanrpc.protocol.WireProtocol;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ScheduledFuture;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** 每连接一个接收者，其组帧和定时状态归 EventLoop 所有。 */
public final class FrameReceiver extends ChannelInboundHandlerAdapter {
    public enum Rejection { INVALID_HEADER, DEADLINE, CAPACITY, DOWNSTREAM, TRUNCATED }

    @FunctionalInterface
    public interface Sink {
        /** 短、非阻塞；正常返回 true 时取得唯一责任，false 或异常时责任留在接收者。 */
        boolean tryAccept(Channel channel, FrameLease frame);
    }

    private final WireProtocol wire;
    private final int timeoutMillis;
    private final FrameAdmission admission;
    private final NanoClock clock;
    private final Sink sink;
    private final byte[] header = new byte[WireProtocol.HEADER_BYTES];
    private int headerRead;
    private int used;
    private FrameLease current;
    private Deadline deadline;
    private ScheduledFuture<?> timer;
    private boolean stopped;

    public FrameReceiver(TransportConfig config, FrameAdmission admission, NanoClock clock, Sink sink) {
        wire = new WireProtocol(config);
        timeoutMillis = config.partialFrameTimeoutMillis();
        this.admission = Objects.requireNonNull(admission);
        this.clock = Objects.requireNonNull(clock);
        this.sink = Objects.requireNonNull(sink);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object message) {
        if (!(message instanceof ByteBuf input)) {
            ReferenceCountUtil.release(message);
            reject(ctx, Rejection.INVALID_HEADER);
            return;
        }
        Rejection rejection;
        try {
            try {
                rejection = consume(ctx, input, clock.nanoTime());
            } finally {
                input.release();
            }
        } catch (RuntimeException | Error failure) {
            stopped = true;
            try { discard(); } catch (RuntimeException | Error cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            ctx.close();
            throw failure;
        }
        if (rejection != null) reject(ctx, rejection);
    }

    private Rejection consume(ChannelHandlerContext ctx, ByteBuf input, long batchStart) {
        while (!stopped && ctx.channel().isActive() && input.isReadable()) {
            if (deadline == null) deadline = Deadline.fromStart(clock, batchStart, timeoutMillis);
            if (deadline.expired()) return Rejection.DEADLINE;
            if (current == null) {
                int count = Math.min(input.readableBytes(), header.length - headerRead);
                input.readBytes(header, headerRead, count);
                headerRead += count;
                if (headerRead != header.length) break;
                try {
                    current = admission.tryOpen(wire.readHeader(ByteBuffer.wrap(header)));
                } catch (ProtocolException invalid) {
                    return Rejection.INVALID_HEADER;
                }
                if (current == null) return Rejection.CAPACITY;
                System.arraycopy(header, 0, current.borrowBytes(), 0, header.length);
                used = header.length;
            }
            var bytes = current.borrowBytes();
            int count = Math.min(input.readableBytes(), bytes.length - used);
            input.readBytes(bytes, used, count);
            used += count;
            if (deadline.expired()) return Rejection.DEADLINE;
            if (used == bytes.length) {
                FrameLease complete = current;
                current = null;
                reset();
                boolean accepted = false;
                try {
                    accepted = sink.tryAccept(ctx.channel(), complete);
                    if (!accepted) return Rejection.DOWNSTREAM;
                } catch (RuntimeException failure) {
                    return Rejection.DOWNSTREAM;
                } finally {
                    if (!accepted) complete.close();
                }
            }
        }
        if (!stopped && deadline != null && timer == null) schedule(ctx, deadline);
        return null;
    }

    private void schedule(ChannelHandlerContext ctx, Deadline expected) {
        timer = ctx.executor().schedule(() -> {
            if (stopped || deadline != expected) return;
            if (expected.expired()) reject(ctx, Rejection.DEADLINE);
            else schedule(ctx, expected);
        }, expected.remainingNanos(), TimeUnit.NANOSECONDS);
    }

    private void reset() {
        deadline = null;
        if (timer != null) timer.cancel(false);
        timer = null;
        headerRead = 0;
        used = 0;
    }

    private void discard() {
        reset();
        FrameLease release = current;
        current = null;
        if (release != null) release.close();
    }

    private void reject(ChannelHandlerContext ctx, Rejection reason) {
        if (stopped) return;
        stopped = true;
        try {
            discard();
            ctx.fireUserEventTriggered(reason);
        } finally {
            ctx.close();
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        boolean truncated = !stopped && deadline != null;
        stopped = true;
        try {
            discard();
            if (truncated) ctx.fireUserEventTriggered(Rejection.TRUNCATED);
        } finally {
            ctx.fireChannelInactive();
        }
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        stopped = true;
        discard();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        stopped = true;
        try { discard(); } finally { ctx.close(); }
    }
}
