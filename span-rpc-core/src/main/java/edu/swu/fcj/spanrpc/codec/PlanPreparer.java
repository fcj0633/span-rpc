package edu.swu.fcj.spanrpc.codec;

import edu.swu.fcj.spanrpc.model.MethodCatalog;
import edu.swu.fcj.spanrpc.model.ServiceMethod;
import edu.swu.fcj.spanrpc.model.TypeShape;
import java.lang.annotation.AnnotationFormatError;
import java.util.*;

/** 单线程、单目录准备。成功后交付完整不可变计划及唯一共享 BeanIndex。 */
public final class PlanPreparer {
    public Map<ServiceMethod, PlanEntry> prepare(MethodCatalog catalog, PrepareLimits limits, StructureLimits structures) {
        Objects.requireNonNull(limits);
        return prepare(catalog, new PrepareBudget(limits), structures);
    }

    Map<ServiceMethod, PlanEntry> prepare(MethodCatalog catalog, PrepareBudget budget, StructureLimits structures) {
        Objects.requireNonNull(catalog);
        Objects.requireNonNull(structures);
        try {
            return new Preparation(budget, structures.maxChars()).prepare(catalog);
        } catch (PlanFailure failure) {
            throw failure;
        } catch (RuntimeException | LinkageError | AnnotationFormatError failure) {
            throw new PlanFailure(PlanFailure.Reason.INTERNAL, "Cannot prepare trusted method metadata");
        }
    }

    private record Pending(TypeShape shape, String position) {}
    private static final TypeShape VOID = new TypeShape.Named(void.class);

    private static final class Preparation {
        private final PrepareBudget budget;
        private final ShapeResolver resolver;
        private final MethodMerge merge;
        private final BeanPreparer beanPreparer;
        private final ShapeTable<Boolean> attempted;
        private final ShapeTable<BeanAccess> completed;

        Preparation(PrepareBudget budget, int maxChars) {
            this.budget = budget;
            resolver = new ShapeResolver(budget);
            merge = new MethodMerge(budget, resolver);
            beanPreparer = new BeanPreparer(budget, resolver, maxChars);
            attempted = new ShapeTable<>(budget);
            completed = new ShapeTable<>(budget);
        }

        Map<ServiceMethod, PlanEntry> prepare(MethodCatalog catalog) {
            budget.charge(catalog.entries().size());
            var methods = new ArrayList<>(catalog.entries().values());
            methods.sort(this::compareMethods);
            var roots = new IdentityHashMap<ServiceMethod, MethodMerge.Roots>();
            var entries = new IdentityHashMap<ServiceMethod, PlanEntry>();
            for (ServiceMethod method : methods) {
                budget.charge(1);
                try {
                    var chosen = merge.merge(method);
                    closure(chosen);
                    roots.put(method, chosen);
                } catch (UnsupportedShape unsupported) {
                    entries.put(method, new PlanEntry.Unsupported(unsupported.reason,
                            unsupported.position.isEmpty() ? "method" : unsupported.position));
                }
            }
            if (roots.isEmpty()) {
                throw new PlanFailure(PlanFailure.Reason.NO_READY, "No supported method plan");
            }
            var index = new BeanIndex(completed);
            for (var ready : roots.entrySet()) {
                var chosen = ready.getValue();
                budget.charge(1L + chosen.arguments().size());
                entries.put(ready.getKey(), new PlanEntry.Ready(new MethodPlan(chosen.arguments(), chosen.result(), index)));
            }
            budget.charge(entries.size());
            if (entries.size() != catalog.entries().size()) {
                throw new PlanFailure(PlanFailure.Reason.INTERNAL, "Incomplete prepared directory");
            }
            return Collections.unmodifiableMap(entries);
        }

        private int compareMethods(ServiceMethod left, ServiceMethod right) {
            budget.charge(1);
            var a = left.signature();
            var b = right.signature();
            int order = a.methodName().compareTo(b.methodName());
            if (order != 0) return order;
            int count = Math.min(a.parameterTypeNames().size(), b.parameterTypeNames().size());
            for (int i = 0; i < count; i++) {
                budget.charge(1);
                order = a.parameterTypeNames().get(i).compareTo(b.parameterTypeNames().get(i));
                if (order != 0) return order;
            }
            return Integer.compare(a.parameterTypeNames().size(), b.parameterTypeNames().size());
        }

        private void closure(MethodMerge.Roots roots) {
            var pending = new ArrayDeque<Pending>();
            for (int i = 0; i < roots.arguments().size(); i++) {
                enqueue(pending, roots.arguments().get(i), "argument[" + i + "]");
            }
            if (!budget.same(roots.result(), VOID)) enqueue(pending, roots.result(), "return");
            var visited = new ShapeTable<Boolean>(budget);
            var staged = new ShapeTable<BeanAccess>(budget);
            while (!pending.isEmpty()) {
                budget.charge(1);
                Pending next = pending.removeFirst();
                TypeShape shape = next.shape();
                if (attempted.get(shape) == null) {
                    if (attempted.size() == budget.limits.maxShapes()) {
                        throw PrepareBudget.limit("Preparation shape count limit exceeded");
                    }
                    attempted.add(shape, true);
                }
                if (visited.get(shape) != null || completed.get(shape) != null) continue;
                visited.add(shape, true);
                try {
                    expand(next, pending, staged);
                } catch (UnsupportedShape unsupported) {
                    throw unsupported.at(next.position());
                }
            }
            completed.merge(staged);
        }

        private void expand(Pending next, Deque<Pending> pending, ShapeTable<BeanAccess> staged) {
            TypeShape shape = next.shape();
            if (!resolver.complete(shape)) throw new UnsupportedShape(PlanReason.UNBOUND);
            Class<?> raw = resolver.erasure(shape);
            switch (ValueTypes.kind(shape, raw, budget)) {
                case SCALAR -> { }
                case ARRAY -> enqueue(pending, ((TypeShape.Array) shape).component(), child(next, "component"));
                case LIST, SET, MAP -> {
                    var arguments = ((TypeShape.Parameterized) shape).arguments();
                    for (int i = 0; i < arguments.size(); i++) {
                        enqueue(pending, arguments.get(i), child(next, "element[" + i + "]"));
                    }
                }
                case BEAN -> {
                    BeanAccess access = beanPreparer.prepare(shape, raw);
                    staged.add(shape, access);
                    for (PropertySlot slot : access.properties()) {
                        enqueue(pending, slot.type(), child(next, slot.name()));
                    }
                }
            }
        }

        private String child(Pending parent, String name) {
            String path = parent.position() + "/" + name;
            return path.substring(0, Math.min(128, path.length()));
        }

        private void enqueue(Deque<Pending> pending, TypeShape shape, String position) {
            budget.charge(1);
            pending.addLast(new Pending(shape, position));
        }
    }
}
