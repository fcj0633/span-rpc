package edu.swu.fcj.spanrpc.model;

import java.lang.reflect.GenericArrayType;
import java.lang.reflect.MalformedParameterizedTypeException;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 一个服务接口继承图中的类型绑定。每条边的实参先在子接口环境中解析。 */
final class InterfaceTypeResolver {
    private final Map<Class<?>, Map<TypeVariable<?>, TypeShape>> contexts;

    private InterfaceTypeResolver(Map<Class<?>, Map<TypeVariable<?>, TypeShape>> contexts) {
        this.contexts = Map.copyOf(contexts);
    }

    static InterfaceTypeResolver inspect(Class<?> root) {
        if (root == null || !root.isInterface()) {
            throw new IllegalArgumentException("Expected a service interface");
        }
        try {
            Map<Class<?>, Map<TypeVariable<?>, TypeShape>> contexts = new HashMap<>();
            visit(root, Map.of(), contexts);
            return new InterfaceTypeResolver(contexts);
        } catch (TypeNotPresentException | MalformedParameterizedTypeException | LinkageError | SecurityException e) {
            throw new IllegalArgumentException("Cannot resolve interface hierarchy of " + root.getName(), e);
        }
    }

    private static void visit(Class<?> current, Map<TypeVariable<?>, TypeShape> context,
                              Map<Class<?>, Map<TypeVariable<?>, TypeShape>> contexts) {
        Map<TypeVariable<?>, TypeShape> existing = contexts.putIfAbsent(current, context);
        if (existing != null) {
            if (!existing.equals(context)) {
                throw new IllegalArgumentException("Conflicting type bindings for " + current.getName());
            }
            return;
        }
        for (Type edge : current.getGenericInterfaces()) {
            if (edge instanceof Class<?> parent && parent.isInterface()) {
                visit(parent, Map.of(), contexts);
            } else if (edge instanceof ParameterizedType typed
                    && typed.getRawType() instanceof Class<?> parent && parent.isInterface()) {
                TypeVariable<?>[] variables = parent.getTypeParameters();
                Type[] arguments = typed.getActualTypeArguments();
                if (variables.length != arguments.length) {
                    throw new IllegalArgumentException("Invalid type arguments for " + parent.getName());
                }
                Map<TypeVariable<?>, TypeShape> bindings = new HashMap<>();
                for (int i = 0; i < variables.length; i++) {
                    bindings.put(variables[i], resolveType(arguments[i], context));
                }
                visit(parent, Map.copyOf(bindings), contexts);
            } else {
                throw new IllegalArgumentException("Invalid parent interface of " + current.getName());
            }
        }
    }

    Set<Class<?>> interfaces() {
        return contexts.keySet();
    }

    private Map<TypeVariable<?>, TypeShape> context(Method method) {
        if (method == null || !contexts.containsKey(method.getDeclaringClass())) {
            throw new IllegalArgumentException("Method outside the service interface hierarchy");
        }
        return contexts.get(method.getDeclaringClass());
    }

    ServiceMethod.DeclarationView resolve(Method method) {
        var bindings = context(method);
        MethodDescriptor descriptor = MethodDescriptor.from(method);
        return new ServiceMethod.DeclarationView(descriptor,
                resolveTypes(descriptor.genericParameterTypes(), bindings),
                resolveType(descriptor.genericReturnType(), bindings));
    }

    List<TypeShape> resolveParameters(Method method) {
        var bindings = context(method);
        return resolveTypes(List.of(method.getGenericParameterTypes()), bindings);
    }

    private static List<TypeShape> resolveTypes(List<Type> types, Map<TypeVariable<?>, TypeShape> bindings) {
        return types.stream().map(type -> resolveType(type, bindings)).toList();
    }

