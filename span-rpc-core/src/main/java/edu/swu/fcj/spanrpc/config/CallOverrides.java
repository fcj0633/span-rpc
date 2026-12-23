package edu.swu.fcj.spanrpc.config;

/** 允许覆盖的调用策略。null 字段表示未设置，显式输入立即校验。 */
public record CallOverrides(Integer timeoutMillis, LoadBalanceMode balance) {
    public CallOverrides {
        if (timeoutMillis != null && timeoutMillis <= 0) {
            throw new IllegalArgumentException("call.timeoutMillis must be positive");
        }
    }
}
