package edu.swu.fcj.spanrpc.transport;

import edu.swu.fcj.spanrpc.codec.ByteCapacity;
import java.util.Objects;
import java.util.concurrent.Semaphore;

/** 多连接共享的待写槽和真实字节许可，持续覆盖准备、排队和写入。 */
public final class WriteAdmission {
    private final int maximum;
    private final Semaphore slots;
    private final ByteCapacity capacity;

    public WriteAdmission(int maxWrites, ByteCapacity capacity) {
        if (maxWrites <= 0) throw new IllegalArgumentException("maxWrites must be positive");
        maximum = maxWrites;
        slots = new Semaphore(maxWrites);
        this.capacity = Objects.requireNonNull(capacity);
    }

    ByteCapacity.Reservation tryAcquire(int size) {
        if (!slots.tryAcquire()) return null;
        ByteCapacity.Reservation bytes;
        try {
            bytes = capacity.tryAcquire(size);
        } catch (RuntimeException | Error failure) {
            slots.release();
            throw failure;
        }
        if (bytes == null) {
            slots.release();
            return null;
        }
        return () -> {
            bytes.release();
            slots.release();
        };
    }

    /** 含未确认释放的责任。 */
    public int outstanding() { return maximum - slots.availablePermits(); }
}
