package edu.swu.fcj.spanrpc.experiment;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.core.util.JsonRecyclerPools;
import edu.swu.fcj.spanrpc.model.*;

import java.io.*;
import java.nio.charset.CharacterCodingException;
import java.util.*;
import java.util.concurrent.*;

import static com.fasterxml.jackson.core.JsonToken.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Fixed fixtures for D1-V2. No generic binder, transport or application dispatch. */
public final class Probe {
    public static class Bean {
        private int id;
        public int getId() { return id; }
        public void setId(int id) { this.id = id; }
    }
    public static final class Extra extends Bean { public int extra; }
    public interface Base<T> { T echo(T value); }
    public interface Api extends Base<List<Bean>> {
        void find(String s);
        void find(Long n);
    }
    public interface Raw { void put(List items); }
    public interface Typed { void put(List<Bean> items); }
    public interface Wide { Bean get(); }
    public interface Narrow { Extra get(); }
    public interface Mixed extends Raw, Typed, Wide, Narrow {}
    enum Color { RED }

    static final MethodCatalog API = MethodCatalog.inspect(Api.class);
    static final JsonFactory JSON = JsonFactory.builder()
            .disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES)
            .disable(JsonFactory.Feature.INTERN_FIELD_NAMES)
            .recyclerPool(JsonRecyclerPools.nonRecyclingPool())
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(3)
                    .maxNameLength(64).maxNumberLength(32).maxStringLength(64).build())
            .streamWriteConstraints(StreamWriteConstraints.builder().maxNestingDepth(3).build())
            .disable(StreamWriteFeature.AUTO_CLOSE_CONTENT).build();

    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    static void require(boolean ok, String reason) throws IOException {
        if (!ok) throw new IOException(reason);
    }
    interface Action { void run() throws Exception; }
    static void reject(String reason, Action action) throws Exception {
        try { action.run(); }
        catch (IOException ex) {
            if (reason.equals(ex.getMessage()) || reason.equals(ex.getClass().getSimpleName())) return;
            throw ex;
        }
        throw new AssertionError("expected " + reason);
    }

    static JsonParser reader(byte[] bytes) throws IOException {
        return JSON.createParser(new InputStreamReader(new ByteArrayInputStream(bytes), UTF_8.newDecoder()));
    }
    static JsonParser reader(String s) throws IOException { return reader(s.getBytes(UTF_8)); }
    static String text(JsonParser p) throws IOException {
        require(p.currentToken() == VALUE_STRING, "string");
        String value = p.getText();
        require(value.length() <= 64, "chars");
        return value;
    }
    static int integer(JsonParser p) throws IOException {
        require(p.currentToken() == VALUE_NUMBER_INT, "integer");
        try { return Integer.parseInt(p.getText()); }
        catch (NumberFormatException e) { throw new IOException("range", e); }
    }

    // The one fixture deliberately only accepts the exact resolved shape List<Bean>.
    static Class<?> element() {
        var m = API.find(new MethodSignature("echo", List.of("java.lang.Object"))).orElseThrow();
        var t = new TypeShape.Parameterized(List.class, null, List.of(new TypeShape.Named(Bean.class)));
        for (var view : m.views()) {
            check(view.parameterTypes().equals(List.of(t)) && view.returnType().equals(t));
        }
        return ((TypeShape.Named) ((TypeShape.Parameterized)
                m.canonicalView().returnType()).arguments().getFirst()).type();
    }
    static final class Counts {
        int values, created;
        void charge() throws IOException { require(values < 5, "values"); values++; }
    }
    static List<Bean> beans(String input, int maxItems, Counts counts) throws Exception {
        Class<?> type = element();
        try (var p = reader(input)) {
            require(p.nextToken() == START_ARRAY, "list");
            counts.charge();
            var result = new ArrayList<Bean>();
            while (p.nextToken() != END_ARRAY) {
                require(result.size() < maxItems, "items");
                counts.charge();
                require(p.currentToken() == START_OBJECT, "object");
                require(p.nextToken() == FIELD_NAME && p.currentName().equals("id"), "property");
                counts.charge();
                p.nextToken();
                int id = integer(p);
                require(p.nextToken() == END_OBJECT, "extra");
                var bean = (Bean) type.getConstructor().newInstance();
                counts.created++;
                type.getMethod("setId", int.class).invoke(bean, id);
                result.add(bean);
            }
            require(p.nextToken() == null, "trailing");
            return result;
        }
    }
    static String writeBean(Bean bean) throws IOException {
        require(bean.getClass() == element(), "subtype");
        var sink = new Sink(64);
        try (var g = JSON.createGenerator(sink)) {
            g.writeStartArray();
            g.writeStartObject();
            g.writeNumberField("id", bean.getId());
            g.writeEndObject();
            g.writeEndArray();
        }
        return new String(sink.data, 0, sink.used, UTF_8);
    }
    static void roundTrip(int id) throws Exception {
        var bean = new Bean();
        bean.setId(id);
        var restored = beans(writeBean(bean), 2, new Counts()).getFirst();
        check(restored.getClass() == Bean.class && restored.getId() == id);
    }
    static void catalog() throws Exception {
        for (var c : List.of(Long.class, String.class)) {
            var m = API.find(new MethodSignature("find", List.of(c.getName()))).orElseThrow();
            check(m.canonicalView().parameterTypes().equals(List.of(new TypeShape.Named(c))));
            check(m.canonicalView().returnType().equals(new TypeShape.Named(void.class)));
        }
        check(API.find(new MethodSignature("find", List.of("unknown.Class"))).isEmpty());
        var mixed = MethodCatalog.inspect(Mixed.class);
        for (var name : List.of("put", "get")) {
            var m = mixed.find(new MethodSignature(name, name.equals("put")
                    ? List.of("java.util.List") : List.of())).orElseThrow();
            check(m.views().size() == 2);
            System.out.println(name + " views=" + m.views().stream().map(v ->
                    v.parameterTypes().isEmpty() ? v.returnType() : v.parameterTypes().getFirst()).toList());
        }
        roundTrip(Integer.MIN_VALUE);
        roundTrip(Integer.MAX_VALUE);
        System.out.println("A1 echo(Object) -> List<Bean>, overloads Long/String, void declaration OK");
    }

    static final class Sink extends OutputStream {
        final byte[] data;
        int used, rejected;
        Sink(int limit) { data = new byte[limit]; }
        public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }
        public void write(byte[] b, int off, int len) throws IOException {
            if (len > data.length - used) {
                rejected = len;
                throw new IOException("bytes");
            }
            System.arraycopy(b, off, data, used, len);
            used += len;
        }
    }
    static Object scalar(JsonParser p, Class<?> type) throws IOException {
        if (p.currentToken() == VALUE_NULL) {
            require(!type.isPrimitive(), "null");
            return null;
        }
        if (type == String.class) return text(p);
        if (type == Color.class) {
            try { return Color.valueOf(text(p)); }
            catch (IllegalArgumentException e) { throw new IOException("enum", e); }
        }
        if (type == Boolean.class) {
            require(p.currentToken() == VALUE_TRUE || p.currentToken() == VALUE_FALSE, "boolean");
            return p.getBooleanValue();
        }
        String s = p.getText();
        if (type == Double.class || type == Float.class) {
            require(p.currentToken() == VALUE_NUMBER_FLOAT, "decimal");
            Number n;
            if (type == Float.class) n = Float.valueOf(s);
            else n = Double.valueOf(s);
            require(Double.isFinite(n.doubleValue()) && n.toString().equals(s), "float");
            return n;
        }
        require(p.currentToken() == VALUE_NUMBER_INT, "integer");
        try {
            if (type == Byte.class) return Byte.valueOf(s);
            if (type == Short.class) return Short.valueOf(s);
            if (type == Integer.class) return integer(p);
            if (type == Long.class) return Long.valueOf(s);
            if (type == Character.class) {
                int code = integer(p);
                require(code >= 0 && code <= 65535, "char");
                return (char) code;
            }
        } catch (NumberFormatException e) { throw new IOException("range", e); }
        throw new AssertionError(type);
    }
    static void scalars() throws Exception {
        var values = List.of(Byte.MIN_VALUE, Short.MAX_VALUE, Integer.MIN_VALUE, Long.MAX_VALUE,
                Long.MIN_VALUE, true, '\ud800', '\uffff', Float.MIN_VALUE, -0.0f, Float.MAX_VALUE,
                Double.MIN_VALUE, -0.0d, Double.MAX_VALUE, "中文😀", Color.RED);
        var out = new Sink(512);
        try (var g = JSON.createGenerator(out)) {
            g.writeStartArray();
            for (var v : values) {
                switch (v) {
                    case Character c -> g.writeNumber((int) c);
                    case Number n -> g.writeNumber(n.toString());
                    case Boolean b -> g.writeBoolean(b);
                    case Color c -> g.writeString(c.name());
                    case String s -> g.writeString(s);
                    default -> throw new AssertionError();
                }
            }
            g.writeNull();
            g.writeEndArray();
        }
        try (var p = reader(Arrays.copyOf(out.data, out.used))) {
            check(p.nextToken() == START_ARRAY);
            for (var v : values) {
                p.nextToken();
                check(v.equals(scalar(p, v.getClass())));
            }
            check(p.nextToken() == VALUE_NULL && scalar(p, Integer.class) == null);
            check(p.nextToken() == END_ARRAY && p.nextToken() == null);
        }
        var special = new Sink(64);
        try (var g = JSON.createGenerator(special)) { g.writeNumber(Double.NaN); }
        check(collection("[\"x\",[1,2]]").equals(Map.of("x", Set.of(1, 2))));
        check(collection("[\"\\ud800\",[1],\"@type\",[]]").containsKey("\ud800"));
        int[] input = {Integer.MIN_VALUE, Integer.MAX_VALUE};
        var array = new Sink(64);
        try (var g = JSON.createGenerator(array)) { g.writeArray(input, 0, input.length); }
        try (var p = reader(Arrays.copyOf(array.data, array.used))) {
            check(p.nextToken() == START_ARRAY);
            int[] result = new int[2];
            for (int i = 0; i < result.length; i++) {
                p.nextToken();
                result[i] = integer(p);
            }
            check(Arrays.equals(input, result) && p.nextToken() == END_ARRAY && p.nextToken() == null);
        }
        System.out.println("A2 scalars=" + values.size() + " + null, Map<String,Set<Integer>>, int[] OK"
                + ", default NaN=" + new String(special.data, 0, special.used, UTF_8));
    }
    static Map<String, Set<Integer>> collection(String s) throws IOException {
        try (var p = reader(s)) {
            var map = new LinkedHashMap<String, Set<Integer>>();
            check(p.nextToken() == START_ARRAY);
            while (p.nextToken() != END_ARRAY) {
                String key = text(p);
                var set = new LinkedHashSet<Integer>();
                require(map.putIfAbsent(key, set) == null, "key");
                require(p.nextToken() == START_ARRAY, "missing set");
                while (p.nextToken() != END_ARRAY) require(set.add(integer(p)), "duplicate");
            }
            check(p.nextToken() == null);
            return map;
        }
    }
    static void invalid() throws Exception {
        for (var row : List.of(
                List.of("128", Byte.class, "range"), List.of("9223372036854775808", Long.class, "range"),
                List.of("65536", Character.class, "char"), List.of("1.2", Integer.class, "integer"),
                List.of("\"1\"", Integer.class, "integer"), List.of("null", int.class, "null"),
                List.of("1e999", Float.class, "float"), List.of("1e-999", Double.class, "float"),
                List.of("1.0000000000000001", Double.class, "float"), List.of("\"BAD\"", Color.class, "enum"))) {
            try (var p = reader((String) row.getFirst())) {
                p.nextToken();
                reject((String) row.getLast(), () -> scalar(p, (Class<?>) row.get(1)));
            }
        }
        reject("key", () -> collection("[\"x\",[],\"x\",[]]"));
        reject("duplicate", () -> collection("[\"x\",[1,1]]"));
        reject("missing set", () -> collection("[\"x\"]"));
        reject("string", () -> collection("[null,[]]"));
        reject("property", () -> beans("[{\"@type\":\"unknown.Class\"}]", 2, new Counts()));
        reject("property", () -> beans("[{}]", 2, new Counts()));
        reject("extra", () -> beans("[{\"id\":1,\"id\":2}]", 2, new Counts()));
        reject("trailing", () -> beans("[] []", 2, new Counts()));
        reject("JsonEOFException", () -> beans("[", 2, new Counts()));
        reject("subtype", () -> writeBean(new Extra()));
        try (var p = reader(new byte[]{34, (byte) 0xc0, 34})) {
            p.nextToken();
            p.getText();
            throw new AssertionError();
        } catch (CharacterCodingException expected) { /* malformed UTF-8 */ }
        System.out.println("A3 invalid numbers/types, fields, duplicates, truncation, trailing, UTF-8 OK");
    }
    static void nested(int depth) throws IOException {
        try (var p = reader("[".repeat(depth) + "]".repeat(depth))) {
            while (p.nextToken() != null) { /* force parsing */ }
        }
    }
    static void walk(List<?> list, IdentityHashMap<Object, Boolean> path) throws IOException {
        require(path.put(list, true) == null, "cycle");
        try {
            for (Object child : list) if (child instanceof List<?> sub) walk(sub, path);
        } finally { path.remove(list); }
    }
    static void limits() throws Exception {
        nested(3);
        reject("StreamConstraintsException", () -> nested(4));
        var counts = new Counts();
        String two = "[{\"id\":1},{\"id\":2}]";
        beans(two, 2, counts);
        check(counts.created == 2 && counts.values == 5);
        var byItem = new Counts();
        reject("items", () -> beans(two, 1, byItem));
        var byValue = new Counts();
        reject("values", () -> beans("[{\"id\":1},{\"id\":2},{\"id\":3}]", 3, byValue));
        check(byItem.created == 1 && byValue.created == 2);
        System.out.println("A4 depth=3/4, created at item/value rejection=" + byItem.created + "/" + byValue.created);
        for (int n : List.of(64, 65, 4096)) {
            try (var p = reader("{\"" + "a".repeat(n) + "\":1}")) {
                check(p.nextToken() == START_OBJECT && p.nextToken() == FIELD_NAME);
                System.out.println("name=" + n + " library accepted");
                if (n > 64) reject("key length", () -> require(p.currentName().length() <= 64, "key length"));
                else check(p.currentName().length() == n);
            } catch (StreamConstraintsException ex) {
                check(n > 64);
                System.out.println("name=" + n + " library rejected");
            }
            try (var p = reader("\"" + "a".repeat(n) + "\"")) {
                p.nextToken();
                p.getText();
                System.out.println("length=" + n + " library accepted");
                if (n > 64) reject("chars", () -> text(p));
                else check(text(p).length() == 64);
            } catch (StreamConstraintsException ex) {
                check(n > 64);
                System.out.println("length=" + n + " library rejected");
            }
        }
        var shared = List.of(1);
        walk(List.of(shared, shared), new IdentityHashMap<>());
        var cycle = new ArrayList<>();
        cycle.add(cycle);
        reject("cycle", () -> walk(cycle, new IdentityHashMap<>()));
        try (var g = JSON.createGenerator(new Sink(64))) {
            for (int i = 0; i < 3; i++) g.writeStartArray();
            reject("StreamConstraintsException", g::writeStartArray);
        }
        var exact = new Sink(8);
        try (var g = JSON.createGenerator(exact)) { g.writeString("中文"); }
        check(exact.used == 8);
        var shortSink = new Sink(7);
        var generator = JSON.createGenerator(shortSink);
        generator.writeString("中文");
        check(shortSink.used == 0);
        reject("bytes", generator::close);
        check(shortSink.used == 0 && shortSink.rejected == 8);
        var limited = new Sink(9000);
        int[] written = {0};
        reject("bytes", () -> {
            try (var g = JSON.createGenerator(limited)) {
                g.writeStartArray();
                for (; written[0] < 1000; written[0]++) g.writeString("a".repeat(64));
                g.writeEndArray();
            }
        });
        check(written[0] < 1000 && limited.used > 0 && limited.used <= 9000);
        System.out.println("cycles/shared OK, close rejected 8/7, stream accepted=" + limited.used
                + " rejected chunk=" + limited.rejected + " completed strings=" + written[0]);
    }
    // Check the proposed limits separately from the deliberately tiny rejection fixtures.
    static void candidateEdges() throws Exception {
        var factory = JsonFactory.builder()
                .disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES)
                .disable(JsonFactory.Feature.INTERN_FIELD_NAMES)
                .recyclerPool(JsonRecyclerPools.nonRecyclingPool())
                .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32)
                        .maxStringLength(65536).maxNameLength(65536).maxNumberLength(32).build())
                .streamWriteConstraints(StreamWriteConstraints.builder().maxNestingDepth(32).build())
                .build();
        for (String s : List.of("中".repeat(65536), "😀".repeat(32768), "\ud800", "\udfff")) {
            var out = new Sink(1048576);
            try (var g = factory.createGenerator(out)) {
                for (int d = 1; d < 32; d++) g.writeStartArray();
                g.writeStartArray();
                g.writeString(s);
                g.writeString(s);
                g.writeEndArray();
                for (int d = 1; d < 32; d++) g.writeEndArray();
            }
            try (var p = factory.createParser(new InputStreamReader(
                    new ByteArrayInputStream(out.data, 0, out.used), UTF_8.newDecoder()))) {
                for (int d = 1; d < 32; d++) check(p.nextToken() == START_ARRAY);
                check(p.nextToken() == START_ARRAY && p.nextToken() == VALUE_STRING && s.equals(p.getText()));
                check(p.nextToken() == VALUE_STRING && s.equals(p.getText()));
                check(p.nextToken() == END_ARRAY);
                for (int d = 1; d < 32; d++) check(p.nextToken() == END_ARRAY);
                check(p.nextToken() == null);
            }
        }
        try (var p = reader("{\"\\ud800\":1}")) {
            check(p.nextToken() == START_OBJECT);
            reject("JsonParseException", p::nextToken);
        }
        System.out.println("depth 32, UTF-16 65536, isolated surrogate in pair array OK, high surrogate as field rejected");
    }
    public static void main(String[] args) throws Exception {
        System.out.println(Runtime.version() + " jackson-core " + JSON.version());
        check(Runtime.version().feature() == 21 && JSON.version().toString().equals("2.21.10"));
        catalog();
        scalars();
        invalid();
        limits();
        candidateEdges();
        try (var pool = Executors.newFixedThreadPool(4)) {
            var ready = new CyclicBarrier(4);
            var tasks = new ArrayList<Future<Void>>();
            for (int i = 0; i < 4; i++) {
                int base = i * 100;
                tasks.add(pool.submit(() -> {
                    ready.await(10, TimeUnit.SECONDS);
                    for (int k = 0; k < 100; k++) {
                        reject("property", () -> beans("[{}]", 2, new Counts()));
                        roundTrip(base + k);
                    }
                    return null;
                }));
            }
            for (var f : tasks) f.get(30, TimeUnit.SECONDS);
        }
        System.out.println("A5 4 x 100 invalid/valid pairs OK");
    }
}
