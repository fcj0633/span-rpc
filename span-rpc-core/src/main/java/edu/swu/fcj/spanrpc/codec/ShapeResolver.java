package edu.swu.fcj.spanrpc.codec;

import edu.swu.fcj.spanrpc.model.TypeShape;
import edu.swu.fcj.spanrpc.model.TypeShape.*;
import java.lang.reflect.*;
import java.util.*;

/** DTO 上下文与返回投影共用有限反射类型替换。 */
final class ShapeResolver {
    private final PrepareBudget budget;

    ShapeResolver(PrepareBudget budget) { this.budget = budget; }

    Class<?> erasure(TypeShape shape) {
        budget.inspect(shape);
        return erased(shape);
    }

    private Class<?> erased(TypeShape shape) {
        return switch (shape) {
            case Named n -> n.type();
            case Parameterized p -> p.rawClass();
            case TypeShape.Array a -> {
                Class<?> component = erased(a.component());
                yield component == null ? null : component.arrayType();
            }
            default -> null;
        };
    }

    boolean complete(TypeShape shape) {
        return complete(shape, false);
    }

    private boolean complete(TypeShape shape, boolean symbolic) {
        budget.inspect(shape);
        return completeTree(shape, symbolic);
    }

    private boolean completeTree(TypeShape shape, boolean symbolic) {
        return switch (shape) {
            case Named n -> {
                var variables = n.type().getTypeParameters();
                budget.charge(variables.length);
                yield variables.length == 0 && !nonStaticMember(n.type());
            }
            case TypeShape.Array a -> completeTree(a.component(), symbolic);
            case Parameterized p -> {
                Class<?> enclosing = p.rawClass().getDeclaringClass();
                boolean owner = enclosing == null ? p.owner() == null
                        : !nonStaticMember(p.rawClass()) && p.owner() instanceof Named n && n.type() == enclosing;
                yield owner && p.arguments().stream().allMatch(arg -> completeTree(arg, symbolic));
            }
            case Variable ignored -> symbolic;
            case Wildcard ignored -> false;
        };
    }

    static boolean nonStaticMember(Class<?> type) {
        return type.isMemberClass() && !Modifier.isStatic(type.getModifiers());
    }

    boolean rawAlias(TypeShape full, TypeShape other) {
        budget.inspect(full);
        budget.inspect(other);
        return rawAliasTree(full, other);
    }

    private boolean rawAliasTree(TypeShape full, TypeShape other) {
        if (full instanceof TypeShape.Array a && other instanceof TypeShape.Array b) {
            return rawAliasTree(a.component(), b.component());
        }
        return full instanceof Parameterized p && other instanceof Named n && p.rawClass() == n.type();
    }

    TypeShape resolve(Type t, Map<TypeVariable<?>, TypeShape> env, int depth) {
        budget.visit(depth);
        return switch (t) {
            case Class<?> c -> c.isArray() ? new TypeShape.Array(resolve(c.componentType(), env, depth + 1)) : new Named(c);
            case GenericArrayType a -> new TypeShape.Array(resolve(a.getGenericComponentType(), env, depth + 1));
            case TypeVariable<?> v -> {
                TypeShape binding = env.get(v);
                if (binding == null) yield new Variable(v);
                budget.inspect(binding, depth);
                yield binding;
            }
            case ParameterizedType p -> {
                if (!(p.getRawType() instanceof Class<?> raw)) throw new UnsupportedShape(PlanReason.UNBOUND);
                Type owner = p.getOwnerType();
                yield new Parameterized(raw, owner == null ? null : resolve(owner, env, depth + 1),
                        resolveAll(p.getActualTypeArguments(), env, depth + 1));
            }
            case WildcardType w -> new Wildcard(resolveAll(w.getUpperBounds(), env, depth + 1),
                    resolveAll(w.getLowerBounds(), env, depth + 1));
            default -> throw new UnsupportedShape(PlanReason.UNBOUND);
        };
    }

    private List<TypeShape> resolveAll(Type[] types, Map<TypeVariable<?>, TypeShape> env, int depth) {
        budget.charge(types.length);
        var result = new ArrayList<TypeShape>(types.length);
        for (Type type : types) result.add(resolve(type, env, depth));
        return result;
    }

    Map<TypeVariable<?>, TypeShape> bindings(TypeShape shape) {
        if (!(shape instanceof Parameterized p)) return Map.of();
        var variables = p.rawClass().getTypeParameters();
        budget.charge(variables.length);
        var bindings = new HashMap<TypeVariable<?>, TypeShape>();
        for (int i = 0; i < variables.length; i++) bindings.put(variables[i], p.arguments().get(i));
        return bindings;
    }

