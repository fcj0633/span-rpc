package edu.swu.fcj.spanrpc.error;

import java.lang.reflect.InvocationTargetException;
import java.util.Objects;

import static edu.swu.fcj.spanrpc.error.ExecutionEvidence.*;
import static edu.swu.fcj.spanrpc.error.FailureStage.*;

/** 固定远端错误表。显式线标识和本地分类、阶段及证据绑定。 */
public enum RemoteErrorCode {
    REQUEST_PROTOCOL("REQUEST_PROTOCOL", RpcErrorCode.PROTOCOL, REQUEST_ROUTE,
            NOT_EXECUTED, "Invalid request protocol"),
    SERVICE_NOT_FOUND("SERVICE_NOT_FOUND", RpcErrorCode.SERVICE_NOT_FOUND, REQUEST_ROUTE,
            NOT_EXECUTED, "Service not found"),
    METHOD_NOT_FOUND("METHOD_NOT_FOUND", RpcErrorCode.METHOD_NOT_FOUND, REQUEST_ROUTE,
            NOT_EXECUTED, "Method not found"),
    REQUEST_PARAMETER("REQUEST_PARAMETER", RpcErrorCode.PARAMETER, REQUEST_DECODE,
            NOT_EXECUTED, "Invalid RPC arguments"),
    REQUEST_CONVERSION("REQUEST_CONVERSION", RpcErrorCode.CONVERSION, REQUEST_DECODE,
            NOT_EXECUTED, "Request conversion failed"),
    SERVER_NOT_READY("SERVER_NOT_READY", RpcErrorCode.NOT_READY, SERVER_ADMISSION,
            NOT_EXECUTED, "Server not ready"),
    SERVER_CLOSING("SERVER_CLOSING", RpcErrorCode.CLOSING, SERVER_ADMISSION,
            NOT_EXECUTED, "Server closing"),
    SERVER_BUSY("SERVER_BUSY", RpcErrorCode.SERVER_BUSY, SERVER_ADMISSION,
            NOT_EXECUTED, "Server capacity unavailable"),
    BUSINESS("BUSINESS", RpcErrorCode.REMOTE_BUSINESS, FailureStage.BUSINESS,
            ENTERED, "Remote business failed"),
    RESPONSE_FAILURE("RESPONSE_FAILURE", RpcErrorCode.RESPONSE_FAILURE, REMOTE_RESPONSE,
            ENTERED, "Remote response failed"),
    REMOTE_INTERNAL("REMOTE_INTERNAL", RpcErrorCode.INTERNAL, REMOTE_RESPONSE,
            UNKNOWN, "Internal remote failure");

    private static final RemoteErrorCode[] TABLE = values();

    private final String categoryId;
    private final RpcErrorCode code;
    private final FailureStage stage;
    private final ExecutionEvidence evidence;
    private final String description;

    RemoteErrorCode(String categoryId, RpcErrorCode code, FailureStage stage,
                    ExecutionEvidence evidence, String description) {
        this.categoryId = categoryId;
        this.code = code;
        this.stage = stage;
        this.evidence = evidence;
        this.description = description;
    }

    public String categoryId() { return categoryId; }
    public RpcErrorCode code() { return code; }
    public FailureStage stage() { return stage; }
    public ExecutionEvidence evidence() { return evidence; }

    /** 提供者拥有可靠执行事实后才可构造固定模板。 */
    public ErrorBody createBody(ExecutionEvidence actualEvidence) {
        if (Objects.requireNonNull(actualEvidence) != evidence) {
            throw new IllegalArgumentException("Inconsistent error execution evidence");
        }
        return new ErrorBody(categoryId, description);
    }

    /**
     * 对已完成匹配和完整恢复的 ErrorBody 映射语义。
     * 关联、真实提交及终态协调由调用方保证。
     */
    public static MappedFailure map(ErrorBody body) {
        Objects.requireNonNull(body);
        String categoryId = body.categoryId();
        RemoteErrorCode remote = find(categoryId);
        if (remote == null) {
            return new MappedFailure(new Failure(RpcErrorCode.REMOTE_FAILURE, REMOTE_RESPONSE,
                    FailureOrigin.REMOTE, categoryId), UNKNOWN);
        }
        return new MappedFailure(new Failure(remote.code, remote.stage,
                FailureOrigin.REMOTE, categoryId), remote.evidence);
    }

    /** 仅由 Method.invoke 的直接调用边界使用，目标异常的内容不参与分类。 */
    public static RemoteErrorCode fromTargetException(InvocationTargetException invocation) {
        Throwable target = Objects.requireNonNull(Objects.requireNonNull(invocation).getTargetException());
        if (target instanceof Error fatal) {
            throw fatal;
        }
        return BUSINESS;
    }

    /** 仅固定远端码和对应固定描述可用于提供者错误输出。 */
    public static boolean isFixedBody(ErrorBody body) {
        if (body == null) return false;
        RemoteErrorCode code = find(body.categoryId());
        return code != null && code.description.equals(body.description());
    }

    static RemoteErrorCode find(String categoryId) {
        for (RemoteErrorCode remote : TABLE) {
            if (remote.categoryId.equals(categoryId)) {
                return remote;
            }
        }
        return null;
    }

    /** 固定表的映射结果；调用者仍需在终态协调中确定是否接纳该证据。 */
    public static final class MappedFailure {
        private final Failure failure;
        private final ExecutionEvidence evidence;

        private MappedFailure(Failure failure, ExecutionEvidence evidence) {
            this.failure = failure;
            this.evidence = evidence;
        }

        public Failure failure() { return failure; }
        public ExecutionEvidence evidence() { return evidence; }
    }
}
