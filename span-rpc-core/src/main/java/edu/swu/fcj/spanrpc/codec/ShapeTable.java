package edu.swu.fcj.spanrpc.codec;

import edu.swu.fcj.spanrpc.model.TypeShape;
import java.util.*;

/** 结构键查表时显式计量散列及每个碰撞比较，冻结后只保留普通只读桶。 */
final class ShapeTable<V> {
    record Entry<V>(TypeShape shape, V value) {}

    private final Map<Integer, List<Entry<V>>> buckets = new HashMap<>();
    private final PrepareBudget budget;
    private int size;

    ShapeTable(PrepareBudget budget) {
        this.budget = budget;
    }

    int size() { return size; }

    V get(TypeShape shape) {
        budget.inspect(shape);
        var entries = buckets.get(shape.hashCode());
        if (entries != null) {
            for (var entry : entries) {
                if (budget.same(shape, entry.shape())) return entry.value();
            }
        }
        return null;
    }

    void add(TypeShape shape, V value) {
        budget.inspect(shape);
        var entries = buckets.computeIfAbsent(shape.hashCode(), ignored -> new ArrayList<>());
        // 调用方已确认不存在该结构键；同 hash 的其他键已经在 get 中计量。
        budget.charge(1);
        entries.add(new Entry<>(shape, value));
        size++;
    }

    void merge(ShapeTable<V> staged) {
        for (var entries : staged.buckets.values()) {
            for (var entry : entries) {
                budget.charge(1);
                if (get(entry.shape()) != null) {
                    throw new PlanFailure(PlanFailure.Reason.INTERNAL, "Duplicate staged shape");
                }
                add(entry.shape(), entry.value());
            }
        }
    }

    Map<Integer, List<Entry<V>>> freeze() {
        budget.charge((long) size + buckets.size());
        var frozen = new HashMap<Integer, List<Entry<V>>>();
        buckets.forEach((hash, entries) -> frozen.put(hash, List.copyOf(entries)));
        return Collections.unmodifiableMap(frozen);
    }
}
