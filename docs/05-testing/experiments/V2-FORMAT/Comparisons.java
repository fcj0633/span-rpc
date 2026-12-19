package edu.swu.fcj.spanrpc.experiment.format;

import com.esotericsoftware.kryo.Kryo;
import com.esotericsoftware.kryo.KryoException;
import com.esotericsoftware.kryo.io.Input;
import com.esotericsoftware.kryo.io.Output;
import com.esotericsoftware.kryo.serializers.BeanSerializer;
import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.cbor.CBORParser;
import com.fasterxml.jackson.dataformat.cbor.CBORFactory;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

import static edu.swu.fcj.spanrpc.experiment.format.FormatBench.*;
import static com.fasterxml.jackson.core.JsonToken.*;

/** Local test vectors. All root types and all lengths in this experiment are controlled. */
public final class Comparisons {
    public static final class Renamed {
        private long id;
        private String role;
        public long getId() { return id; }
        public void setId(long id) { this.id = id; }
        public String getRole() { return role; }
        public void setRole(String role) { this.role = role; }
    }
    public static final class State {
        private String name;
        private String internalNote;
        static int gets, sets;
        public String getName() { gets++; return name; }
        public void setName(String v) { sets++; name = v; }
    }
    public static final class Counter {
        static int created;
        private int id;
        public Counter() { created++; }
        public int getId() { return id; }
        public void setId(int value) { id = value; }
    }
    interface Action { void run() throws Exception; }
    static String outcome(Action fn) {
        try { fn.run(); return "accepted"; }
        catch (Exception e) { return e.getClass().getSimpleName(); }
    }
    static String reject(Action fn) {
        String result = outcome(fn);
        check(!result.equals("accepted"), "unexpected acceptance");
        return result;
    }
    static void basic(ModeId mode) throws Exception {
        var a = new Path(mode, CAP);
        var b = new Path(mode, CAP);
        var list = new ArrayList<>(Arrays.asList(null, new User(Long.MIN_VALUE, null),
                new User(Long.MAX_VALUE, "重庆😀"), new User(0, "")));
        byte[] payload = a.encode(list);
        check(list.equals(b.decode(payload, true, 4)), "extremes / null " + mode);
        check(List.of().equals(b.decode(a.encode(new ArrayList<User>()), true, 0)), "empty");
        String trunc = reject(() -> b.decode(Arrays.copyOf(payload, payload.length - 1), true, 4));
        String tail = reject(() -> b.decode(Arrays.copyOf(payload, payload.length + 1), true, 4));
        String over = reject(() -> b.decode(payload, true, 3));
        check(list.equals(b.decode(payload, true, 4)), "recovery");
        var scalar = (User)sample(1);
        int size = a.encode(scalar).length;
        String exact = outcome(() -> new Path(mode, size).encode(scalar));
        String shortByOne = reject(() -> new Path(mode, size - 1).encode(scalar));
        String lone = outcome(() -> {
            var bad = new User(1, "\ud800");
            if (!bad.equals(b.decode(a.encode(bad), false, 1))) throw new IOException("changed");
        });
        System.out.printf("%s bounds OK listBytes=%d trunc=%s tail=%s limit=%s exact=%s short=%s surrogate=%s%n",
                mode, payload.length, trunc, tail, over, exact, shortByOne, lone);
    }
    static void nested(ModeId mode) throws Exception {
        var a = new Path(mode, CAP);
        var b = new Path(mode, CAP);
        var src = new LinkedHashMap<String, List<User>>();
        src.put("users", new ArrayList<>(Arrays.asList(new User(7, "张三"), null)));
        src.put("empty", new ArrayList<>());
        src.put("none", null);
        byte[] payload;
        Object result;
        if (a.k == null) {
            try (var g = a.factory.createGenerator(a.sink)) {
                g.writeStartArray(src, src.size() * 2);
                for (var e : src.entrySet()) {
                    g.writeString(e.getKey());
                    if (e.getValue() == null) g.writeNull();
                    else {
                        g.writeStartArray(e.getValue(), e.getValue().size());
                        for (var u : e.getValue()) writeUser(g, u);
                        g.writeEndArray();
                    }
                }
                g.writeEndArray();
            }
            payload = a.sink.snapshot();
            try (var p = b.parser(payload)) {
                var dst = new LinkedHashMap<String, List<User>>();
                require(p.nextToken() == START_ARRAY, "root");
                while (p.nextToken() != END_ARRAY) {
                    require(dst.size() < 3 && p.currentToken() == VALUE_STRING, "key");
                    String key = p.getText();
                    require(!dst.containsKey(key), "dupe");
                    if (p.nextToken() == VALUE_NULL) dst.put(key, null);
                    else {
                        require(p.currentToken() == START_ARRAY, "list");
                        var values = new ArrayList<User>();
                        while (p.nextToken() != END_ARRAY) {
                            require(values.size() < 2, "size");
                            values.add(readUser(p));
                        }
                        dst.put(key, values);
                    }
                }
                require(p.nextToken() == null, "tail");
                result = dst;
            }
        } else {
            a.k.register(LinkedHashMap.class, 54);
            b.k.register(LinkedHashMap.class, 54);
            payload = a.encode(src);
            var in = new Input(payload);
            result = b.k.readObject(in, LinkedHashMap.class);
            check(in.position() == payload.length, "tail");
        }
        check(src.equals(result), "nested " + mode);
        System.out.println(mode + " nested Map<String,List<User>> bytes=" + payload.length);
    }
    static void bytes(ModeId mode) throws Exception {
        byte[] raw = new byte[4096];
        for (int i = 0; i < raw.length; i++) raw[i] = (byte)i;
        var path = new Path(mode, CAP);
        var reader = new Path(mode, CAP);
        if (path.k != null) {
            byte[] wire = path.encode(raw);
            check(Arrays.equals(raw, reader.k.readObject(new Input(wire), byte[].class)), "blob");
            System.out.println(mode + " blob native=" + wire.length);
            return;
        }
        for (boolean compact : List.of(false, true)) {
            path.sink.used = 0;
            try (var g = path.factory.createGenerator(path.sink)) {
                if (compact) g.writeBinary(raw);
                else {
                    g.writeStartArray(raw, raw.length);
                    for (byte x : raw) g.writeNumber(x);
                    g.writeEndArray();
                }
            }
            byte[] wire = path.sink.snapshot();
            try (var p = reader.parser(wire)) {
                p.nextToken();
                if (compact) {
                    var out = new Sink(raw.length);
                    p.readBinaryValue(out);
                    check(Arrays.equals(raw, out.snapshot()), "binary payload");
                } else {
                    require(p.currentToken() == START_ARRAY, "array");
                    for (byte x : raw) check(p.nextToken() == VALUE_NUMBER_INT && p.getIntValue() == x, "byte");
                    check(p.nextToken() == END_ARRAY, "end");
                }
                check(p.nextToken() == null, "tail");
            }
            System.out.println(mode + " blob " + (!compact ? "array" : mode == ModeId.JSON ? "base64" : "native")
                    + "=" + wire.length);
        }
    }
    static void floating(ModeId mode) throws Exception {
        var a = new Path(mode, CAP);
        var b = new Path(mode, CAP);
        var labels = new ArrayList<String>();
        for (double d : new double[]{-0.0, Double.MIN_VALUE, Double.MAX_VALUE, Double.POSITIVE_INFINITY,
                Double.NEGATIVE_INFINITY, Double.longBitsToDouble(0x7ff8000000000042L)}) {
            double got;
            if (a.k != null) {
                got = b.k.readObject(new Input(a.encode(d)), Double.class);
            } else {
                a.sink.used = 0;
                try (var g = a.factory.createGenerator(a.sink)) { g.writeNumber(d); }
                try (var p = b.parser(a.sink.snapshot())) {
                    if (p.nextToken() != VALUE_NUMBER_FLOAT) {
                        labels.add(p.currentToken().name());
                        continue;
                    }
                    got = p.getDoubleValue();
                }
            }
            labels.add(Double.doubleToRawLongBits(d) == Double.doubleToRawLongBits(got)
                    ? "bits" : Double.isNaN(got) ? "NaN-changed" : "changed");
        }
        check(labels.subList(0,3).equals(List.of("bits","bits","bits")), "finite");
        System.out.println(mode + " numbers=" + labels);
    }

