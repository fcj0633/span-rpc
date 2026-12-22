package edu.swu.fcj.spanrpc.codec;

import edu.swu.fcj.spanrpc.model.TypeShape;
import java.io.File;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Member;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/** 已批准的有限声明分类及固定恢复类。 */
public final class ValueTypes {
    public enum Kind { SCALAR, ARRAY, LIST, SET, MAP, BEAN }

    private static final Set<Class<?>> SCALARS = Set.of(
            boolean.class, Boolean.class, byte.class, Byte.class, short.class, Short.class,
            int.class, Integer.class, long.class, Long.class, char.class, Character.class,
            float.class, Float.class, double.class, Double.class, String.class);
    private static final Set<Class<?>> LISTS = Set.of(List.class, ArrayList.class);
    private static final Set<Class<?>> SETS = Set.of(Set.class, HashSet.class, LinkedHashSet.class);
    private static final Set<Class<?>> MAPS = Set.of(Map.class, HashMap.class, LinkedHashMap.class);
    private static final List<Class<?>> EXCLUDED = List.of(AutoCloseable.class, Thread.class, Runnable.class,
            Callable.class, Executor.class, Future.class, CompletionStage.class, Throwable.class, ClassLoader.class,
            Member.class, Type.class, MethodHandle.class, MethodHandles.Lookup.class, File.class, Path.class,
            Iterable.class, Map.class);

    static Kind kind(TypeShape shape, Class<?> raw, PrepareBudget budget) {
        Kind kind = preparedKind(shape, raw);
        if (kind == Kind.MAP && !budget.same(new TypeShape.Named(String.class),
                ((TypeShape.Parameterized) shape).arguments().getFirst())) {
            throw new UnsupportedShape(PlanReason.TYPE);
        }
        if (kind != Kind.BEAN) return kind;
        String module = raw.getModule().getName();
        if (raw.isPrimitive() || raw.isInterface() || raw.isRecord() || Modifier.isAbstract(raw.getModifiers())
                || raw.isAnonymousClass() || raw.isLocalClass() || raw.isHidden()
                || ShapeResolver.nonStaticMember(raw) || Proxy.isProxyClass(raw)
                || module != null && (module.startsWith("java.") || module.startsWith("jdk."))) {
            throw new UnsupportedShape(PlanReason.TYPE);
        }
        for (Class<?> excluded : EXCLUDED) {
            budget.charge(1);
            if (excluded.isAssignableFrom(raw)) throw new UnsupportedShape(PlanReason.TYPE);
        }
        for (Class<?> owner = raw; owner != null; owner = owner.getDeclaringClass()) {
            budget.charge(1);
            if (!Modifier.isPublic(owner.getModifiers())) throw new UnsupportedShape(PlanReason.ACCESS);
        }
        return Kind.BEAN;
    }

    /** 仅消费已完成可信准备的形状；BEAN 必须在对应 BeanIndex 中存在。 */
    public static Kind preparedKind(TypeShape shape, Class<?> raw) {
        if (shape instanceof TypeShape.Array) return Kind.ARRAY;
        if (SCALARS.contains(raw) || raw.isEnum()) return Kind.SCALAR;
        if (shape instanceof TypeShape.Parameterized) {
            if (LISTS.contains(raw)) return Kind.LIST;
            if (SETS.contains(raw)) return Kind.SET;
            if (MAPS.contains(raw)) return Kind.MAP;
        }
        return Kind.BEAN;
    }

    public static Class<?> erasure(TypeShape shape) {
        return switch (shape) {
            case TypeShape.Named n -> n.type();
            case TypeShape.Parameterized p -> p.rawClass();
            case TypeShape.Array a -> {
                Class<?> component = erasure(a.component());
                yield component == null ? null : component.arrayType();
            }
            default -> null;
        };
    }

    static Class<?> recoveryClass(Class<?> declared) {
        if (LISTS.contains(declared)) return ArrayList.class;
        if (SETS.contains(declared)) return LinkedHashSet.class;
        if (MAPS.contains(declared)) return LinkedHashMap.class;
        return declared;
    }
}
