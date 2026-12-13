package edu.swu.fcj.spanrpc.model;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Objects;

/** 一个真实擦除键对应的全部有效声明及其确定的本地代表。 */
public final class ServiceMethod {
    public record DeclarationView(MethodDescriptor descriptor, List<TypeShape> parameterTypes, TypeShape returnType) {
        public DeclarationView {
            if (descriptor == null || returnType == null || parameterTypes == null
                    || parameterTypes.size() != descriptor.parameterTypes().size()
                    || parameterTypes.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("Invalid declaration view");
            }
            parameterTypes = List.copyOf(parameterTypes);
        }
    }

    private final DeclarationView canonicalView;
    private final List<DeclarationView> views;

    // 目录已按声明接口名、原返回类型名和泛型声明排序，平局时保留这个次序。
    ServiceMethod(List<DeclarationView> orderedViews) {
        views = List.copyOf(orderedViews);
        canonicalView = chooseRepresentative(views);
    }

    public MethodSignature signature() {
        return canonicalView.descriptor().signature();
    }

    public DeclarationView canonicalView() {
        return canonicalView;
    }

    public List<DeclarationView> views() {
        return views;
    }

    private static DeclarationView chooseRepresentative(List<DeclarationView> views) {
        List<DeclarationView> compatible = views.stream()
                .filter(candidate -> views.stream().allMatch(other ->
                        contextReturn(other).isAssignableFrom(contextReturn(candidate))))
                .toList();
        if (compatible.isEmpty()) {
            throw new IllegalArgumentException("Conflicting return types for " + views.getFirst().descriptor().signature());
        }
        int best = compatible.stream().mapToInt(ServiceMethod::completeness).max().orElseThrow();
        List<DeclarationView> finalists = compatible.stream().filter(view -> completeness(view) == best).toList();
        return finalists.stream()
                .filter(candidate -> finalists.stream().allMatch(other ->
                        other.descriptor().returnType().isAssignableFrom(candidate.descriptor().returnType())))
                .findFirst()
                .orElse(finalists.getFirst());
    }

    private static Class<?> contextReturn(DeclarationView view) {
        Class<?> resolved = concreteErasure(view.returnType());
        return resolved != null ? resolved : view.descriptor().returnType();
    }

    private static Class<?> concreteErasure(TypeShape type) {
        return switch (type) {
            case TypeShape.Named named -> named.type();
            case TypeShape.Parameterized parameterized -> parameterized.rawClass();
            case TypeShape.Array array -> {
                Class<?> component = concreteErasure(array.component());
                yield component == null ? null : component.arrayType();
            }
            case TypeShape.Variable ignored -> null;
            case TypeShape.Wildcard ignored -> null;
        };
    }

    private static int completeness(DeclarationView view) {
        int count = complete(view.returnType()) ? 1 : 0;
        for (TypeShape parameter : view.parameterTypes()) {
            if (complete(parameter)) {
                count++;
            }
        }
        return count;
    }

    private static boolean complete(TypeShape type) {
        return switch (type) {
            case TypeShape.Named named -> named.type().getTypeParameters().length == 0;
            case TypeShape.Parameterized p -> (p.owner() == null || Modifier.isStatic(p.rawClass().getModifiers())
                    || complete(p.owner())) && p.arguments().stream().allMatch(ServiceMethod::complete);
            case TypeShape.Array array -> complete(array.component());
            case TypeShape.Variable ignored -> false;
            case TypeShape.Wildcard ignored -> false;
        };
    }

    /** 供提供者准备访问权限。重新取得独立 Method，避免改变目录键的访问状态。 */
    public Method newInvocationMethod() {
        MethodDescriptor descriptor = canonicalView.descriptor();
        Method result = null;
        for (Method method : descriptor.declaringInterface().getDeclaredMethods()) {
            int modifiers = method.getModifiers();
            if (Modifier.isPublic(modifiers) && Modifier.isAbstract(modifiers) && !Modifier.isStatic(modifiers)
                    && !method.isBridge() && !method.isSynthetic() && method.getName().equals(signature().methodName())
                    && method.getReturnType() == descriptor.returnType()
                    && List.of(method.getParameterTypes()).equals(descriptor.parameterTypes())) {
                if (result != null) {
                    throw new IllegalArgumentException("Ambiguous interface declaration for " + signature());
                }
                result = method;
            }
        }
        if (result == null) {
            throw new IllegalArgumentException("Missing interface declaration for " + signature());
        }
        return result;
    }
}
