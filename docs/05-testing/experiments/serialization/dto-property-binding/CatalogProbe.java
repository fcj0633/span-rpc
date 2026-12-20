package edu.swu.fcj.spanrpc.experiment.dto;

import com.fasterxml.jackson.core.*;
import edu.swu.fcj.spanrpc.model.*;
import edu.swu.fcj.spanrpc.model.TypeShape.*;

import java.io.*;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.*;

import static com.fasterxml.jackson.core.JsonToken.*;
import static edu.swu.fcj.spanrpc.experiment.dto.BindingProbe.*;
import static edu.swu.fcj.spanrpc.experiment.dto.PropertyProbe.*;

/** Only the single-view fixtures below. No wire protocol, byte limits or general type graph. */
public final class CatalogProbe {
    public static class Cell<T> {
        private T value;
        public Cell() { mark("C"); }
        public T getValue() { mark("g"); return value; }
        public void setValue(T value) { mark("S"); this.value = value; }
    }
    public static class Batch<T> extends Middle<Cell<T>> {
        private String version;
        public Batch() { mark("B"); }
        public String getVersion() { mark("v"); return version; }
        public void setVersion(String version) { mark("V"); this.version = version; }
    }
    public interface Base<T> { T echo(T input); }
    public interface Demo extends Base<Batch<Long>> {
        Cell<String> text(Cell<String> input);
        Cell<Long> number(Cell<Long> input);
    }
    static final JsonFactory JSON = JsonFactory.builder()
            .disable(StreamWriteFeature.AUTO_CLOSE_CONTENT).build();
    static final String REQUEST = "[{\"value\":[[{\"value\":42}]],\"version\":\"v1\"}]";
    static final String RESULT = REQUEST.substring(1, REQUEST.length() - 1);
    static final String WRONG = REQUEST.replace("42", "\"42\"");

    // Bind only the concrete superclass chain exercised here, including Middle<T> -> Parent<List<T[]>>.
    static Access access(Parameterized root) throws Exception {
        var lookup = MethodHandles.publicLookup();
        var pairs = new ArrayList<PropertyProbe.Pair>();
        check(inspect(root.rawClass(), false, pairs).equals("ok"), "property scan");
        var slots = new ArrayList<Slot>();
        var names = new HashMap<String, Integer>();
        for (var pair : pairs) {
            var owner = root;
            check(pair.read().getDeclaringClass() == pair.write().getDeclaringClass(), "same owner");
            while (owner.rawClass() != pair.read().getDeclaringClass()) {
                owner = (Parameterized) shape(owner.rawClass().getGenericSuperclass(), env(owner));
            }
            var bound = shape(pair.read().getGenericReturnType(), env(owner));
            check(bound.equals(shape(pair.write().getGenericParameterTypes()[0], env(owner))), "pair");
            names.put(pair.name(), slots.size());
            slots.add(new Slot(pair.name(), bound, lookup.unreflect(pair.read()), lookup.unreflect(pair.write())));
        }
        return new Access(lookup.unreflectConstructor(root.rawClass().getConstructor()),
                List.copyOf(slots), Map.copyOf(names));
    }

