package edu.swu.fcj.spanrpc.codec;

import java.nio.ByteBuffer;

/** 封存后唯一容量持有者。视图仅由当前持有者在真实使用期间借用。 */
public final class SealedBody implements AutoCloseable {
    private OwnedBytes owned;
    private final int length;
    private final int capacity;

    SealedBody(OwnedBytes owned, int length) {
        this.owned = owned;
        this.length = length;
        capacity = owned.bytes().length;
    }

    public int length() { return length; }
    public int capacity() { return capacity; }

    /** 有效区只读视图；持有者须等待所有借用结束后才关闭。 */
    public synchronized ByteBuffer readOnlyBytes() {
        if (owned == null) throw new IllegalStateException("Body has been released");
        return ByteBuffer.wrap(owned.bytes(), 0, length).slice().asReadOnlyBuffer();
    }

    @Override
    public void close() throws CodecFailure {
        OwnedBytes released;
        synchronized (this) {
            released = owned;
            owned = null;
        }
        // 唯一取走所有权的线程在锁外清理实际数组和许可。
        if (released != null) released.close();
    }
}
