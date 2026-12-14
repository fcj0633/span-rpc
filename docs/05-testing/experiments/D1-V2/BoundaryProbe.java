package edu.swu.fcj.spanrpc.experiment;

import com.fasterxml.jackson.core.JsonParser;
import edu.swu.fcj.spanrpc.model.*;

import java.io.IOException;
import java.lang.reflect.ParameterizedType;
import java.util.*;

import static com.fasterxml.jackson.core.JsonToken.*;
import static edu.swu.fcj.spanrpc.experiment.Probe.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Fixed counterexamples and limits only. Uses the real catalog, no business invocation. */
public final class BoundaryProbe {
    public static class Parent<T> {
        private T value;
        public void setValue(T value) { this.value = value; }
        public T getValue() { return value; }
    }
    public static final class Child extends Parent<List<Bean>> {}
    public interface Reverse extends Narrow, Wide, Typed, Raw {}
    public interface ReadRaw { List read(); }
    public interface ReadTyped { List<Bean> read(); }
    public interface Both extends ReadRaw, ReadTyped {}

    static void declarations() throws Exception {
        var get = Child.class.getMethod("getValue");
        var set = Child.class.getMethod("setValue", Object.class);
        var variable = Parent.class.getTypeParameters()[0];
        check(get.getGenericReturnType().equals(variable));
        check(set.getGenericParameterTypes()[0].equals(variable));
        var edge = (ParameterizedType) Child.class.getGenericSuperclass();
        var bound = (ParameterizedType) edge.getActualTypeArguments()[0];
        check(bound.getRawType() == List.class && bound.getActualTypeArguments()[0] == Bean.class);
        var child = Child.class.getConstructor().newInstance();
        set.invoke(child, beans("[{\"id\":42}]", 1, new Counts()));
        check(((List<?>) get.invoke(child)).getFirst() instanceof Bean b && b.getId() == 42);
        var typed = new TypeShape.Parameterized(List.class, null, List.of(new TypeShape.Named(Bean.class)));
        for (var api : List.of(Mixed.class, Reverse.class)) {
            var catalog = MethodCatalog.inspect(api);
            var put = catalog.resolveLocal(Raw.class.getMethod("put", List.class)).orElseThrow();
            check(put == catalog.resolveLocal(Typed.class.getMethod("put", List.class)).orElseThrow());
            check(put.views().stream().filter(v -> v.parameterTypes().equals(List.of(typed))).count() == 1);
            var read = catalog.resolveLocal(Wide.class.getMethod("get")).orElseThrow();
            check(read == catalog.resolveLocal(Narrow.class.getMethod("get")).orElseThrow());
            check(read.canonicalView().returnType().equals(new TypeShape.Named(Extra.class)));
            reject("subtype", () -> writeBean(new Extra()));
            reject("object", () -> beans("[1]", 1, new Counts()));
        }
        var method = MethodCatalog.inspect(Both.class).find(new MethodSignature("read", List.of())).orElseThrow();
        check(method.views().size() == 2 && method.canonicalView().returnType().equals(typed));
        System.out.println("C1 inherited T=List<Bean>, raw/typed arguments and returns, reversed parents OK");
    }

    static void decimals() throws Exception {
        var random = new Random(21);
        var out = new Sink(1048576);
        var values = new ArrayList<Number>();
        int skipped = 0;
        try (var g = JSON.createGenerator(out)) {
            g.writeStartArray();
            for (int i = 0; i < 10000; i++) {
                for (Number n : List.<Number>of(Float.intBitsToFloat(random.nextInt()),
                        Double.longBitsToDouble(random.nextLong()))) {
                    if (!Double.isFinite(n.doubleValue())) {
                        skipped++;
                        continue;
                    }
                    values.add(n);
                    g.writeNumber(n.toString());
                }
            }
            g.writeEndArray();
        }
        try (var p = reader(Arrays.copyOf(out.data, out.used))) {
            check(p.nextToken() == START_ARRAY);
            for (var v : values) {
                p.nextToken();
                Object result = scalar(p, v.getClass());
                if (v instanceof Float f) {
                    check(Float.floatToRawIntBits(f) == Float.floatToRawIntBits((Float) result));
                } else {
                    check(Double.doubleToRawLongBits((Double) v) == Double.doubleToRawLongBits((Double) result));
                }
            }
            check(p.nextToken() == END_ARRAY && p.nextToken() == null);
        }
        System.out.println("C2 finite bitwise=" + values.size() + " nonfinite excluded=" + skipped);
    }

    // Count a matrix, each row and each number. The child index starts at zero.
    static final class Budget {
        int values = 1;
        int cells;
        void enter(int index) throws IOException {
            require(index < 4096, "items");
            require(values < 16384, "values");
            values++;
        }
    }
    static String matrix(int[] lengths, Budget budget) throws IOException {
        var out = new Sink(65536);
        try (var g = JSON.createGenerator(out)) {
            g.writeStartArray();
            for (int i = 0; i < lengths.length; i++) {
                budget.enter(i);
                g.writeStartArray();
                for (int j = 0; j < lengths[i]; j++) {
                    budget.enter(j);
                    g.writeNumber(1);
                    budget.cells++;
                }
                g.writeEndArray();
            }
            g.writeEndArray();
        }
        return new String(out.data, 0, out.used, UTF_8);
    }
    static void count(String json, Budget budget) throws IOException {
        try (JsonParser p = reader(json)) {
            check(p.nextToken() == START_ARRAY);
            int rows = 0;
            while (p.nextToken() != END_ARRAY) {
                budget.enter(rows++);
                check(p.currentToken() == START_ARRAY);
                int index = 0;
                while (p.nextToken() != END_ARRAY) {
                    budget.enter(index++);
                    check(integer(p) == 1);
                    budget.cells++;
                }
            }
            check(p.nextToken() == null);
        }
    }
    static void limits(int[] lengths, String reason) throws Exception {
        int cells = Arrays.stream(lengths).sum();
        var valid = matrix(lengths, new Budget());
        lengths[lengths.length - 1]++;
        var encoding = new Budget();
        var decoding = new Budget();
        reject(reason, () -> matrix(lengths, encoding));
        reject(reason, () -> count(valid.substring(0, valid.length() - 2) + ",1]]", decoding));
        check(encoding.cells == cells && decoding.cells == cells);
        var after = new Budget();
        count(valid, after);
        check(after.cells == cells && after.values == encoding.values && after.values == decoding.values);
        System.out.println("C3 " + reason + " both stopped after cells=" + cells + " values=" + after.values);
    }
    public static void main(String[] args) throws Exception {
        declarations();
        decimals();
        limits(new int[]{4096}, "items");
        limits(new int[]{4096,4096,4096,4091}, "values");
    }
}