    TypeShape symbolic(Class<?> type) {
        var variables = type.getTypeParameters();
        budget.charge(variables.length);
        if (variables.length == 0) return new Named(type);
        var shapes = new ArrayList<TypeShape>(variables.length);
        for (var variable : variables) shapes.add(new Variable(variable));
        return new Parameterized(type, type.getDeclaringClass() == null ? null : new Named(type.getDeclaringClass()), shapes);
    }

    private List<Type> edges(Class<?> type) {
        Type[] interfaces = type.getGenericInterfaces();
        budget.charge(interfaces.length);
        var result = new ArrayList<Type>(List.of(interfaces));
        Type parent = type.getGenericSuperclass();
        if (parent != null && parent != Object.class) {
            budget.charge(1);
            result.add(parent);
        }
        return result;
    }

    /** 当前完整根的所有祖先环境，重复路径须一致。 */
    final class Context {
        private final Map<Class<?>, TypeShape> shapes = new HashMap<>();

        Context(TypeShape root) { visit(root, 1); }

        private void visit(TypeShape shape, int depth) {
            budget.visit(depth);
            Class<?> type = erasure(shape);
            TypeShape existing = shapes.putIfAbsent(type, shape);
            if (existing != null) {
                if (!budget.same(existing, shape)) throw new UnsupportedShape(PlanReason.CONFLICT);
                return;
            }
            var env = bindings(shape);
            for (Type edge : edges(type)) visit(resolve(edge, env, 1), depth + 1);
        }

        Set<Class<?>> classes() { return shapes.keySet(); }

        TypeShape propertyType(Method method) {
            TypeShape context = shapes.get(method.getDeclaringClass());
            if (context == null) throw new PlanFailure(PlanFailure.Reason.INTERNAL, "Missing declaring context");
            Type type = method.getParameterCount() == 0 ? method.getGenericReturnType() : method.getGenericParameterTypes()[0];
            return resolve(type, bindings(context), 1);
        }
    }

    boolean narrower(TypeShape full, TypeShape wide, boolean symbolic) {
        return narrower(full, wide, symbolic, 1);
    }

    private boolean narrower(TypeShape full, TypeShape wide, boolean symbolic, int depth) {
        budget.visit(depth);
        if (budget.same(full, wide)) return true;
        Class<?> a = erasure(full), b = erasure(wide);
        if (a == null || b == null || a.isPrimitive() || b.isPrimitive() || !b.isAssignableFrom(a)) return false;
        if (wide instanceof Named n) {
            // 桥接证明不允许用 raw 泛型祖先冒充真实目标。
            return !symbolic || n.type().getTypeParameters().length == 0;
        }
        if (full instanceof TypeShape.Array f && wide instanceof TypeShape.Array w) {
            return narrower(f.component(), w.component(), symbolic, depth + 1);
        }
        if (!(wide instanceof Parameterized w)) return false;
        TypeShape projected = project(full, b, symbolic);
        if (!(projected instanceof Parameterized p) || !complete(p, symbolic)
                || !budget.same(p.owner(), w.owner())) return false;
        for (int i = 0; i < p.arguments().size(); i++) {
            budget.charge(1);
            TypeShape actual = p.arguments().get(i), expected = w.arguments().get(i);
            if (!symbolic && expected instanceof Wildcard wildcard) {
                for (var upper : wildcard.upperBounds()) {
                    if (!narrower(actual, upper, false, depth + 1)) return false;
                }
                for (var lower : wildcard.lowerBounds()) {
                    if (!complete(lower) || !narrower(lower, actual, false, depth + 1)) return false;
                }
            } else if (!budget.same(actual, expected)) return false;
        }
        return true;
    }

    private TypeShape project(TypeShape source, Class<?> target, boolean symbolic) {
        var pending = new ArrayDeque<TypeShape>();
        var visited = new ShapeTable<Boolean>(budget);
        pending.add(source);
        TypeShape result = null;
        while (!pending.isEmpty()) {
            budget.charge(1);
            TypeShape current = pending.removeFirst();
            if (visited.get(current) != null) continue;
            visited.add(current, true);
            if (!complete(current, symbolic)) return null;
            Class<?> raw = erasure(current);
            if (raw == target) {
                if (result != null && !budget.same(result, current)) return null;
                result = current;
                continue;
            }
            var env = bindings(current);
            for (Type edge : edges(raw)) {
                budget.charge(1);
                Class<?> parent = edge instanceof ParameterizedType p ? (Class<?>) p.getRawType() : (Class<?>) edge;
                if (target.isAssignableFrom(parent)) pending.add(resolve(edge, env, 1));
            }
        }
        return result;
    }
}