    record Plan(TypeShape argument, TypeShape result, Map<TypeShape, Access> beans) {}
    record Side(MethodCatalog catalog, Map<ServiceMethod, Plan> plans) {
        Plan local(Method m) { return plans.get(catalog.resolveLocal(m).orElseThrow()); }
        Plan remote(MethodSignature key) { return plans.get(catalog.find(key).orElseThrow()); }
    }
    static Side side(boolean useInheritanceProbe) throws Exception {
        var catalog = MethodCatalog.inspect(Demo.class);
        var pending = new ArrayDeque<TypeShape>();
        for (var m : catalog.entries().values()) {
            check(m.views().size() == 1, "single view");
            var view = m.views().getFirst();
            check(view.parameterTypes().size() == 1, "one argument");
            pending.add(view.parameterTypes().getFirst());
            pending.add(view.returnType());
        }
        var index = new HashMap<TypeShape, Access>();
        var preparationBudget = new InheritanceProbe.Budget(64, 65536);
        while (!pending.isEmpty()) {
            var t = pending.remove();
            if (t instanceof TypeShape.Array a) pending.add(a.component());
            else if (t instanceof Parameterized p && p.rawClass() == List.class) pending.add(p.arguments().getFirst());
            else if (t instanceof Parameterized p && (p.rawClass() == Cell.class || p.rawClass() == Batch.class)) {
                if (index.containsKey(t)) continue;
                var bean = useInheritanceProbe ? InheritanceProbe.inspect(p, preparationBudget, false) : access(p);
                index.put(t, bean);
                for (var s : bean.slots()) pending.add(s.type());
            } else check(t.equals(new Named(Long.class)) || t.equals(new Named(String.class)), "fixture leaf");
        }
        check(index.size() == 3, "two Cell types and one Batch");
        var beans = Map.copyOf(index);
        var plans = new HashMap<ServiceMethod, Plan>();
        for (var m : catalog.entries().values()) {
            var v = m.views().getFirst();
            plans.put(m, new Plan(v.parameterTypes().getFirst(), v.returnType(), beans));
        }
        return new Side(catalog, Map.copyOf(plans));
    }

    record Limits(int depth, int items, int values) {}
    static final Limits EXACT = new Limits(5, 2, 7);
    static final class Trial {
        final Limits limits;
        final Map<TypeShape, Access> beans;
        int left;
        Trial(Plan plan, Limits limits) {
            this.limits = limits;
            beans = plan.beans();
            left = limits.values();
        }
        void enter(int depth, int count) throws IOException {
            require(depth <= limits.depth(), "depth");
            require(count <= limits.items(), "items");
            require(count <= left, "values");
        }
        // Small fixed JSON strings only. A request is represented by a synthetic one-element List.
        Object decode(JsonParser p, TypeShape t, int depth) throws Throwable {
            require(left-- > 0, "values");
            if (p.currentToken() == VALUE_NULL) return null;
            if (t instanceof Named n) {
                if (n.type() == String.class) {
                    require(p.currentToken() == VALUE_STRING, "string");
                    return p.getText();
                }
                require(p.currentToken() == VALUE_NUMBER_INT, "long");
                return Long.valueOf(p.getText());
            }
            Access a = beans.get(t);
            enter(depth + 1, a == null ? 0 : a.slots().size());
            if (a == null) {
                require(p.currentToken() == START_ARRAY, "array");
                boolean array = t instanceof TypeShape.Array;
                TypeShape elem = array ? ((TypeShape.Array)t).component() : ((Parameterized)t).arguments().getFirst();
                var list = new ArrayList<>();
                while (p.nextToken() != END_ARRAY) {
                    // Only the request vector is an array at depth zero in these fixtures.
                    if (depth == 0) require(list.isEmpty(), "arity");
                    require(list.size() < limits.items(), "items");
                    list.add(decode(p, elem, depth + 1));
                }
                return array ? list.toArray((Object[]) Array.newInstance(((Parameterized)elem).rawClass(), list.size())) : list;
            }
            require(p.currentToken() == START_OBJECT, "object");
            var values = new Object[a.slots().size()];
            var seen = new BitSet();
            while (p.nextToken() != END_OBJECT) {
                require(p.currentToken() == FIELD_NAME, "key");
                Integer pos = a.byName().get(p.currentName());
                require(pos != null, "unknown");
                require(!seen.get(pos), "duplicate");
                seen.set(pos);
                p.nextToken();
                values[pos] = decode(p, a.slots().get(pos).type(), depth + 1);
            }
            require(seen.cardinality() == values.length, "missing");
            Object bean = a.create().invoke();
            for (int i = 0; i < values.length; i++) a.slots().get(i).write().invoke(bean, values[i]);
            return bean;
        }
        void encode(JsonGenerator g, TypeShape t, Object value, int depth) throws Throwable {
            require(left-- > 0, "values");
            if (value == null) { g.writeNull(); return; }
            if (t instanceof Named n) {
                require(n.type() == value.getClass(), "wrong leaf");
                if (value instanceof Long l) g.writeNumber(l);
                else g.writeString((String)value);
                return;
            }
            Access a = beans.get(t);
            enter(depth + 1, a == null ? 0 : a.slots().size());
            if (a == null) {
                g.writeStartArray();
                if (t instanceof TypeShape.Array arr) {
                    require(value.getClass() == ((Parameterized)arr.component()).rawClass().arrayType(), "array class");
                    var cells = (Object[])value;
                    require(cells.length <= limits.items(), "items");
                    for (Object cell : cells) encode(g, arr.component(), cell, depth + 1);
                } else {
                    int count = 0;
                    for (Object item : (List<?>)value) {
                        require(++count <= limits.items(), "items");
                        encode(g, ((Parameterized)t).arguments().getFirst(), item, depth + 1);
                    }
                }
                g.writeEndArray();
                return;
            }
            require(value.getClass() == ((Parameterized)t).rawClass(), "subtype");
            g.writeStartObject();
            for (var slot : a.slots()) {
                require(left > 0, "values");
                g.writeFieldName(slot.name());
                encode(g, slot.type(), slot.read().invoke(value), depth + 1);
            }
            g.writeEndObject();
        }
    }
    static TypeShape vector(Plan p) { return new Parameterized(List.class, null, List.of(p.argument())); }
    static Object load(Plan plan, boolean request, String input, Limits limits) throws Throwable {
        try (var p = JSON.createParser(new StringReader(input))) {
            p.nextToken();
            if (request) require(p.currentToken() == START_ARRAY, "vector");
            Object value = new Trial(plan, limits).decode(p, request ? vector(plan) : plan.result(), 0);
            require(p.nextToken() == null, "trailing");
            if (!request) return value;
            var args = (List<?>)value;
            require(args.size() == 1, "arity");
            return args.getFirst();
        }
    }
    static String save(Plan plan, boolean request, Object value, Limits limits) throws Throwable {
        var out = new StringWriter();
        try (var g = JSON.createGenerator(out)) {
            new Trial(plan, limits).encode(g, request ? vector(plan) : plan.result(),
                    request ? Collections.singletonList(value) : value, 0);
        }
        return out.toString();
    }

