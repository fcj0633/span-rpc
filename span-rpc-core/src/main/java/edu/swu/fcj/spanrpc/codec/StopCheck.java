package edu.swu.fcj.spanrpc.codec;

import java.util.Objects;
import java.util.function.BooleanSupplier;

/** 调用方提供的本地推进资格检查；真实时间和生命周期语义由后续协调者接入。 */
@FunctionalInterface
public interface StopCheck {
    void checkpoint() throws CodecFailure;

    /** predicate 由真实工作拥有者提供，只检查短时、可信的推进资格。 */
    static StopCheck forOperation(BooleanSupplier stopRequested, Operation.Direction direction) {
        Objects.requireNonNull(stopRequested, "stopRequested");
        Objects.requireNonNull(direction, "direction");
        return () -> {
            if (stopRequested.getAsBoolean()) {
                throw new CodecFailure(CodecFailure.Reason.STOPPED, direction);
            }
        };
    }
}
