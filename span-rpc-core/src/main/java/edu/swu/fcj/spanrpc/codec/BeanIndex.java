package edu.swu.fcj.spanrpc.codec;

import edu.swu.fcj.spanrpc.model.TypeShape;
import java.util.List;
import java.util.Map;

/** 仅用于已分类且已准备的完整 DTO 形状。 */
public final class BeanIndex {
    private final Map<Integer, List<ShapeTable.Entry<BeanAccess>>> buckets;

    BeanIndex(ShapeTable<BeanAccess> beans) {
        buckets = beans.freeze();
    }

    public BeanAccess find(TypeShape shape) {
        var entries = buckets.get(shape.hashCode());
        if (entries != null) {
            for (var entry : entries) {
                if (entry.shape().equals(shape)) return entry.value();
            }
        }
        return null;
    }
}
