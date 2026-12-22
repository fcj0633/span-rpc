package edu.swu.fcj.spanrpc.codec.json;

import com.fasterxml.jackson.core.JsonGenerator;
import edu.swu.fcj.spanrpc.codec.*;
import edu.swu.fcj.spanrpc.model.TypeShape;

import java.io.IOException;
import java.lang.invoke.WrongMethodTypeException;
import java.lang.reflect.Array;
import java.util.*;

import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;
import static edu.swu.fcj.spanrpc.codec.Operation.PathKind.*;
import static edu.swu.fcj.spanrpc.codec.json.JsonValueCodec.*;

final class JsonValueWriter {
    private static final TypeShape STRING = new TypeShape.Named(String.class);
    private final JsonGenerator generator;
    private final BeanIndex beans;
    private final Operation op;

    JsonValueWriter(JsonGenerator generator, BeanIndex beans, Operation op) {
        this.generator = generator;
        this.beans = beans;
        this.op = op;
    }

    void arguments(List<TypeShape> shapes, Object[] values) throws IOException {
        require(values != null && shapes.size() == values.length, op, SHAPE);
        op.chargeValues(1);
        op.enterContainer();
        try {
            checkCount(values.length, op);
            op.enterIdentity(values);
            try {
                generator.writeStartArray();
                for (int i = 0; i < values.length; i++) {
                    child(ARGUMENT, i, shapes.get(i), values[i]);
                }
                generator.writeEndArray();
            } finally {
                op.leaveIdentity(values);
            }
        } finally {
            op.leaveContainer();
        }
    }

    void value(TypeShape shape, Object value) throws IOException {
        op.chargeValues(1);
        Class<?> raw = raw(shape, op);
        var kind = ValueTypes.preparedKind(shape, raw);
        BeanAccess access = kind == ValueTypes.Kind.BEAN ? bean(beans, shape, raw, op) : null;
        try {
            if (value == null) {
                require(!raw.isPrimitive(), op, TYPE);
                generator.writeNull();
            } else if (kind == ValueTypes.Kind.SCALAR) {
                JsonScalars.write(generator, raw, value, op);
            } else {
                require(raw.isInstance(value), op, TYPE);
                if (access != null) require(value.getClass() == raw, op, TYPE);
                composite(shape, raw, kind, value, access);
            }
            op.checkpoint();
        } catch (IOException failure) {
            throw mapped(op, failure);
        }
    }

    private void composite(TypeShape shape, Class<?> raw, ValueTypes.Kind kind, Object value,
                           BeanAccess access) throws IOException {
        op.enterContainer();
        try {
            op.enterIdentity(value);
            try {
                switch (kind) {
                    case ARRAY -> {
                        if (raw == byte[].class) JsonBinary.write(generator, (byte[]) value, op);
                        else array(((TypeShape.Array) shape).component(), value);
                    }
                    case LIST, SET -> sequence(((TypeShape.Parameterized) shape).arguments().getFirst(),
                            (Iterable<?>) value, kind == ValueTypes.Kind.SET);
                    case MAP -> map(((TypeShape.Parameterized) shape).arguments().get(1), (Map<?, ?>) value);
                    case BEAN -> beanValue(access, value);
                    default -> throw op.failure(INTERNAL);
                }
            } finally {
                op.leaveIdentity(value);
            }
        } finally {
            op.leaveContainer();
        }
    }

    private void child(Operation.PathKind path, int index, TypeShape shape, Object value) throws IOException {
        op.pushPath(path, index);
        try {
            value(shape, value);
        } finally {
            op.popPath();
        }
    }

    private void array(TypeShape component, Object array) throws IOException {
        int length = Array.getLength(array);
        checkCount(length, op);
        generator.writeStartArray();
        for (int i = 0; i < length; i++) {
            op.checkChildren(1);
            child(ELEMENT, i, component, Array.get(array, i));
        }
        generator.writeEndArray();
    }

    private void sequence(TypeShape element, Iterable<?> source, boolean unique) throws IOException {
        var seen = unique ? new HashSet<Object>() : null;
        generator.writeStartArray();
        try {
            op.checkpoint();
            Iterator<?> iterator = source.iterator();
            int index = 0;
            while (hasNext(iterator)) {
                op.checkItem(index);
                op.checkChildren(1);
                Object item = iterator.next();
                op.checkpoint();
                op.pushPath(ELEMENT, index);
                try {
                    value(element, item);
                    if (seen != null) {
                        op.checkpoint();
                        require(seen.add(item), op, SHAPE);
                        op.checkpoint();
                    }
                } finally {
                    op.popPath();
                }
                index++;
            }
        } catch (RuntimeException userFailure) {
            throw op.failure(ACCESS);
        }
        generator.writeEndArray();
    }

    private boolean hasNext(Iterator<?> iterator) throws CodecFailure {
        op.checkpoint();
        boolean hasNext = iterator.hasNext();
        op.checkpoint();
        return hasNext;
    }

    private void map(TypeShape valueType, Map<?, ?> map) throws IOException {
        var seen = new HashSet<String>();
        generator.writeStartArray();
        try {
            op.checkpoint();
            var iterator = map.entrySet().iterator();
            int index = 0;
            while (hasNext(iterator)) {
                op.checkItem(index);
                op.checkChildren(2);
                var entry = iterator.next();
                op.checkpoint();
                op.pushPath(MAP_KEY, index);
                try {
                    Object key = entry.getKey();
                    op.checkpoint();
                    require(key instanceof String, op, TYPE);
                    // 键先经文本保护及精确查重，重复键时不读取对应值。
                    op.checkTextLength(((String) key).length());
                    require(seen.add((String) key), op, SHAPE);
                    op.checkpoint();
                    value(STRING, key);
                } finally {
                    op.popPath();
                }
                op.pushPath(MAP_VALUE, index);
                try {
                    op.checkpoint();
                    Object item = entry.getValue();
                    op.checkpoint();
                    value(valueType, item);
                } finally {
                    op.popPath();
                }
                index++;
            }
        } catch (RuntimeException userFailure) {
            throw op.failure(ACCESS);
        }
        generator.writeEndArray();
    }

    private void beanValue(BeanAccess access, Object bean) throws IOException {
        var properties = access.properties();
        checkCount(properties.size(), op);
        generator.writeStartObject();
        for (int i = 0; i < properties.size(); i++) {
            PropertySlot slot = properties.get(i);
            op.pushPath(PROPERTY, i);
            try {
                op.checkChildren(1);
                op.checkTextLength(slot.name().length());
                generator.writeFieldName(slot.name());
                op.checkpoint();
                Object item;
                try {
                    item = slot.get(bean);
                } catch (WrongMethodTypeException mismatch) {
                    throw op.failure(INTERNAL);
                } catch (Throwable userFailure) {
                    if (userFailure instanceof Error error) throw error;
                    throw op.failure(ACCESS);
                }
                op.checkpoint();
                value(slot.type(), item);
            } finally {
                op.popPath();
            }
        }
        generator.writeEndObject();
    }
}
