package edu.swu.fcj.spanrpc.experiment.dto;

import com.fasterxml.jackson.core.*;
import edu.swu.fcj.spanrpc.model.TypeShape;
import java.io.*;
import java.lang.invoke.*;
import java.util.*;
import java.util.concurrent.*;

import static com.fasterxml.jackson.core.JsonToken.*;
import static edu.swu.fcj.spanrpc.experiment.dto.PropertyProbe.check;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Fixed two-property binding experiment. Each thread owns its observation log. */
public final class BindingProbe {
    static final ThreadLocal<StringBuilder> TRACE = ThreadLocal.withInitial(StringBuilder::new);
    static void mark(String text) { TRACE.get().append(text); }
    static void reset() { TRACE.get().setLength(0); }
    static void trace(String expected) {
        check(TRACE.get().toString().equals(expected), "trace expected=" + expected + " actual=" + TRACE.get());
    }

    public static class Item {
        private int id;
        private String name;
        public Item() { mark("C"); }
        public int getId() { mark("i"); return id; }
        public void setId(int id) { mark("I"); this.id = id; }
        public String getName() {
            mark("n");
            if ("fail-read".equals(name)) throw new IllegalStateException("getter");
            return name;
        }
        public void setName(String name) {
            mark("N");
            if ("fail-write".equals(name)) throw new IllegalStateException("setter");
            this.name = name;
        }
    }
    public static final class Extra extends Item { public String extra; }
    public static class BadConstructor {
        public BadConstructor() { mark("B"); throw new IllegalStateException("ctor"); }
    }
    static final JsonFactory FACTORY = JsonFactory.builder()
            .disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES)
            .disable(JsonFactory.Feature.INTERN_FIELD_NAMES)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(4)
                    .maxStringLength(64).maxNameLength(64).maxNumberLength(20).build())
            .disable(StreamWriteFeature.AUTO_CLOSE_CONTENT).build();

    record Slot(String name, TypeShape type, MethodHandle read, MethodHandle write) {}
    record Access(MethodHandle create, List<Slot> slots, Map<String,Integer> byName) {}
    static Access prepare() throws ReflectiveOperationException {
        var lookup = MethodHandles.publicLookup();
        var slots = new ArrayList<Slot>();
        var byName = new HashMap<String,Integer>();
        // The fixed names come from this fixture alone. Discovery is tested separately.
        for (String suffix : List.of("Id", "Name")) {
            var getter = Item.class.getMethod("get" + suffix);
            var setter = Item.class.getMethod("set" + suffix, getter.getReturnType());
            String name = java.beans.Introspector.decapitalize(suffix);
            byName.put(name, slots.size());
            slots.add(new Slot(name, new TypeShape.Named(getter.getReturnType()),
                    lookup.unreflect(getter), lookup.unreflect(setter)));
        }
        return new Access(lookup.unreflectConstructor(Item.class.getConstructor()),
                List.copyOf(slots), Map.copyOf(byName));
    }
    static void require(boolean ok, String rule) throws IOException {
        if (!ok) throw new IOException(rule);
    }

    // Only Item and a List<Item> of at most one item. No general-purpose value conversion.
    static Item item(JsonParser p, Access a) throws Throwable {
        require(p.currentToken() == START_OBJECT, "object");
        Object[] values = new Object[2];
        var seen = new BitSet();
        while (p.nextToken() != END_OBJECT) {
            require(p.currentToken() == FIELD_NAME, "key");
            Integer i = a.byName.get(p.currentName());
            require(i != null, "unknown");
            require(!seen.get(i), "duplicate");
            seen.set(i);
            JsonToken token = p.nextToken();
            if (a.slots.get(i).type.equals(new TypeShape.Named(int.class))) {
                require(token == VALUE_NUMBER_INT, "int");
                try { values[i] = Integer.valueOf(p.getText()); }
                catch (NumberFormatException e) { throw new IOException("overflow"); }
            } else {
                require(token == VALUE_NULL || token == VALUE_STRING, "string");
                values[i] = token == VALUE_NULL ? null : p.getText();
            }
        }
        require(seen.cardinality() == 2, "missing");
        Item bean = (Item) a.create.invoke();
        for (int i = 0; i < values.length; i++) a.slots.get(i).write.invoke(bean, values[i]);
        return bean;
    }
    static List<Item> read(String s, Access a) throws Throwable {
        var result = new ArrayList<Item>();
        try (var p = FACTORY.createParser(new StringReader(s))) {
            require(p.nextToken() == START_ARRAY, "array");
            while (p.nextToken() != END_ARRAY) {
                require(result.size() < 1, "limit");
                result.add(item(p, a));
            }
            require(p.nextToken() == null, "trailing");
        }
        return result;
    }
    static String write(Item value, Access a) throws Throwable {
        require(value.getClass() == Item.class, "subtype");
        // Tiny test strings only. The sink here makes no byte-limit claim.
        var bytes = new ByteArrayOutputStream();
        try (var g = FACTORY.createGenerator(bytes)) {
            g.writeStartArray();
            g.writeStartObject();
            for (var slot : a.slots) {
                Object v = slot.read.invoke(value);
                g.writeFieldName(slot.name);
                if (v instanceof Integer id) g.writeNumber(id);
                else if (v == null) g.writeNull();
                else g.writeString((String) v);
            }
            g.writeEndObject();
            g.writeEndArray();
        }
        return bytes.toString(UTF_8);
    }
    interface Action { void run() throws Throwable; }
    static void rejected(String reason, String expectedTrace, Action action) throws Throwable {
        reset();
        try { action.run(); }
        catch (IOException | IllegalStateException e) {
            if (!reason.equals(e.getMessage())) throw e;
            trace(expectedTrace);
            return;
        }
        throw new AssertionError("expected " + reason);
    }
    static void binding(Access a) throws Throwable {
        String input = "[{\"name\":null,\"id\":7}]";
        var item = read(input, a).getFirst();
        check(item.id == 7 && item.name == null, "values");
        check(write(item, a).equals("[{\"id\":7,\"name\":null}]"), "order");
        trace("CINin");
        rejected("missing", "", () -> read("[{\"id\":1}]", a));
        rejected("unknown", "", () -> read("[{\"@type\":\"java.lang.Runtime\"}]", a));
        rejected("duplicate", "", () -> read("[{\"id\":1,\"\\u0069d\":2,\"name\":null}]", a));
        rejected("int", "", () -> read("[{\"id\":null,\"name\":null}]", a));
        rejected("int", "", () -> read("[{\"id\":1.2,\"name\":\"x\"}]", a));
        rejected("overflow", "", () -> read("[{\"id\":2147483648,\"name\":\"x\"}]", a));
        rejected("string", "", () -> read("[{\"id\":1,\"name\":2}]", a));
        rejected("setter", "CIN", () -> read("[{\"name\":\"fail-write\",\"id\":1}]", a));
        rejected("trailing", "CIN", () -> read(input + " []", a));
        rejected("limit", "CIN", () -> read("[{\"id\":1,\"name\":null},{}]", a));
        var bad = MethodHandles.publicLookup().unreflectConstructor(BadConstructor.class.getConstructor());
        rejected("ctor", "B", () -> { Object ignored = bad.invoke(); });
        item.name = "fail-read";
        rejected("getter", "in", () -> write(item, a));
        var extra = new Extra();
        rejected("subtype", "", () -> write(extra, a));
        System.out.println("B valid=CINin malformed-before-constructor=7 setter/trailing/limit=CIN getter=in ctor=B subtype=no-getter");
    }

    static final class Link {
        Link left, right;
    }
    static int walk(Link n, Set<Link> path, int remaining) throws IOException {
        if (n == null) return 0;
        require(remaining > 0, "depth");
        require(path.add(n), "cycle");
        try { return 1 + walk(n.left, path, remaining - 1) + walk(n.right, path, remaining - 1); }
        finally { path.remove(n); }
    }
    static void isolation(Access a) throws Throwable {
        var root = new Link();
        root.left = root.right = new Link();
        Set<Link> path = Collections.newSetFromMap(new IdentityHashMap<>());
        check(walk(root, path, 2) == 3 && path.isEmpty(), "shared");
        root.left.right = root;
        rejected("cycle", "", () -> walk(root, path, 3));
        check(path.isEmpty(), "cycle cleanup");
        root.left.right = null;
        rejected("depth", "", () -> walk(root, path, 1));
        check(path.isEmpty() && walk(root, path, 2) == 3, "recovery");
        try (var pool = Executors.newFixedThreadPool(4)) {
            var barrier = new CyclicBarrier(4);
            var futures = new ArrayList<Future<Void>>();
            for (int i = 0; i < 4; i++) {
                int base = i * 100;
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    try {
                        for (int j = 0; j < 100; j++) {
                            rejected("missing", "", () -> read("[{}]", a));
                            String json = "[{\"id\":" + (base + j) + ",\"name\":\"ok\"}]";
                            check(write(read(json, a).getFirst(), a).equals(json), "roundtrip");
                            trace("CINin");
                        }
                    } catch (Throwable t) { throw new AssertionError(t); }
                    finally { TRACE.remove(); }
                    return null;
                }));
            }
            for (var future : futures) future.get(30, TimeUnit.SECONDS);
        }
        System.out.println("C shared=3 cycle/depth cleanup OK, parallel=4x100 invalid/valid pairs");
    }
    public static void main(String[] args) throws Throwable {
        check(FACTORY.version().toString().equals("2.21.10") && Runtime.version().feature() == 21, "version");
        Access access = prepare();
        trace("");
        binding(access);
        isolation(access);
    }
}
