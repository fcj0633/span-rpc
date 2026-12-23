package edu.swu.fcj.spanrpc.config;

import java.util.Objects;

/** 已合并的固定调用策略，每个适用字段独立覆盖。 */
public record CallPolicy(int timeoutMillis, LoadBalanceMode balance) {
    public static final int DEFAULT_TIMEOUT_MILLIS = 3000;

    public CallPolicy {
        if (timeoutMillis <= 0) {
            throw new IllegalArgumentException("call.timeoutMillis must be positive");
        }
        Objects.requireNonNull(balance, "call.balance");
    }

    public static CallPolicy defaults() {
        return new CallPolicy(DEFAULT_TIMEOUT_MILLIS, LoadBalanceMode.ROUND_ROBIN);
    }

    public CallPolicy override(CallOverrides overrides) {
        if (overrides == null) {
            return this;
        }
        return new CallPolicy(overrides.timeoutMillis() == null ? timeoutMillis : overrides.timeoutMillis(),
                overrides.balance() == null ? balance : overrides.balance());
    }
}
