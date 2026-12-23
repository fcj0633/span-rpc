package edu.swu.fcj.spanrpc.config;

/** 实例级有限启动、失败清理及关闭期限，单位均为毫秒。 */
public record LifecycleConfig(int startupTimeoutMillis, int startupCleanupTimeoutMillis, int closeTimeoutMillis) {
    public LifecycleConfig {
        requirePositive(startupTimeoutMillis, "lifecycle.startupTimeoutMillis");
        requirePositive(startupCleanupTimeoutMillis, "lifecycle.startupCleanupTimeoutMillis");
        requirePositive(closeTimeoutMillis, "lifecycle.closeTimeoutMillis");
    }

    public static LifecycleConfig defaults() {
        return new LifecycleConfig(10_000, 5_000, 5_000);
    }

    private static void requirePositive(int value, String field) {
        if (value <= 0) {
            throw new IllegalArgumentException(field + " must be positive");
        }
    }
}
