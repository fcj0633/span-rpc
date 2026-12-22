package edu.swu.fcj.spanrpc.codec;

/** 核心内部的实际字节容量许可；实现须支持并发快速接纳及唯一归还。 */
@FunctionalInterface
public interface ByteCapacity {
    /** bytes 为正数；不足立即返回 null，失败不得取得部分容量。 */
    Reservation tryAcquire(int bytes);

    @FunctionalInterface
    interface Reservation {
        void release();
    }
}
