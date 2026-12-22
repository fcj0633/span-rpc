package edu.swu.fcj.spanrpc.error;

import java.util.Objects;
import java.util.Optional;

/** 向调用者交付的安全错误。仅保留固定消息及已确定的本地语义。 */
public final class RpcException extends RuntimeException {
    private final Failure failure;
    private final ExecutionSummary executionSummary;

    /** 非调用事件，例如启动或配置失败。 */
    public RpcException(Failure failure) {
        this(failure, null);
    }

    /** 已确定的逻辑调用失败须提供执行摘要。 */
    public RpcException(Failure failure, ExecutionSummary executionSummary) {
        super(message(Objects.requireNonNull(failure)), null, false, true);
        if (failure.origin() == FailureOrigin.REMOTE) {
            validateRemoteSummary(failure, executionSummary);
        }
        this.failure = failure;
        this.executionSummary = executionSummary;
    }

    private static String message(Failure failure) {
        String description = failure.code().description();
        return failure.remoteCategoryId() == null ? description
                : description + " [" + failure.remoteCategoryId() + "]";
    }

    private static void validateRemoteSummary(Failure failure, ExecutionSummary summary) {
        Objects.requireNonNull(summary);
        RemoteErrorCode remote = RemoteErrorCode.find(failure.remoteCategoryId());
        ExecutionEvidence evidence = remote == null ? ExecutionEvidence.UNKNOWN : remote.evidence();
        boolean compatible = switch (evidence) {
            case ENTERED -> summary.hasEntered();
            case UNKNOWN -> summary.hasUnknown();
            case NOT_EXECUTED -> summary.attempts()
                    > (summary.hasEntered() ? 1 : 0) + (summary.hasUnknown() ? 1 : 0);
        };
        if (!compatible) {
            throw new IllegalArgumentException("Inconsistent remote execution summary");
        }
    }

    public RpcErrorCode code() { return failure.code(); }
    public FailureStage stage() { return failure.stage(); }
    public FailureOrigin origin() { return failure.origin(); }
    public Optional<String> remoteCategoryId() { return Optional.ofNullable(failure.remoteCategoryId()); }
    public Optional<ExecutionSummary> executionSummary() { return Optional.ofNullable(executionSummary); }
}
