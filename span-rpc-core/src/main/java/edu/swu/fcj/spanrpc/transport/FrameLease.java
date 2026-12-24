package edu.swu.fcj.spanrpc.transport;

import edu.swu.fcj.spanrpc.codec.ByteCapacity;
import edu.swu.fcj.spanrpc.protocol.FrameHeader;
import java.nio.ByteBuffer;

/** 完整帧和槽位的唯一责任。借用视图在归还前结束使用。 */
public final class FrameLease implements AutoCloseable {
    private final FrameHeader header;
    private final ByteCapacity.Reservation reservation;
    private byte[] bytes;

    FrameLease(FrameHeader header, byte[] bytes, ByteCapacity.Reservation reservation) {
        this.header = header;
        this.bytes = bytes;
        this.reservation = reservation;
    }

    public FrameHeader header() { return header; }

    public synchronized ByteBuffer readOnlyBytes() {
        return ByteBuffer.wrap(borrowBytes()).asReadOnlyBuffer();
    }

    /** 仅限可信协议处理者借用，禁止修改、保留或在 close 后使用。 */
    public synchronized byte[] borrowBytes() {
        if (bytes == null) throw new IllegalStateException("Frame has been released");
        return bytes;
    }

    @Override
    public void close() {
        synchronized (this) {
            if (bytes == null) return;
            bytes = null;
        }
        reservation.release();
    }
}
