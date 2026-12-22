package edu.swu.fcj.spanrpc.codec;

import java.util.function.IntFunction;

import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;

/** 一份实际数组及其许可。始终先解除引用，再归还许可。 */
final class OwnedBytes implements AutoCloseable {
    private byte[] bytes;
    private ByteCapacity.Reservation reservation;
    private final Operation.Direction direction;

    private OwnedBytes(byte[] bytes, ByteCapacity.Reservation reservation, Operation.Direction direction) {
        this.bytes = bytes;
        this.reservation = reservation;
        this.direction = direction;
    }

    static OwnedBytes allocate(int capacity, ByteCapacity capacities, Operation operation,
                               IntFunction<byte[]> allocator) throws CodecFailure {
        operation.checkpoint();
        if (capacity == 0) return new OwnedBytes(new byte[0], null, operation.direction());
        ByteCapacity.Reservation permit = capacities.tryAcquire(capacity);
        if (permit == null) throw operation.failure(RESOURCE);
        byte[] allocated = null;
        try {
            operation.checkpoint();
            allocated = allocator.apply(capacity);
            if (allocated == null || allocated.length != capacity) throw operation.failure(INTERNAL);
            return new OwnedBytes(allocated, permit, operation.direction());
        } catch (CodecFailure | RuntimeException | Error failure) {
            allocated = null;
            try {
                release(permit, operation.direction());
            } catch (CodecFailure cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    byte[] bytes() { return bytes; }

    @Override
    public void close() throws CodecFailure {
        bytes = null;
        ByteCapacity.Reservation permit = reservation;
        reservation = null;
        if (permit != null) release(permit, direction);
    }

    private static void release(ByteCapacity.Reservation permit, Operation.Direction direction) throws CodecFailure {
        try {
            permit.release();
        } catch (RuntimeException failure) {
            // 许可提供者保留实际未归还的账目；不能重复尝试释放未知状态。
            throw new CodecFailure(INTERNAL, direction);
        }
    }
}
