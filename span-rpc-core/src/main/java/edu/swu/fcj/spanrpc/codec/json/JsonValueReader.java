package edu.swu.fcj.spanrpc.codec.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import edu.swu.fcj.spanrpc.codec.*;
import edu.swu.fcj.spanrpc.model.TypeShape;

import java.io.IOException;
import java.lang.invoke.WrongMethodTypeException;
import java.lang.reflect.Array;
import java.util.*;

import static com.fasterxml.jackson.core.JsonToken.*;
import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;
import static edu.swu.fcj.spanrpc.codec.Operation.PathKind.*;
import static edu.swu.fcj.spanrpc.codec.json.JsonValueCodec.*;

final class JsonValueReader {
    private static final TypeShape STRING = new TypeShape.Named(String.class);
    private final JsonParser parser;
    private final BeanIndex beans;
    private final Operation op;

    JsonValueReader(JsonParser parser, BeanIndex beans, Operation op) {
        this.parser = parser;
        this.beans = beans;
        this.op = op;
    }

    Object[] arguments(List<TypeShape> shapes) throws IOException {
        op.chargeValues(1);
        require(parser.currentToken() == START_ARRAY, op, SHAPE);
        op.enterContainer();
        try {
            checkCount(shapes.size(), op);
            Object[] result = new Object[shapes.size()];
            for (int i = 0; i < result.length; i++) {
                next(parser, op);
                require(parser.currentToken() != END_ARRAY && parser.currentToken() != null, op, SHAPE);
                result[i] = child(ARGUMENT, i, shapes.get(i));
            }
            require(next(parser, op) == END_ARRAY, op, SHAPE);
            return result;
        } finally {
            op.leaveContainer();
        }
    }

    Object value(TypeShape shape) throws IOException {
        op.chargeValues(1);
        Class<?> raw = raw(shape, op);
        var kind = ValueTypes.preparedKind(shape, raw);
        BeanAccess access = kind == ValueTypes.Kind.BEAN ? bean(beans, shape, raw, op) : null;
        try {
            Object value;
            if (parser.currentToken() == VALUE_NULL) {
                require(!raw.isPrimitive(), op, TYPE);
                value = null;
            } else if (kind == ValueTypes.Kind.SCALAR) {
                value = JsonScalars.read(parser, raw, op);
            } else {
                op.enterContainer();
                try {
                    value = switch (kind) {
                        case ARRAY -> raw == byte[].class ? JsonBinary.read(parser, op)
                                : array(((TypeShape.Array) shape).component(), raw.componentType());
                        case LIST -> sequence(((TypeShape.Parameterized) shape).arguments().getFirst(), false);
                        case SET -> sequence(((TypeShape.Parameterized) shape).arguments().getFirst(), true);
                        case MAP -> map(((TypeShape.Parameterized) shape).arguments().get(1));
                        case BEAN -> beanValue(access);
                        default -> throw op.failure(INTERNAL);
                    };
                } finally {
                    op.leaveContainer();
                }
            }
            op.checkpoint();
            return value;
        } catch (IOException failure) {
            throw mapped(op, failure);
        }
    }

    private Object child(Operation.PathKind path, int index, TypeShape shape) throws IOException {
        op.pushPath(path, index);
        try {
            return value(shape);
        } finally {
            op.popPath();
        }
    }

    private boolean nextItem(int index) throws IOException {
        JsonToken token = next(parser, op);
        if (token == END_ARRAY) return false;
        require(token != null, op, MALFORMED);
        op.checkItem(index);
        op.checkChildren(1);
        return true;
    }

