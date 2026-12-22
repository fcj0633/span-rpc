package edu.swu.fcj.spanrpc.codec;

import edu.swu.fcj.spanrpc.model.TypeShape;
import java.util.List;

/** 真实方法的有序参数、正常返回及共享只读属性索引。 */
public record MethodPlan(List<TypeShape> arguments, TypeShape result, BeanIndex beans) {
    public MethodPlan {
        arguments = List.copyOf(arguments);
        java.util.Objects.requireNonNull(result);
        java.util.Objects.requireNonNull(beans);
    }
}
