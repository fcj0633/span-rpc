package edu.swu.fcj.spanrpc.codec.json;

import com.fasterxml.jackson.core.*;
import edu.swu.fcj.spanrpc.codec.*;
import java.io.IOException;
import java.util.Map;

import static com.fasterxml.jackson.core.JsonToken.*;
import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;
import static edu.swu.fcj.spanrpc.codec.json.JsonValueCodec.require;

final class JsonScalars {
    private static final Map<Class<?>, Class<?>> BOX = Map.of(
            boolean.class, Boolean.class, byte.class, Byte.class, short.class, Short.class,
            int.class, Integer.class, long.class, Long.class, char.class, Character.class,
            float.class, Float.class, double.class, Double.class);

    private JsonScalars() {}

    static void write(JsonGenerator generator, Class<?> declared, Object value, Operation op) throws IOException {
        Class<?> type = BOX.getOrDefault(declared, declared);
        if (type.isEnum()) {
            require(value instanceof Enum<?> e && e.getDeclaringClass() == type, op, TYPE);
            String name = ((Enum<?>) value).name();
            op.checkTextLength(name.length());
            generator.writeString(name);
            return;
        }
        require(value.getClass() == type, op, TYPE);
        if (value instanceof String text) {
            op.checkTextLength(text.length());
            generator.writeString(text);
        } else if (value instanceof Boolean bool) {
            generator.writeBoolean(bool);
        } else if (value instanceof Character character) {
            String text = Integer.toString(character);
            op.checkNumberLength(text.length());
            generator.writeNumber(text);
        } else if (value instanceof Number number) {
            if (number instanceof Float || number instanceof Double) {
                require(Double.isFinite(number.doubleValue()), op, NUMBER);
            }
            String text = number.toString();
            op.checkNumberLength(text.length());
            generator.writeNumber(text);
        } else throw op.failure(INTERNAL);
    }

    static String text(JsonParser parser, Operation op) throws IOException {
        require(parser.currentToken() == VALUE_STRING, op, SHAPE);
        op.checkTextLength(parser.getTextLength());
        return parser.getText();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static Object read(JsonParser parser, Class<?> declared, Operation op) throws IOException {
        Class<?> type = BOX.getOrDefault(declared, declared);
        if (type == String.class) return text(parser, op);
        if (type.isEnum()) {
            String name = text(parser, op);
            try {
                return Enum.valueOf((Class) type, name);
            } catch (IllegalArgumentException unknown) {
                throw op.failure(TYPE);
            }
        }
        if (type == Boolean.class) {
            require(parser.currentToken() == VALUE_TRUE || parser.currentToken() == VALUE_FALSE, op, SHAPE);
            return parser.currentToken() == VALUE_TRUE;
        }
        boolean floating = type == Float.class || type == Double.class;
        require(parser.currentToken() == (floating ? VALUE_NUMBER_FLOAT : VALUE_NUMBER_INT), op, NUMBER);
        int length = parser.getTextLength();
        op.checkNumberLength(length);
        // Java 21 的有限浮点规范文本、整数和 char 均在32字符内。
        // 即使未来本地词法限额扩大，也不让更长的非法数字进入目标数值解析。
        require(length <= 32, op, NUMBER);
        String number = parser.getText();
        try {
            if (type == Float.class) {
                Float result = Float.valueOf(number);
                require(Float.isFinite(result) && result.toString().equals(number), op, NUMBER);
                return result;
            }
            if (type == Double.class) {
                Double result = Double.valueOf(number);
                require(Double.isFinite(result) && result.toString().equals(number), op, NUMBER);
                return result;
            }
            if (type == Byte.class) return Byte.valueOf(number);
            if (type == Short.class) return Short.valueOf(number);
            if (type == Integer.class) return Integer.valueOf(number);
            if (type == Long.class) return Long.valueOf(number);
            if (type == Character.class) {
                int code = Integer.parseInt(number);
                require(code >= 0 && code <= 65535, op, NUMBER);
                return (char) code;
            }
        } catch (NumberFormatException failure) {
            throw op.failure(NUMBER);
        }
        throw op.failure(INTERNAL);
    }
}
