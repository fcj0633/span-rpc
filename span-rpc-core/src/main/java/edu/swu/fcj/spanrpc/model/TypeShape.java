package edu.swu.fcj.spanrpc.model;

import java.lang.reflect.TypeVariable;
import java.util.List;
import java.util.Objects;

/** 本地声明的结构化类型。保留未绑定变量与通配符，不授予任何编解码能力。 */
public sealed interface TypeShape {
    record Named(Class<?> type) implements TypeShape {
        public Named {
            if (type == null || type.isArray()) {
                throw new IllegalArgumentException("Named requires a non-array class");
            }
        }
    }

    record Parameterized(Class<?> rawClass, TypeShape owner, List<TypeShape> arguments) implements TypeShape {
        public Parameterized {
            if (rawClass == null || rawClass.isArray() || rawClass.isPrimitive()) {
                throw new IllegalArgumentException("Invalid parameterized raw class");
            }
            arguments = copyShapes(arguments);
            if (arguments.size() != rawClass.getTypeParameters().length) {
                throw new IllegalArgumentException("Wrong type argument count for " + rawClass.getName());
            }
        }
    }

    record Array(TypeShape component) implements TypeShape {
        public Array {
            if (component == null) {
                throw new IllegalArgumentException("Array component is required");
            }
        }
    }

    record Variable(TypeVariable<?> declaration) implements TypeShape {
        public Variable {
            if (declaration == null) {
                throw new IllegalArgumentException("Type variable declaration is required");
            }
        }
    }

    record Wildcard(List<TypeShape> upperBounds, List<TypeShape> lowerBounds) implements TypeShape {
        public Wildcard {
            upperBounds = copyShapes(upperBounds);
            lowerBounds = copyShapes(lowerBounds);
        }
    }

    private static List<TypeShape> copyShapes(List<TypeShape> shapes) {
        if (shapes == null || shapes.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("Type list and elements must not be null");
        }
        return List.copyOf(shapes);
    }
}