    static void verify(Object value, long expected) {
        var b = (Batch<?>) value;
        Object cells = b.getValue().getFirst();
        check(cells.getClass() == Cell[].class && ((Cell<?>[])cells)[0].value.equals(expected)
                && b.version.equals("v1"), "nested types and values");
    }
    static final class Target implements Base<Batch<Long>> {
        int calls;
        public Batch<Long> echo(Batch<Long> b) { calls++; return b; }
    }
    @SuppressWarnings("unchecked") // Fixture crosses an erased simulated dispatch boundary.
    static void exercise(Plan client, Plan server) throws Throwable {
        var target = new Target();
        reset();
        Object input = load(client, true, REQUEST, EXACT);
        verify(input, 42);
        trace("CSBV");
        reset();
        String request = save(client, true, input, EXACT);
        check(request.equals(REQUEST), "request");
        var arg = (Batch<Long>)load(server, true, request, EXACT);
        verify(arg, 42);
        String response = save(server, false, target.echo(arg), new Limits(4, 2, 6));
        check(response.equals(RESULT), "response");
        verify(load(client, false, response, new Limits(4, 2, 6)), 42);
        trace("gvCSBVgvCSBV");
        check(target.calls == 1, "valid call");
        var responseTarget = new Target();
        String broken = save(server, false, responseTarget.echo(arg), EXACT).replace("42", "\"42\"");
        rejected("long", "", () -> load(client, false, broken, EXACT));
        check(responseTarget.calls == 1, "failed response after one call");

        var rejectedTarget = new Target();
        for (String error : List.of("depth", "items", "values")) {
            var limits = switch (error) {
                case "depth" -> new Limits(4, 2, 7);
                case "items" -> new Limits(5, 1, 7);
                default -> new Limits(5, 2, 6);
            };
            rejected(error, error.equals("values") ? "CS" : "",
                    () -> rejectedTarget.echo((Batch<Long>)load(server, true, request, limits)));
            rejected(error, error.equals("values") ? "g" : "", () -> save(client, true, input, limits));
        }
        rejected("long", "", () -> rejectedTarget.echo((Batch<Long>)load(server, true, WRONG, EXACT)));
        rejected("missing", "CS", () -> rejectedTarget.echo((Batch<Long>)load(server, true,
                request.replace(",\"version\":\"v1\"", ""), EXACT)));
        rejected("trailing", "CSBV", () -> rejectedTarget.echo((Batch<Long>)load(server, true, request + "[]", EXACT)));
        rejected("arity", "", () -> rejectedTarget.echo((Batch<Long>)load(server, true, "[]", EXACT)));
        rejected("arity", "", () -> rejectedTarget.echo((Batch<Long>)load(server, true,
                "[null," + RESULT + "]", EXACT)));
        check(rejectedTarget.calls == 0, "no call");
        // Deliberate heap pollution via erased accessor, retaining Cell[] as the runtime array.
        Cell.class.getMethod("setValue", Object.class).invoke(((Batch<?>)input).getValue().getFirst()[0], "42");
        rejected("wrong leaf", "g", () -> save(client, true, input, EXACT));
        System.out.println("T echo(Object) -> Batch<Long>, List<Cell<Long>[]>, request=5/2/7 response=4/2/6");
        System.out.println("T rejects read/write depth=-/- items=-/- values=CS/g missing=CS trailing=CSBV polluted=g");
        System.out.println("T local calls: invalid requests=0 (including wrong arity), invalid response after echo=1");
    }
    static void parallel(Plan client, Plan server) throws Exception {
        try (var pool = Executors.newFixedThreadPool(4)) {
            var barrier = new CyclicBarrier(4);
            var futures = new ArrayList<Future<Void>>();
            for (int i = 0; i < 4; i++) {
                int base = i * 100;
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    try {
                        for (int j = 0; j < 100; j++) {
                            rejected("long", "", () -> load(server, true, WRONG, EXACT));
                            String json = REQUEST.replace("42", Integer.toString(base + j));
                            Object value = load(server, true, json, EXACT);
                            verify(value, base + j);
                            verify(load(client, false, save(server, false, value, EXACT), EXACT), base + j);
                            trace("CSBVgvCSBV");
                        }
                    } catch (Throwable t) { throw new AssertionError(t); }
                    finally { TRACE.remove(); }
                    return null;
                }));
            }
            for (var future : futures) future.get(30, TimeUnit.SECONDS);
        }
        System.out.println("T parallel=4x100 invalid/valid pairs");
    }
    public static void main(String[] args) throws Throwable {
        check(Runtime.version().feature() == 21 && JSON.version().toString().equals("2.21.10"), "version");
        boolean useInheritanceProbe = args.length == 1 && args[0].equals("inheritance");
        var client = side(useInheritanceProbe);
        var server = side(useInheritanceProbe);
        if (useInheritanceProbe) System.out.println("T using H accessor discovery and binding");
        trace("");
        var text = client.local(Demo.class.getMethod("text", Cell.class));
        var number = client.local(Demo.class.getMethod("number", Cell.class));
        check(text.beans() == number.beans() && !text.argument().equals(number.argument()), "index");
        String literal = "{\"value\":\"42\"}";
        String numeric = "{\"value\":42}";
        check(save(text, false, load(text, false, literal, EXACT), EXACT).equals(literal), "text");
        check(save(number, false, load(number, false, numeric, EXACT), EXACT).equals(numeric), "number");
        rejected("long", "", () -> load(number, false, literal, EXACT));
        rejected("string", "", () -> load(text, false, numeric, EXACT));
        var local = client.local(Base.class.getMethod("echo", Object.class));
        var remote = server.remote(new MethodSignature("echo", List.of("java.lang.Object")));
        check(local.argument().equals(remote.argument()) && local.result().equals(remote.result())
                && local.beans() != remote.beans(), "independent directories");
        exercise(local, remote);
        parallel(local, remote);
    }
}
