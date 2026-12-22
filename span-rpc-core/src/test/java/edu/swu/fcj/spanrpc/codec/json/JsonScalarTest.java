package edu.swu.fcj.spanrpc.codec.json;

import edu.swu.fcj.spanrpc.codec.*;
import edu.swu.fcj.spanrpc.model.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.nio.charset.StandardCharsets;

import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;
import static edu.swu.fcj.spanrpc.codec.json.JsonTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

public class JsonScalarTest {
    public enum Flag {
        FIRST { @Override public String toString() { return "not name"; } }, SECOND
    }

    public interface Api {
        boolean bool(boolean x);
        Boolean boxedBool(Boolean x);
        byte b(byte x);
        Byte boxedB(Byte x);
        short s(short x);
        Short boxedS(Short x);
        int i(int x);
        Integer boxedI(Integer x);
        long l(long x);
        Long boxedL(Long x);
        char c(char x);
        Character boxedC(Character x);
        float f(float x);
        Float boxedF(Float x);
        double d(double x);
        Double boxedD(Double x);
        String text(String x);
        Flag flag(Flag x);
        void done();
        String zero();
        String[] spread(String... items);
        long multi(int x, String s);
        Object unsupported();
    }

    private final MethodCatalog catalog = MethodCatalog.inspect(Api.class);
    private final Map<ServiceMethod, PlanEntry> entries = prepare(catalog);
    private MethodPlan plan(String name) { return JsonTestSupport.plan(catalog, entries, name); }

    private void exact(Object expected, Object actual) {
        if (expected instanceof Float f) {
            assertInstanceOf(Float.class, actual);
            assertEquals(Float.floatToRawIntBits(f), Float.floatToRawIntBits((Float) actual));
        } else if (expected instanceof Double d) {
            assertInstanceOf(Double.class, actual);
            assertEquals(Double.doubleToRawLongBits(d), Double.doubleToRawLongBits((Double) actual));
        } else {
            assertEquals(expected, actual);
            if (expected != null) assertEquals(expected.getClass(), actual.getClass());
        }
    }

    @Test
    void allEightPrimitivesAndWrappersRoundTripBothArgumentsAndReturns() throws Exception {
        var cases = Map.<String, List<?>>of(
                "bool", List.of(true, false),
                "b", List.of(Byte.MIN_VALUE, (byte) 0, Byte.MAX_VALUE),
                "s", List.of(Short.MIN_VALUE, (short) 0, Short.MAX_VALUE),
                "i", List.of(Integer.MIN_VALUE, 0, Integer.MAX_VALUE),
                "l", List.of(Long.MIN_VALUE, 0L, 9_007_199_254_740_993L, Long.MAX_VALUE),
                "c", List.of((char) 0, '中', (char) 0xD800, (char) 0xDFFF, (char) 65535),
                "f", List.of(-Float.MAX_VALUE, -Float.MIN_VALUE, -0.0f, 0.0f, Float.MIN_VALUE, Float.MIN_NORMAL, Float.MAX_VALUE),
                "d", List.of(-Double.MAX_VALUE, -Double.MIN_VALUE, -0.0d, 0.0d, Double.MIN_VALUE, Double.MIN_NORMAL, Double.MAX_VALUE));
        for (var entry : cases.entrySet()) {
            String primitive = entry.getKey();
            String boxed = "boxed" + Character.toUpperCase(primitive.charAt(0)) + primitive.substring(1);
            for (String name : List.of(primitive, boxed)) {
                var plan = plan(name);
                for (Object value : entry.getValue()) {
                    exact(value, decode(plan, encode(plan, value)));
                    exact(value, readArguments(CODEC, DEFAULTS, plan,
                            arguments(CODEC, DEFAULTS, plan, new Object[]{value}, MAX_BODY))[0]);
                }
            }
            assertNull(decode(plan(boxed), encode(plan(boxed), null)));
            rejected(TYPE, () -> encode(plan(primitive), null));
            rejected(TYPE, () -> decode(plan(primitive), "null"));
        }
        assertEquals(Long.MIN_VALUE, decode(plan("l"), Long.toString(Long.MIN_VALUE)));
        assertEquals(0, decode(plan("i"), "-0"));
    }

    @Test
    void allCharacterCodeUnitsAndRandomFiniteFloatingBitsSurvive() throws Exception {
        // 下面的 String 覆盖全部65536个 UTF-16 码元，另核对随机有限浮点位模式。
        var random = new Random(20261222);
        for (int i = 0; i < 300; i++) {
            float f = Float.intBitsToFloat(random.nextInt());
            double d = Double.longBitsToDouble(random.nextLong());
            if (Float.isFinite(f)) exact(f, decode(plan("f"), encode(plan("f"), f)));
            if (Double.isFinite(d)) exact(d, decode(plan("d"), encode(plan("d"), d)));
        }
        char[] chars = new char[65536];
        for (int i = 0; i < chars.length; i++) chars[i] = (char) i;
        String all = new String(chars);
        assertEquals(all, decode(plan("text"), encode(plan("text"), all)));
    }

