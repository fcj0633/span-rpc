package edu.swu.fcj.spanrpc.codec;

import edu.swu.fcj.spanrpc.model.TypeShape;

final class PrepareBudget {
    final PrepareLimits limits;
    private long remaining;

    PrepareBudget(PrepareLimits limits) {
        this.limits = limits;
        remaining = limits.maxWork();
    }

    long remainingWork() { return remaining; }

    void charge(long count) {
        if (count < 0 || count > remaining) {
            throw limit("Preparation work limit exceeded");
        }
        remaining -= count;
    }

    void visit(int depth) {
        if (depth > limits.maxShapeDepth()) {
            throw limit("Preparation depth limit exceeded");
        }
        charge(1);
    }

    void inspect(TypeShape shape) { inspect(shape, 1); }

    void inspect(TypeShape shape, int depth) {
        visit(depth);
        switch (shape) {
            case TypeShape.Array a -> inspect(a.component(), depth + 1);
            case TypeShape.Parameterized p -> {
                if (p.owner() != null) inspect(p.owner(), depth + 1);
                for (var argument : p.arguments()) inspect(argument, depth + 1);
            }
            case TypeShape.Wildcard w -> {
                for (var bound : w.upperBounds()) inspect(bound, depth + 1);
                for (var bound : w.lowerBounds()) inspect(bound, depth + 1);
            }
            case TypeShape.Named ignored -> {}
            case TypeShape.Variable ignored -> {}
        }
    }

    boolean same(TypeShape left, TypeShape right) {
        if (left == null || right == null) {
            charge(1);
            return left == right;
        }
        inspect(left);
        inspect(right);
        return left.equals(right);
    }

    static PlanFailure limit(String message) {
        return new PlanFailure(PlanFailure.Reason.PREPARE_LIMIT, message);
    }
}