    private Object array(TypeShape component, Class<?> componentClass) throws IOException {
        require(parser.currentToken() == START_ARRAY, op, SHAPE);
        var slots = new ArrayList<Object[]>();
        int count = 0;
        while (nextItem(count)) {
            Object item = child(ELEMENT, count, component);
            // 只在合法子项完成后分配至多128个引用的暂存段。
            if (count % 128 == 0) slots.add(new Object[Math.min(128, op.limits().maxItems() - count)]);
            slots.getLast()[count % 128] = item;
            count++;
        }
        op.checkpoint();
        Object array = Array.newInstance(componentClass, count);
        int index = 0;
        for (Object[] segment : slots) {
            int length = Math.min(segment.length, count - index);
            for (int i = 0; i < length; i++) {
                op.checkpoint();
                Array.set(array, index++, segment[i]);
                segment[i] = null;
            }
        }
        return array;
    }

    private Object sequence(TypeShape element, boolean unique) throws IOException {
        require(parser.currentToken() == START_ARRAY, op, SHAPE);
        Collection<Object> result = unique ? new LinkedHashSet<>() : new ArrayList<>();
        int index = 0;
        while (nextItem(index)) {
            op.pushPath(ELEMENT, index);
            try {
                Object item = value(element);
                op.checkpoint();
                try {
                    require(result.add(item), op, SHAPE);
                } catch (RuntimeException userFailure) {
                    throw op.failure(ACCESS);
                }
                op.checkpoint();
            } finally {
                op.popPath();
            }
            index++;
        }
        return result;
    }

    private Object map(TypeShape valueType) throws IOException {
        require(parser.currentToken() == START_ARRAY, op, SHAPE);
        var result = new LinkedHashMap<String, Object>();
        int index = 0;
        while (nextItem(index)) {
            op.checkChildren(2);
            String key;
            op.pushPath(MAP_KEY, index);
            try {
                Object item = value(STRING);
                require(item instanceof String, op, TYPE);
                key = (String) item;
                op.checkpoint();
                require(!result.containsKey(key), op, SHAPE);
            } finally {
                op.popPath();
            }
            JsonToken token = next(parser, op);
            require(token != END_ARRAY && token != null, op, SHAPE);
            Object item = child(MAP_VALUE, index, valueType);
            op.checkpoint();
            result.put(key, item);
            op.checkpoint();
            index++;
        }
        return result;
    }

    private Object beanValue(BeanAccess access) throws IOException {
        require(parser.currentToken() == START_OBJECT, op, SHAPE);
        var properties = access.properties();
        checkCount(properties.size(), op);
        Object[] values = new Object[properties.size()];
        boolean[] seen = new boolean[properties.size()];
        int count = 0;
        for (JsonToken token = next(parser, op); token != END_OBJECT; token = next(parser, op)) {
            require(token == FIELD_NAME, op, SHAPE);
            String name = parser.currentName();
            op.checkTextLength(name.length());
            int index = access.slotOf(name);
            require(index >= 0 && !seen[index], op, SHAPE);
            require(next(parser, op) != null, op, MALFORMED);
            values[index] = child(PROPERTY, index, properties.get(index).type());
            seen[index] = true;
            count++;
        }
        require(count == properties.size(), op, SHAPE);
        op.checkpoint();
        Object bean;
        try {
            bean = access.create();
        } catch (WrongMethodTypeException mismatch) {
            throw op.failure(INTERNAL);
        } catch (Throwable userFailure) {
            if (userFailure instanceof Error error) throw error;
            throw op.failure(ACCESS);
        }
        require(bean != null && bean.getClass() == access.beanClass(), op, INTERNAL);
        op.checkpoint();
        for (int i = 0; i < properties.size(); i++) {
            op.pushPath(PROPERTY, i);
            try {
                op.checkpoint();
                try {
                    properties.get(i).set(bean, values[i]);
                } catch (WrongMethodTypeException mismatch) {
                    throw op.failure(INTERNAL);
                } catch (Throwable userFailure) {
                    if (userFailure instanceof Error error) throw error;
                    throw op.failure(ACCESS);
                }
                values[i] = null;
                op.checkpoint();
            } finally {
                op.popPath();
            }
        }
        return bean;
    }
}
