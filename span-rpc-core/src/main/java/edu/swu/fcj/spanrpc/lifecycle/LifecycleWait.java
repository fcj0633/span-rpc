package edu.swu.fcj.spanrpc.lifecycle;

import edu.swu.fcj.spanrpc.time.Deadline;

import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** 共享关闭预算的内部等待，调用方持有 monitor 并负责发布状态后通知。 */
public final class LifecycleWait {
    private LifecycleWait() {}

    public static void until(Object monitor, Deadline deadline, BooleanSupplier done) {
        boolean interrupted = false;
        try {
            while (!done.getAsBoolean()) {
                long remaining = deadline.remainingNanos();
                if (remaining == 0) return;
                try {
                    TimeUnit.NANOSECONDS.timedWait(monitor, remaining);
                } catch (InterruptedException signal) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