    @Test
    void numericLexicalAndExactTypeContractRejectsCoercionAndNonFiniteValues() {
        for (String json : List.of("1.0", "1e0", "\"1\"", "true", "2147483648", "-2147483649", "+1", "01")) {
            rejected(() -> decode(plan("i"), json));
        }
        for (String json : List.of("1", "1e0", "1.00", "0.00", "-0", "NaN", "Infinity", "1.0E999", "\"1.0\"")) {
            rejected(() -> decode(plan("f"), json));
            rejected(() -> decode(plan("d"), json));
        }
        rejected(NUMBER, () -> decode(plan("b"), "128"));
        rejected(NUMBER, () -> decode(plan("s"), "-32769"));
        rejected(NUMBER, () -> decode(plan("c"), "65536"));
        rejected(NUMBER, () -> decode(plan("c"), "-1"));
        rejected(TYPE, () -> encode(plan("i"), 1L));
        rejected(TYPE, () -> encode(plan("f"), 1.0d));
        for (Float f : List.of(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            rejected(NUMBER, () -> encode(plan("f"), f));
        }
        for (Double d : List.of(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            rejected(NUMBER, () -> encode(plan("d"), d));
        }
        var shortNumber = new StructureLimits(3, 3, 3, 10, 2);
        var codec = new JsonValueCodec(shortNumber);
        rejected(LIMIT, () -> decode(codec, shortNumber, plan("i"), utf8("123"), 10));
        rejected(LIMIT, () -> encode(codec, shortNumber, plan("i"), 123, 10, new Capacity(20)));
    }

    @Test
    void strictUtf8AndSingleLogicalRootPreserveJavaStrings() throws Exception {
        String value = new String(new char[]{0, '中', 0xD800, 'x', 0xDFFF, 0xD83D, 0xDE03, '\n'});
        assertEquals(value, decode(plan("text"), encode(plan("text"), value)));
        assertEquals("\uD800", decode(plan("text"), "\"\\uD800\""));
        assertEquals(" a ", decode(plan("text"), " \r\n\" a \" \t"));
        assertEquals(Flag.FIRST, decode(plan("flag"), encode(plan("flag"), Flag.FIRST)));
        assertEquals("\"FIRST\"", new String(encode(plan("flag"), Flag.FIRST), StandardCharsets.UTF_8));
        rejected(TYPE, () -> decode(plan("flag"), "\"unknown\""));
        rejected(() -> decode(plan("flag"), "0"));

        List<byte[]> malformed = List.of(
                new byte[]{'"', (byte) 0xC0, (byte) 0xAF, '"'},
                new byte[]{'"', (byte) 0xED, (byte) 0xA0, (byte) 0x80, '"'},
                new byte[]{'"', (byte) 0xF4, (byte) 0x90, (byte) 0x80, (byte) 0x80, '"'},
                new byte[]{'"', (byte) 0x80, '"'},
                new byte[]{'"', (byte) 0xE4, (byte) 0xB8},
                new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, '"','a','"'},
                new byte[]{'"', 'a', '"', (byte) 0xFF},
                "\"x\"".getBytes(StandardCharsets.UTF_16),
                "\"x\"".getBytes(StandardCharsets.UTF_16LE),
                "\"x\"".getBytes(java.nio.charset.Charset.forName("UTF-32BE")));
        for (byte[] wire : malformed) rejected(MALFORMED, () -> decode(plan("text"), wire));
        for (String wire : List.of("", " ", "\"a\" \"b\"", "\"a\" []", "null null", "'x'", "/*x*/\"a\"", "\"x\n\"")) {
            rejected(() -> decode(plan("text"), wire));
        }
        assertEquals("safe", decode(plan("text"), "\"safe\""));
    }

    @Test
    void parameterVectorsArityVarargsVoidAndUnsupportedAreDistinct() throws Exception {
        var zero = plan("zero");
        assertArrayEquals(utf8("[]"), arguments(CODEC, DEFAULTS, zero, new Object[0], MAX_BODY));
        assertArrayEquals(new Object[0], readArguments(CODEC, DEFAULTS, zero, utf8("[]")));
        var varargs = plan("spread");
        assertArrayEquals(utf8("[[]]"), arguments(CODEC, DEFAULTS, varargs, new Object[]{new String[0]}, MAX_BODY));
        assertArrayEquals(new String[]{"a", "b"}, (String[]) readArguments(CODEC, DEFAULTS, varargs,
                utf8("[[\"a\",\"b\"]]"))[0]);
        assertArrayEquals(new Object[]{1, null}, readArguments(CODEC, DEFAULTS, plan("multi"), utf8("[1,null]")));
        for (String wire : List.of("[]", "[1]", "[1,null,3]", "null", "[1,null] []")) {
            rejected(() -> readArguments(CODEC, DEFAULTS, plan("multi"), utf8(wire)));
        }
        rejected(SHAPE, () -> arguments(CODEC, DEFAULTS, zero, null, MAX_BODY));
        rejected(SHAPE, () -> encode(plan("done"), null));
        rejected(SHAPE, () -> decode(plan("done"), "null"));
        assertInstanceOf(PlanEntry.Unsupported.class, entries.get(method(catalog, "unsupported")));
    }
}