    static <T> void register(Kryo k, boolean bean, Class<T> type, int id) {
        if (bean) k.register(type, new BeanSerializer<T>(k, type), id);
        else k.register(type, id);
    }
    static void mismatch(ModeId mode) throws Exception {
        var a = new Path(mode, CAP);
        var b = new Path(mode, CAP);
        var renamed = new Renamed();
        renamed.setId(1001);
        renamed.setRole("admin");
        if (a.k == null) {
            try (var g = a.factory.createGenerator(a.sink)) {
                g.writeStartObject(renamed, 2);
                g.writeNumberField("id", renamed.getId());
                g.writeStringField("role", renamed.getRole());
                g.writeEndObject();
            }
            String rejection = reject(() -> b.decode(a.sink.snapshot(), false, 1));
            System.out.println(mode + " renamed=" + rejection);
            return;
        }
        boolean bean = mode == ModeId.BEAN;
        register(a.k, bean, Renamed.class, 55);
        // Known root without a class tag, sender DTO renamed, receiver still expects User.
        var user = (User)b.decode(a.encode(renamed), false, 1);
        check("admin".equals(user.getName()) && user.getId() == 1001, "renamed");
        register(a.k, bean, State.class, 56);
        register(b.k, bean, State.class, 56);
        State original = new State();
        original.name = "public";
        original.internalNote = "fixture-only";
        State.gets = State.sets = 0;
        State restored = b.k.readObject(new Input(a.encode(original)), State.class);
        check(original.name.equals(restored.name), "state");
        System.out.printf("%s role-as-name=%s internalFieldRestored=%s gets=%d sets=%d%n",
                mode, user.getName(), restored.internalNote != null, State.gets, State.sets);

        register(a.k, bean, Counter.class, 57);
        register(b.k, bean, Counter.class, 57);
        var c = new Counter();
        var mixed = new ArrayList<>(List.of(c, c));
        byte[] bytes = a.encode(mixed);
        Counter.created = 0;
        String limit = reject(() -> b.decode(bytes, true, 1));
        int before = Counter.created;
        Counter.created = 0;
        String wrong = reject(() -> b.decode(bytes, true, 2));
        System.out.printf("%s listLimit=%s constructed=%d wrongDeclaredType=%s constructed=%d%n",
                mode, limit, before, wrong, Counter.created);
        check(before == 2 && Counter.created == 2, "registered but not declared");
        // Verify the option for a per-collection check, only for this one class.
        var limited = instance(bean);
        register(limited, bean, Counter.class, 57);
        var serializer = new com.esotericsoftware.kryo.serializers.CollectionSerializer<ArrayList<?>>() {
            @Override protected ArrayList<?> create(Kryo k, Input input, Class<? extends ArrayList<?>> t, int size) {
                if (size < 0 || size > 1) throw new KryoException("early items");
                return super.create(k, input, t, size);
            }
        };
        limited.register(ArrayList.class, serializer, 51);
        Counter.created = 0;
        String early = reject(() -> limited.readObject(new Input(bytes), ArrayList.class));
        check(Counter.created == 0, "early rejection");
        var small = new ArrayList<>(List.of(c));
        var decoded = limited.readObject(new Input(a.encode(small)), ArrayList.class);
        check(decoded.size() == 1 && Counter.created == 1, "early guard allowed boundary");
        System.out.println(mode + " customList=" + early + " constructed=0 then valid=1");
    }
    static void databind() throws Exception {
        for (var factory : List.of(new JsonFactory(), new CBORFactory())) {
            var m = new ObjectMapper(factory);
            var t = m.getTypeFactory().constructCollectionType(List.class, User.class);
            byte[] normal = m.writerFor(t).writeValueAsBytes(sample(1000));
            check(sample(1000).equals(m.readerFor(t).readValue(normal)), "databind batch");
            State.gets = State.sets = 0;
            State s = new State();
            s.name = "public";
            s.internalNote = "fixture-only";
            var r = m.readValue(m.writeValueAsBytes(s), State.class);
            check("public".equals(r.name), "databind");
            var missing = m.readValue(m.writeValueAsBytes(Map.of("name", "Alice")), User.class);
            System.out.printf("%s databind batch=%d missingId=%d internalFieldRestored=%s gets=%d sets=%d%n",
                    factory.getFormatName(), normal.length, missing.getId(), r.internalNote != null, State.gets, State.sets);
        }
    }
    static void jsonInputs() throws Exception {
        var path = new Path(ModeId.JSON, CAP);
        var json = "{\"id\":1001,\"name\":\"Alice\"}";
        for (var charset : List.of(java.nio.charset.StandardCharsets.UTF_8, java.nio.charset.StandardCharsets.UTF_16)) {
            byte[] wire = json.getBytes(charset);
            String strict = outcome(() -> check(sample(1).equals(path.decode(wire, false, 1)), "strict"));
            String direct = outcome(() -> {
                try (var p = path.factory.createParser(wire)) {
                    p.nextToken();
                    check(sample(1).equals(readUser(p)) && p.nextToken() == null, "bytes");
                }
            });
            System.out.println("JSON " + charset + " strict=" + strict + " byteParser=" + direct);
        }
    }
    static void cborKeys() throws Exception {
        var b = new Path(ModeId.CBOR, CAP);
        // CBOR map {1:0, "1":1}, two distinct keys under RFC 8949.
        try (var p = (CBORParser)b.parser(HexFormat.of().parseHex("a20100613101"))) {
            var keys = new ArrayList<String>();
            while (p.nextToken() != null) if (p.currentToken() == FIELD_NAME) keys.add(p.currentName());
            System.out.println("CBOR mixed key names=" + keys);
        }
    }
    // A tiny well-formed nested sample vs its truncated prefix. No large allocations.
    static void sizesAndDepth(ModeId mode) throws Exception {
        Path p = new Path(mode, CAP);
        if (p.k != null) {
            byte[] wire = p.encode(new byte[33]);
            class ObservedInput extends Input {
                int requested;
                ObservedInput() { super(Arrays.copyOf(wire, 1)); }
                @Override public byte[] readBytes(int length) {
                    requested = length;
                    return super.readBytes(length);
                }
            }
            var in = new ObservedInput();
            String truncated = reject(() -> p.k.readObject(in, byte[].class));
            check(in.requested == 33, "length handed down");
            var graph = new ArrayList<>();
            graph.add(graph);
            String cycle = reject(() -> p.encode(graph));
            check(p.decode(p.encode(sample(1)), false, 1).equals(sample(1)), "after cycle");
            System.out.printf("%s lengthOnly requested=%d then=%s cycle=%s%n", mode, in.requested, truncated, cycle);
        } else {
            try (var g = p.factory.createGenerator(p.sink)) {
                for (int i = 0; i < 32; i++) g.writeStartArray(null, 1);
                g.writeNumber(1);
                for (int i = 0; i < 32; i++) g.writeEndArray();
            }
            byte[] d32 = p.sink.snapshot();
            try (var parser = p.parser(d32)) {
                while (parser.nextToken() != null) { /* consume */ }
            }
            p.sink.used = 0;
            JsonFactory permissive = mode == ModeId.JSON ? new JsonFactory() : new CBORFactory();
            try (var g = permissive.createGenerator(p.sink)) {
                for (int i = 0; i < 33; i++) g.writeStartArray(null, 1);
                g.writeNumber(1);
                for (int i = 0; i < 33; i++) g.writeEndArray();
            }
            String d33 = outcome(() -> {
                try (var parser = p.parser(p.sink.snapshot())) {
                    while (parser.nextToken() != null) { /* consume */ }
                }
            });
            String w33 = outcome(() -> {
                try (var g = p.factory.createGenerator(new Sink(256))) {
                    for (int i = 0; i < 33; i++) g.writeStartArray(null, 1);
                    g.writeNumber(1);
                    for (int i = 0; i < 33; i++) g.writeEndArray();
                }
            });
            System.out.println(mode + " depth32 OK read33=" + d33 + " write33=" + w33);
        }
    }

