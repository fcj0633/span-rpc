package edu.swu.fcj.spanrpc.transport;

import edu.swu.fcj.spanrpc.codec.ByteCapacity;
import edu.swu.fcj.spanrpc.protocol.FrameHeader;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelPromise;
import java.util.Optional;

/** 唯一的出站引用，受理前由准备者持有，之后由队列和 Netty 依次持有。 */
public final class PreparedWrite implements AutoCloseable {
    enum State { PREPARED, QUEUED, WRITING, RELEASING, FINISHED }

    public enum Outcome { DISCARDED, CLOSED, WAKE_FAILED, WRITE_FAILED, WRITTEN, RELEASE_UNCERTAIN }

    final TxMailbox owner;
    final ChannelPromise promise;
    final FrameHeader header;
    private final ByteCapacity.Reservation reservation;
    private ByteBuf buffer;
    State state = State.PREPARED;
    private Outcome outcome;

    PreparedWrite(TxMailbox owner, FrameHeader header, ByteBuf buffer, ByteCapacity.Reservation reservation) {
        this.owner = owner;
        this.header = header;
        this.buffer = buffer;
        this.reservation = reservation;
        promise = owner.channel().newPromise();
        promise.setUncancellable();
        promise.addListener(done -> settle(done.isSuccess() ? Outcome.WRITTEN : Outcome.WRITE_FAILED, false));
    }

    public FrameHeader header() { return header; }

    /** 物理写入报告，供后续协调者依据关联身份处理。 */
    public synchronized Optional<Outcome> outcome() { return Optional.ofNullable(outcome); }

    synchronized ByteBuf bufferForWrite() {
        if (state != State.WRITING) throw new IllegalStateException("Frame is not owned by the writer");
        return buffer;
    }

    @Override public void close() {
        synchronized (this) {
            if (state != State.PREPARED) return;
            state = State.RELEASING;
        }
        release(Outcome.DISCARDED, true);
    }

    void discardQueued(Outcome reason) { settle(reason, true); }

    synchronized void uncertain() {
        if (state == State.WRITING) outcome = Outcome.RELEASE_UNCERTAIN;
    }

    private void settle(Outcome reason, boolean local) {
        synchronized (this) {
            if (state != (local ? State.QUEUED : State.WRITING)) return;
            state = State.RELEASING;
        }
        release(reason, local);
    }

    private void release(Outcome success, boolean local) {
        Outcome result = Outcome.RELEASE_UNCERTAIN;
        try {
            if (local) buffer.release();
            if (buffer.refCnt() == 0) {
                buffer = null;
                reservation.release();
                result = success;
            }
        } catch (RuntimeException ignored) {
            // 实际释放不能确认时保留容量和槽，避免许可被二次使用。
        } finally {
            synchronized (this) {
                outcome = result;
                state = State.FINISHED;
            }
        }
    }
}
