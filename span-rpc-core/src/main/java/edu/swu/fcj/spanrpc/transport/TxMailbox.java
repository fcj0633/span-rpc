package edu.swu.fcj.spanrpc.transport;

import edu.swu.fcj.spanrpc.codec.ByteCapacity;
import edu.swu.fcj.spanrpc.codec.CodecFailure;
import edu.swu.fcj.spanrpc.protocol.OutboundFrame;
import edu.swu.fcj.spanrpc.time.Deadline;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.socket.nio.NioSocketChannel;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;

import static edu.swu.fcj.spanrpc.transport.PreparedWrite.Outcome.*;
import static edu.swu.fcj.spanrpc.transport.PreparedWrite.State.*;

/** 连接级真实待写队列。跨角色资格须由调用方在共同协调边界内核对。 */
public final class TxMailbox implements AutoCloseable {
    public enum Admission { ACCEPTED, CLOSED, EXPIRED, FULL, WRONG_OWNER, NOT_PREPARED }

    private static final int BATCH_FRAMES = 16;
    private static final int BATCH_BYTES = 1024 * 1024;

    private final Channel channel;
    private final WriteAdmission admission;
    private final PreparedWrite[] slots;
    private final Executor wakeup;
    private final IntFunction<ByteBuf> allocate;
    private final Runnable drainTask = this::drain;
    private ChannelHandlerContext context;
    private int head;
    private int tail;
    private int size;
    private boolean scheduled;
    private boolean closed;

    /** 由连接的 EventLoop 在固定 pipeline 上安装，调用方负责端点写容量组合。 */
    public static TxMailbox attach(NioSocketChannel channel, int queueSlots, WriteAdmission admission) {
        return new TxMailbox(channel, queueSlots, admission, channel.eventLoop(),
                size -> Unpooled.directBuffer(size, size));
    }

    TxMailbox(Channel channel, int queueSlots, WriteAdmission admission, Executor wakeup, IntFunction<ByteBuf> allocate) {
        if (queueSlots <= 0) throw new IllegalArgumentException("queueSlots must be positive");
        if (!channel.eventLoop().inEventLoop() || !channel.isActive()) {
            throw new IllegalStateException("Install on the active channel EventLoop");
        }
        if (channel.pipeline().context(Events.class) != null) throw new IllegalStateException("Send queue already installed");
        this.channel = channel;
        this.admission = Objects.requireNonNull(admission);
        this.wakeup = Objects.requireNonNull(wakeup);
        this.allocate = Objects.requireNonNull(allocate);
        slots = new PreparedWrite[queueSlots];
        channel.pipeline().addFirst(new Events());
    }

    Channel channel() { return channel; }

