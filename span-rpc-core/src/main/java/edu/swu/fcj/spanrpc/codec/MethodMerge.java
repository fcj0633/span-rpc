package edu.swu.fcj.spanrpc.codec;

import edu.swu.fcj.spanrpc.model.ServiceMethod;
import edu.swu.fcj.spanrpc.model.TypeShape;
import java.util.ArrayList;
import java.util.List;

/** 每个槽仅从真实有效声明选取完整形状。 */
final class MethodMerge {
    record Roots(List<TypeShape> arguments, TypeShape result) {}

    private final PrepareBudget budget;
    private final ShapeResolver resolver;

    MethodMerge(PrepareBudget budget, ShapeResolver resolver) {
        this.budget = budget;
        this.resolver = resolver;
    }

    Roots merge(ServiceMethod method) {
        var views = method.views();
        var arguments = new ArrayList<TypeShape>();
        for (int i = 0; i < views.getFirst().parameterTypes().size(); i++) {
            int slot = i;
            budget.charge(views.size());
            try {
                arguments.add(choose(views.stream().map(v -> v.parameterTypes().get(slot)).toList(), false));
            } catch (UnsupportedShape unsupported) {
                throw unsupported.at("argument[" + slot + "]");
            }
        }
        budget.charge(views.size());
        TypeShape result;
        try {
            result = choose(views.stream().map(ServiceMethod.DeclarationView::returnType).toList(), true);
        } catch (UnsupportedShape unsupported) {
            throw unsupported.at("return");
        }
        for (var view : views) {
            budget.charge(1);
            for (int i = 0; i < arguments.size(); i++) {
                checkErasure(view.descriptor().parameterTypes().get(i), arguments.get(i));
            }
            checkErasure(view.descriptor().returnType(), result);
        }
        budget.charge(arguments.size());
        return new Roots(List.copyOf(arguments), result);
    }

    private void checkErasure(Class<?> declared, TypeShape shape) {
        Class<?> actual = ValueTypes.recoveryClass(resolver.erasure(shape));
        if (!declared.isAssignableFrom(actual)) {
            throw new PlanFailure(PlanFailure.Reason.INTERNAL, "Prepared method erasure mismatch");
        }
    }

    private TypeShape choose(List<TypeShape> views, boolean result) {
        var candidates = new ArrayList<TypeShape>();
        for (var view : views) {
            if (resolver.complete(view) && candidates.stream().noneMatch(c -> budget.same(c, view))) {
                candidates.add(view);
            }
        }
        if (candidates.isEmpty()) throw new UnsupportedShape(PlanReason.UNBOUND);
        TypeShape winner = null;
        for (var candidate : candidates) {
            boolean valid = true;
            for (var other : views) {
                budget.charge(1);
                if (!(result ? resolver.narrower(candidate, other, false)
                        : budget.same(candidate, other) || resolver.rawAlias(candidate, other))) {
                    valid = false;
                    break;
                }
            }
            if (valid) {
                if (winner != null) throw new UnsupportedShape(PlanReason.CONFLICT);
                winner = candidate;
            }
        }
        if (winner == null) throw new UnsupportedShape(PlanReason.CONFLICT);
        return winner;
    }
}
