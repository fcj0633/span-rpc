package edu.swu.fcj.spanrpc.error;

import java.util.Objects;

/** 逻辑调用的有限执行风险快照。由协调者保证每次尝试恰好计入一次。 */
public record ExecutionSummary(int attempts, boolean hasEntered, boolean hasUnknown) {

    public ExecutionSummary {
        int minimumAttempts = (hasEntered ? 1 : 0) + (hasUnknown ? 1 : 0);
        if (attempts < minimumAttempts) {
            throw new IllegalArgumentException("Inconsistent execution summary");
        }
    }

    /** 已确定零尝试且未提交的调用，或协调者开始累计之前的初始值。 */
    public static ExecutionSummary empty() {
        return new ExecutionSummary(0, false, false);
    }

    public ExecutionSummary append(ExecutionEvidence evidence) {
        Objects.requireNonNull(evidence);
        return new ExecutionSummary(Math.incrementExact(attempts),
                hasEntered || evidence == ExecutionEvidence.ENTERED,
                hasUnknown || evidence == ExecutionEvidence.UNKNOWN);
    }
}