    /** 无论成败均消费 source。停止或写容量不足返回 null，成功返回由准备者持有的责任。 */
    public PreparedWrite prepare(OutboundFrame source, BooleanSupplier stop) throws CodecFailure {
        ByteCapacity.Reservation permit = null;
        ByteBuf target = null;
        PreparedWrite prepared;
        try (source) {
            Objects.requireNonNull(stop);
            if (stop.getAsBoolean()) return null;
            var header = source.header();
            int size = header.frameLength();
            permit = admission.tryAcquire(size);
            if (permit == null) return null;
            if (stop.getAsBoolean()) {
                var cancelledPermit = permit;
                permit = null;
                cancelledPermit.release();
                return null;
            }
            target = allocate.apply(size);
            if (!target.isDirect() || target.capacity() != size || target.refCnt() != 1) {
                throw new IllegalStateException("Invalid direct write allocation");
            }
            source.writeTo(target.nioBuffer(0, size));
            target.writerIndex(size);
            if (stop.getAsBoolean()) {
                ByteBuf cancelled = target;
                var cancelledPermit = permit;
                target = null;
                permit = null;
                releasePreparation(cancelled, cancelledPermit);
                return null;
            }
            prepared = new PreparedWrite(this, header, target, permit);
        } catch (CodecFailure | RuntimeException | Error failure) {
            try { releasePreparation(target, permit); } catch (RuntimeException | Error cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        return prepared;
    }

    private static void releasePreparation(ByteBuf target, ByteCapacity.Reservation permit) {
        if (target != null && !target.release()) return;
        if (permit != null) permit.release();
    }

    /**
     * 只发布队列责任，锁内无 Netty 写入或唤醒。调用方提供已校验的角色/尝试资格，
     * 并于退出共同边界后调用 requestDrain。已有提交不因随后 deadline 到期而回滚。
     */
    public synchronized Admission tryAdmit(PreparedWrite prepared, Deadline deadline) {
        Objects.requireNonNull(deadline);
        if (prepared.owner != this) return Admission.WRONG_OWNER;
        synchronized (prepared) {
            if (prepared.state != PREPARED) return Admission.NOT_PREPARED;
            if (closed || !channel.isActive()) return Admission.CLOSED;
            if (size == slots.length) return Admission.FULL;
            if (deadline.expired()) return Admission.EXPIRED;
            slots[tail] = prepared;
            if (++tail == slots.length) tail = 0;
            size++;
            prepared.state = QUEUED;
            return Admission.ACCEPTED;
        }
    }

    /** 必须在共同协调锁外调用。多个接管者共享一次唤醒。 */
    public void requestDrain() {
        synchronized (this) {
            if (closed || scheduled || size == 0 || !channel.isWritable()) return;
            scheduled = true;
        }
        try {
            wakeup.execute(drainTask);
        } catch (RuntimeException | Error failure) {
            try { failQueue(WAKE_FAILED); } finally { channel.close(); }
            if (failure instanceof Error fatal) throw fatal;
        }
    }

    private void drain() {
        PreparedWrite active = null;
        try {
            if (channel.pipeline().firstContext() != context) {
                failQueue(WRITE_FAILED);
                channel.close();
                return;
            }
            int sentBytes = 0;
            for (int i = 0; i < BATCH_FRAMES && channel.isWritable(); i++) {
                synchronized (this) {
                    if (closed || size == 0) break;
                    if (i > 0 && slots[head].header.frameLength() > BATCH_BYTES - sentBytes) break;
                    active = poll();
                    synchronized (active) { active.state = WRITING; }
                }
                sentBytes += active.header.frameLength();
                context.write(active.bufferForWrite(), active.promise);
                active = null;
            }
            if (sentBytes != 0) context.flush();
        } catch (RuntimeException | Error failure) {
            if (active != null) active.uncertain();
            try { failQueue(WRITE_FAILED); } finally { channel.close(); }
            if (failure instanceof Error fatal) throw fatal;
        } finally {
            synchronized (this) { scheduled = false; }
        }
        requestDrain();
    }

    private PreparedWrite poll() {
        if (size == 0) return null;
        var next = slots[head];
        slots[head] = null;
        if (++head == slots.length) head = 0;
        size--;
        return next;
    }

    @Override public void close() { failQueue(CLOSED); }

    private void failQueue(PreparedWrite.Outcome reason) {
        synchronized (this) {
            if (closed) return;
            closed = true;
        }
        for (;;) {
            PreparedWrite next;
            synchronized (this) { next = poll(); }
            if (next == null) return;
            next.discardQueued(reason);
        }
    }

    private final class Events extends ChannelInboundHandlerAdapter {
        @Override public void handlerAdded(ChannelHandlerContext ctx) { context = ctx; }

        @Override public void channelWritabilityChanged(ChannelHandlerContext ctx) {
            ctx.fireChannelWritabilityChanged();
            requestDrain();
        }

        @Override public void channelInactive(ChannelHandlerContext ctx) {
            try { close(); } finally { ctx.fireChannelInactive(); }
        }

        @Override public void handlerRemoved(ChannelHandlerContext ctx) { close(); }
    }
}
