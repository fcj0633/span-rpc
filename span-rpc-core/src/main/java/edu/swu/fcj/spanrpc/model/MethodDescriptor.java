package edu.swu.fcj.spanrpc.model;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.util.List;
import java.util.Set;

/** 可信本地接口方法的只读声明信息。泛型保留原始声明，不在子接口上下文中解析。 */
public final class MethodDescriptor {
    private static final Set<MethodSignature> OBJECT_SIGNATURES = Set.of(
            new MethodSignature("equals", List.of(Object.class.getName())),
            new MethodSignature("hashCode", List.of()),
            new MethodSignature("toString", List.of()));

    private final MethodSignature signature;
    private final Class<?> declaringInterface;
    private final List<Class<?>> parameterTypes;
    private final Class<?> returnType;
    private final List<Type> genericParameterTypes;
    private final Type genericReturnType;
    private final boolean varArgs;

    private MethodDescriptor(Method method, MethodSignature signature) {
        this.signature = signature;
        declaringInterface = method.getDeclaringClass();
        parameterTypes = List.of(method.getParameterTypes());
        returnType = method.getReturnType();
        genericParameterTypes = List.of(method.getGenericParameterTypes());
        genericReturnType = method.getGenericReturnType();
        varArgs = method.isVarArgs();
    }

    /**
     * 仅校验单个方法。继承、覆盖等因素决定的有效服务方法集合由后续目录校验。
     *
     * @throws IllegalArgumentException 方法为空或不符合接口业务方法的局部条件
     */
    public static MethodDescriptor from(Method method) {
        if (method == null) {
            throw new IllegalArgumentException("method must not be null");
        }
        if (method.isBridge() || method.isSynthetic()) {
            throw new IllegalArgumentException("Bridge and synthetic methods cannot be business methods");
        }
        int modifiers = method.getModifiers();
        if (!method.getDeclaringClass().isInterface()
                || !Modifier.isPublic(modifiers) || !Modifier.isAbstract(modifiers)
                || Modifier.isStatic(modifiers) || method.isDefault()) {
            throw new IllegalArgumentException("Expected a public abstract interface instance method");
        }
        MethodSignature signature = MethodSignature.from(method);
        if (OBJECT_SIGNATURES.contains(signature)) {
            throw new IllegalArgumentException("Object method signatures are reserved");
        }
        return new MethodDescriptor(method, signature);
    }

    public MethodSignature signature() {
        return signature;
    }

    public Class<?> declaringInterface() {
        return declaringInterface;
    }

    public List<Class<?>> parameterTypes() {
        return parameterTypes;
    }

    public Class<?> returnType() {
        return returnType;
    }

    public List<Type> genericParameterTypes() {
        return genericParameterTypes;
    }

    public Type genericReturnType() {
        return genericReturnType;
    }

    public boolean varArgs() {
        return varArgs;
    }
}
