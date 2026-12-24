package edu.swu.fcj.spanrpc.config;

/** 配置快照中的完整帧上限与部分帧期限。 */
public record TransportConfig(int maxFrameBytes, int partialFrameTimeoutMillis) {
    public static final int MIN_FRAME_BYTES = 128;
    public static final int MAX_FRAME_BYTES = 16 * 1024 * 1024;

    public TransportConfig {
        if (maxFrameBytes < MIN_FRAME_BYTES || maxFrameBytes > MAX_FRAME_BYTES) {
            throw new IllegalArgumentException("transport.maxFrameBytes out of range");
        }
        if (partialFrameTimeoutMillis <= 0) {
            throw new IllegalArgumentException("transport.partialFrameTimeoutMillis must be positive");
        }
    }

    public static TransportConfig defaults() {
        return new TransportConfig(1024 * 1024, 5000);
    }
}