    static void parallel(ModeId mode) throws Exception {
        try (var pool = Executors.newFixedThreadPool(4)) {
            var gate = new CyclicBarrier(4);
            var tasks = new ArrayList<Future<Void>>();
            for (int i = 0; i < 4; i++) {
                int base = i * 100;
                tasks.add(pool.submit(() -> {
                    var path = new Path(mode, CAP);
                    gate.await(10, TimeUnit.SECONDS);
                    for (int j = 0; j < 100; j++) {
                        var u = new User(base + j, "test-" + j);
                        byte[] data = path.encode(u);
                        reject(() -> path.decode(Arrays.copyOf(data, data.length - 1), false, 1));
                        check(u.equals(path.decode(data, false, 1)), "parallel recovery");
                    }
                    return null;
                }));
            }
            for (var t : tasks) t.get(30, TimeUnit.SECONDS);
        }
        System.out.println(mode + " worker-local 4x100 pairs OK");
    }
    public static void main(String[] args) throws Exception {
        check(Runtime.version().feature() == 21, "JDK");
        check(new JsonFactory().version().toString().equals("2.21.10"), "JSON");
        check(new CBORFactory().version().toString().equals("2.21.10"), "CBOR");
        for (var mode : ModeId.values()) {
            basic(mode);
            nested(mode);
            bytes(mode);
            floating(mode);
            mismatch(mode);
            sizesAndDepth(mode);
            parallel(mode);
        }
        databind();
        jsonInputs();
        cborKeys();
    }
}
