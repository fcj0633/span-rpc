package edu.swu.fcj.spanrpc.codec;

/** 仅由明确的类型或属性合同拒绝产生，不能替代整体准备错误。 */
final class UnsupportedShape extends RuntimeException {
    final PlanReason reason;
    final String position;
    UnsupportedShape(PlanReason reason) {
        this(reason, "");
    }

    private UnsupportedShape(PlanReason reason, String position) {
        super(reason.name());
        this.reason = reason;
        this.position = position;
    }

    UnsupportedShape at(String location) {
        String combined = position.isEmpty() ? location : location + "/" + position;
        return new UnsupportedShape(reason, combined.substring(0, Math.min(128, combined.length())));
    }
}
