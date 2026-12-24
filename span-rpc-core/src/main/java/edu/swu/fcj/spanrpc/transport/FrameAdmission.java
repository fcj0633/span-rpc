package edu.swu.fcj.spanrpc.transport;

import edu.swu.fcj.spanrpc.codec.ByteCapacity;
import edu.swu.fcj.spanrpc.protocol.FrameHeader;
import java.util.Objects;
import java.util.concurrent.Semaphore;

/** 同一实例的部分帧和已交接完整帧共用槽位及字节许可。 */
public final class FrameAdmission {
    private final Semaphore slots;
    private final ByteCapacity capacity;

    public FrameAdmission(int maxFrames, ByteCapacity capacity) {
        if (maxFrames <= 0) throw new IllegalArgumentException("maxFrames must be positive");
        slots = new Semaphore(maxFrames);
        this.capacity = Objects.requireNonNull(capacity);
    }

    FrameLease tryOpen(FrameHeader header) {
        if (!slots.tryAcquire()) return null;
        ByteCapacity.Reservation bytes;
        try {
            bytes = capacity.tryAcquire(header.frameLength());
        } catch (RuntimeException | Error failure) {
            slots.release();
            throw failure;
        }
        if (bytes == null) {
            slots.release();
            return null;
        }
        try {
            return new FrameLease(header, new byte[header.frameLength()], () -> release(bytes));
        } catch (RuntimeException | Error failure) {
            try { release(bytes); } catch (RuntimeException | Error cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private void release(ByteCapacity.Reservation reservation) {
        reservation.release();
        slots.release();
    }
}
