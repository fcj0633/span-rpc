package edu.swu.fcj.spanrpc.protocol;

/** 固定诊断，不记录对端字段内容。连接与调用的处置由对应拥有者决定。 */
public final class ProtocolException extends IllegalArgumentException {
    public enum Reason { HEADER, LENGTH, BRANCH, ROUTE, SERVICE_NOT_FOUND, METHOD_NOT_FOUND, METHOD_UNSUPPORTED }

    private final Reason reason;

    public ProtocolException(Reason reason) {
        super("RPC protocol: " + reason.name());
        this.reason = reason;
    }

    public Reason reason() { return reason; }
}
