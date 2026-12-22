package edu.swu.fcj.spanrpc.codec;

/** 整体准备失败；消息采用固定本地诊断。 */
public final class PlanFailure extends RuntimeException {
    public enum Reason { PREPARE_LIMIT, INTERNAL, NO_READY }

    private final Reason reason;

    PlanFailure(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
