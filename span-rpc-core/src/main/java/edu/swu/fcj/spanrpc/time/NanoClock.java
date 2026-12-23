package edu.swu.fcj.spanrpc.time;

/** 同一 JVM 内的单调时间源。实现必须支持其实际使用者的并发读取。 */
@FunctionalInterface
public interface NanoClock {
    NanoClock SYSTEM = System::nanoTime;

    long nanoTime();
}