    private static TypeShape resolveType(Type type, Map<TypeVariable<?>, TypeShape> bindings) {
        return switch (type) {
            case Class<?> c -> c.isArray()
                    ? new TypeShape.Array(resolveType(c.componentType(), bindings)) : new TypeShape.Named(c);
            case GenericArrayType array -> new TypeShape.Array(resolveType(array.getGenericComponentType(), bindings));
            case ParameterizedType parameterized -> {
                if (!(parameterized.getRawType() instanceof Class<?> raw)) {
                    throw new IllegalArgumentException("Expected a local class for parameterized type");
                }
                Type owner = parameterized.getOwnerType();
                yield new TypeShape.Parameterized(raw, owner == null ? null : resolveType(owner, bindings),
                        resolveTypes(List.of(parameterized.getActualTypeArguments()), bindings));
            }
            case TypeVariable<?> variable -> bindings.getOrDefault(variable, new TypeShape.Variable(variable));
            case WildcardType wildcard -> new TypeShape.Wildcard(
                    resolveTypes(List.of(wildcard.getUpperBounds()), bindings),
                    resolveTypes(List.of(wildcard.getLowerBounds()), bindings));
            default -> throw new IllegalArgumentException("Unsupported reflection type " + type.getClass());
        };
    }

    /** 判断 candidate 能否覆盖 origin 的签名。继承关系和返回类型由目录单独检查。 */
    boolean isSubsignature(Method candidate, Method origin) {
        var candidateContext = context(candidate);
        var originContext = context(origin);
        if (!candidate.getName().equals(origin.getName()) || candidate.getParameterCount() != origin.getParameterCount()) {
            return false;
        }
        TypeVariable<Method>[] left = candidate.getTypeParameters();
        TypeVariable<Method>[] right = origin.getTypeParameters();
        List<TypeShape> parameters = resolveParameters(candidate);
        if (left.length == 0) {
            List<TypeShape> inherited = resolveParameters(origin);
            if (right.length == 0 && parameters.equals(inherited)) {
                return true;
            }
            // 只有非泛型候选可以按原声明在当前接口下的擦除签名覆盖，方向不能颠倒。
            for (int i = 0; i < parameters.size(); i++) {
                if (!parameters.get(i).equals(erase(inherited.get(i), new HashSet<>()))) {
                    return false;
                }
            }
            return true;
        }
        if (left.length != right.length) {
            return false;
        }

        // 用候选方法的第 i 个变量作为双方的临时比较槽位。先映射全部变量，再比较相互引用的界。
        Map<TypeVariable<?>, TypeShape> adapted = new HashMap<>(originContext);
        for (int i = 0; i < left.length; i++) {
            adapted.put(right[i], new TypeShape.Variable(left[i]));
        }
        for (int i = 0; i < left.length; i++) {
            if (!resolveTypes(List.of(left[i].getBounds()), candidateContext)
                    .equals(resolveTypes(List.of(right[i].getBounds()), adapted))) {
                return false;
            }
        }
        return parameters.equals(resolveTypes(List.of(origin.getGenericParameterTypes()), adapted));
    }

    private TypeShape erase(TypeShape shape, Set<TypeVariable<?>> visiting) {
        return switch (shape) {
            case TypeShape.Named named -> named;
            case TypeShape.Parameterized parameterized -> new TypeShape.Named(parameterized.rawClass());
            case TypeShape.Array array -> new TypeShape.Array(erase(array.component(), visiting));
            case TypeShape.Wildcard ignored -> throw new IllegalArgumentException("Unexpected top-level wildcard");
            case TypeShape.Variable variable -> {
                TypeVariable<?> declaration = variable.declaration();
                if (!visiting.add(declaration)) {
                    throw new IllegalArgumentException("Recursive erasure bound for " + declaration);
                }
                Class<?> owner = switch (declaration.getGenericDeclaration()) {
                    case Class<?> type -> type;
                    case Method method -> method.getDeclaringClass();
                    default -> throw new IllegalArgumentException("Unknown type variable owner");
                };
                Type[] bounds = declaration.getBounds();
                Type bound = bounds.length == 0 ? Object.class : bounds[0];
                yield erase(resolveType(bound, contexts.get(owner)), visiting);
            }
        };
    }
}
