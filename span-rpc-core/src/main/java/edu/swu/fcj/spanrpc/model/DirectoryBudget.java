package edu.swu.fcj.spanrpc.model;

import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.util.List;
import java.util.Map;

/** 一次可信目录准备的累计工作及递归深度限制。 */
final class DirectoryBudget {
    private final int maxDepth;
    private long remaining;

    DirectoryBudget() {
        this(64, 65_536);
    }

    DirectoryBudget(int maxDepth, long work) {
        if (maxDepth < 1 || work < 0) {
            throw new IllegalArgumentException("Invalid directory budget");
        }
        this.maxDepth = maxDepth;
        remaining = work;
    }

    long remainingWork() {
        return remaining;
    }

    void charge(long work) {
        if (work < 0 || work > remaining) {
            throw new IllegalArgumentException("Directory work limit exceeded");
        }
        remaining -= work;
    }

    void visit(int depth) {
        if (depth > maxDepth) {
            throw new IllegalArgumentException("Directory depth limit exceeded");
        }
        charge(1);
    }

    // 按逻辑出现位置计量，不因共享对象而跳过子树。
    void inspect(TypeShape shape, int depth) {
        visit(depth);
        switch (shape) {
            case TypeShape.Array array -> inspect(array.component(), depth + 1);
            case TypeShape.Parameterized p -> {
                if (p.owner() != null) {
                    inspect(p.owner(), depth + 1);
                }
                inspectShapes(p.arguments(), depth + 1);
            }
            case TypeShape.Wildcard w -> {
                inspectShapes(w.upperBounds(), depth + 1);
                inspectShapes(w.lowerBounds(), depth + 1);
            }
            case TypeShape.Named ignored -> { }
            case TypeShape.Variable ignored -> { }
        }
    }

    private void inspectShapes(List<TypeShape> shapes, int depth) {
        charge(shapes.size());
        for (TypeShape shape : shapes) {
            inspect(shape, depth);
        }
    }

    void inspectContext(Map<?, TypeShape> context) {
        charge(context.size());
        for (TypeShape shape : context.values()) {
            inspect(shape, 1);
        }
    }

    boolean sameShapes(List<TypeShape> left, List<TypeShape> right) {
        inspectShapes(left, 1);
        inspectShapes(right, 1);
        return left.equals(right);
    }

    String genericString(Method method) {
        inspectTypes(method.getGenericParameterTypes(), 1);
        inspectType(method.getGenericReturnType(), 1);
        var variables = method.getTypeParameters();
        charge(variables.length);
        for (var variable : variables) {
            inspectTypes(variable.getBounds(), 1);
        }
        inspectTypes(method.getGenericExceptionTypes(), 1);
        return method.toGenericString();
    }

    private void inspectTypes(Type[] types, int depth) {
        charge(types.length);
        for (Type type : types) {
            inspectType(type, depth);
        }
    }

    private void inspectType(Type type, int depth) {
        visit(depth);
        switch (type) {
            case Class<?> c -> {
                if (c.isArray()) {
                    inspectType(c.componentType(), depth + 1);
                }
            }
            case GenericArrayType a -> inspectType(a.getGenericComponentType(), depth + 1);
            case ParameterizedType p -> {
                if (p.getOwnerType() != null) {
                    inspectType(p.getOwnerType(), depth + 1);
                }
                inspectTypes(p.getActualTypeArguments(), depth + 1);
            }
            case WildcardType w -> {
                inspectTypes(w.getUpperBounds(), depth + 1);
                inspectTypes(w.getLowerBounds(), depth + 1);
            }
            default -> { } // 类型变量的显式 bounds 在调用处检查。
        }
    }
}
