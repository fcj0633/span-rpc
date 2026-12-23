package edu.swu.fcj.spanrpc.lifecycle;

import edu.swu.fcj.spanrpc.error.Failure;
import edu.swu.fcj.spanrpc.error.FailureOrigin;
import edu.swu.fcj.spanrpc.error.FailureStage;
import edu.swu.fcj.spanrpc.error.RpcErrorCode;

import java.util.Objects;

/** 唯一启动结果。失败原因仅包含已确定的本地语义。 */
public record StartOutcome(Kind kind, Failure failure) {
    public enum Kind { SUCCESS, FAILED, TIMED_OUT, ABORTED }

    public StartOutcome {
        Objects.requireNonNull(kind, "kind");
        if (kind == Kind.SUCCESS) {
            if (failure != null) {
                throw new IllegalArgumentException("Successful startup cannot carry failure");
            }
        } else {
            Objects.requireNonNull(failure, "failure");
            if (failure.origin() != FailureOrigin.LOCAL) {
                throw new IllegalArgumentException("Startup failure must be local");
            }
            if (kind == Kind.TIMED_OUT && !matches(failure, RpcErrorCode.NOT_READY)
                    || kind == Kind.ABORTED && !matches(failure, RpcErrorCode.CLOSING)) {
                throw new IllegalArgumentException("Inconsistent startup outcome");
            }
        }
    }

    private static boolean matches(Failure failure, RpcErrorCode code) {
        return failure.code() == code && failure.stage() == FailureStage.LIFECYCLE;
    }
}
