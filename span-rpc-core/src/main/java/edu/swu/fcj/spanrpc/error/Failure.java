package edu.swu.fcj.spanrpc.error;

import java.util.Objects;

import static edu.swu.fcj.spanrpc.error.FailureOrigin.LOCAL;
import static edu.swu.fcj.spanrpc.error.FailureStage.*;
import static edu.swu.fcj.spanrpc.error.RpcErrorCode.*;

/** 内部不可变失败事实。执行证据由实际责任所有者另行确定。 */
public record Failure(RpcErrorCode code, FailureStage stage, FailureOrigin origin, String remoteCategoryId) {

    public Failure {
        Objects.requireNonNull(code);
        Objects.requireNonNull(stage);
        Objects.requireNonNull(origin);
        if (origin == LOCAL) {
            if (remoteCategoryId != null || !validLocalStage(code, stage)) {
                throw new IllegalArgumentException("Inconsistent local failure");
            }
        } else {
            ErrorBody.validateCategory(remoteCategoryId);
            RemoteErrorCode remote = RemoteErrorCode.find(remoteCategoryId);
            RpcErrorCode expectedCode = remote == null ? REMOTE_FAILURE : remote.code();
            FailureStage expectedStage = remote == null ? REMOTE_RESPONSE : remote.stage();
            if (code != expectedCode || stage != expectedStage) {
                throw new IllegalArgumentException("Inconsistent remote failure");
            }
        }
    }

    public static Failure local(RpcErrorCode code, FailureStage stage) {
        return new Failure(code, stage, LOCAL, null);
    }

    // 仅约束已确认的专属阶段；其余失败由具体模块提供真实发生位置。
    private static boolean validLocalStage(RpcErrorCode code, FailureStage stage) {
        if (stage == REMOTE_RESPONSE || code == REMOTE_FAILURE) {
            return false;
        }
        return switch (code) {
            case TIMEOUT, INTERRUPTED -> stage == CALL_CONTROL;
            case CONNECTION -> stage == CONNECT;
            case REMOTE_BUSINESS -> stage == BUSINESS;
            case SERVER_BUSY -> stage == REQUEST_ROUTE || stage == REQUEST_DECODE || stage == SERVER_ADMISSION;
            case RESPONSE_FAILURE -> stage == RESPONSE_ENCODE || stage == RESPONSE_SEND;
            default -> true;
        };
    }
}
