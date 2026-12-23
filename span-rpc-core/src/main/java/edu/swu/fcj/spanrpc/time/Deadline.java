package edu.swu.fcj.spanrpc.time;

import java.util.Objects;

/** 固定起点与有限预算。所有采样须来自同一单调时间源。 */
public final class Deadline {
    private final NanoClock clock;
    private final long startNanos;
    private final long durationNanos;

    private Deadline(NanoClock clock, long startNanos, long durationNanos) {
        this.clock = clock;
        this.startNanos = startNanos;
        this.durationNanos = durationNanos;
    }

    public static Deadline afterMillis(NanoClock clock, int millis) {
        Objects.requireNonNull(clock, "clock");
        long duration = checkedNanos(millis);
        return new Deadline(clock, clock.nanoTime(), duration);
    }

    /** 内部入口：capturedNanos 必须是该 clock 在对应逻辑基点取得的样本。 */
    public static Deadline fromStart(NanoClock clock, long capturedNanos, int millis) {
        Objects.requireNonNull(clock, "clock");
        return new Deadline(clock, capturedNanos, checkedNanos(millis));
    }

    private static long checkedNanos(int millis) {
        if (millis <= 0) {
            throw new IllegalArgumentException("timeoutMillis must be positive");
        }
        return Math.multiplyExact((long) millis, 1_000_000L);
    }

    public long remainingNanos() {
        return remainingNanosAt(clock.nanoTime());
    }

    /** 同源样本。使用差值回绕语义，有效比较跨度必须小于半个时钟周期。 */
    public long remainingNanosAt(long sampledNow) {
        long elapsed = sampledNow - startNanos;
        if (elapsed < 0 || elapsed >= durationNanos) {
            return 0L;
        }
        return durationNanos - elapsed;
    }

    public boolean expired() {
        return remainingNanos() == 0;
    }

    public long minimumRemainingNanos(Deadline other) {
        Objects.requireNonNull(other, "other");
        if (clock != other.clock) {
            throw new IllegalArgumentException("Deadlines must use the same clock");
        }
        long now = clock.nanoTime();
        return Math.min(remainingNanosAt(now), other.remainingNanosAt(now));
    }

    /** 仅用于有限毫秒等待。返回零时调用方必须走到期分支。 */
    public long remainingMillisCeil() {
        long nanos = remainingNanos();
        return nanos == 0 ? 0 : 1 + (nanos - 1) / 1_000_000L;
    }
}
