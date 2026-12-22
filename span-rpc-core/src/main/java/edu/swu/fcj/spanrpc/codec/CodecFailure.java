package edu.swu.fcj.spanrpc.codec;

import java.io.IOException;
import java.util.Objects;

/** 中立转换失败，仅携带受控原因、方向及本地位置。 */
public final class CodecFailure extends IOException {
    public enum Reason { TYPE, SHAPE, NUMBER, MALFORMED, LIMIT, CYCLE, ACCESS, IO, STOPPED, RESOURCE, INTERNAL }

    private final Reason reason;
    private final Operation.Direction direction;
    private final String position;

    public CodecFailure(Reason reason, Operation.Direction direction) {
        this(reason, direction, "$");
    }

    CodecFailure(Reason reason, Operation.Direction direction, String position) {
        super(Objects.requireNonNull(reason).name() + " " + Objects.requireNonNull(direction).name() + " " + position);
        this.reason = reason;
        this.direction = direction;
        this.position = position;
    }

    public Reason reason() { return reason; }
    public Operation.Direction direction() { return direction; }
    public String position() { return position; }

    /** 交付固定诊断，避免携带库或用户异常文本及关闭异常链。 */
    public CodecFailure safeCopy(Throwable source) {
        var result = new CodecFailure(reason, direction, position);
        for (Throwable suppressed : source.getSuppressed()) {
            if (suppressed instanceof Error fatal) throw fatal;
        }
        if (source.getSuppressed().length > 0) result.addSuppressed(new IOException("Local cleanup failed"));
        return result;
    }
}
