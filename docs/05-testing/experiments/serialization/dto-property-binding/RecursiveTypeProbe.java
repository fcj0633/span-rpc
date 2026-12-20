package edu.swu.fcj.spanrpc.experiment.dto;

import com.fasterxml.jackson.core.*;
import edu.swu.fcj.spanrpc.model.*;
import edu.swu.fcj.spanrpc.model.TypeShape.*;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;

import static com.fasterxml.jackson.core.JsonToken.*;
import static edu.swu.fcj.spanrpc.experiment.dto.BindingProbe.*;
import static edu.swu.fcj.spanrpc.experiment.dto.InheritanceProbe.*;
import static edu.swu.fcj.spanrpc.experiment.dto.PropertyProbe.check;

/** R: bounded preparation and fixed recursive value shape. Small fixtures only. */
public final class RecursiveTypeProbe {
    public static class Node {
        private long id;
        private Node left, right;
        public Node() { mark("C"); }
        public long getId() { mark("i"); return id; }
        public void setId(long id) { mark("I"); this.id = id; }
        public Node getLeft() { mark("l"); return left; }
        public void setLeft(Node left) { mark("L"); this.left = left; }
        public Node getRight() { mark("r"); return right; }
        public void setRight(Node right) { mark("R"); this.right = right; }
    }
    public static class A {
        public B getNext() { return null; }
        public void setNext(B next) {}
    }
    public static class B {
        public A getNext() { return null; }
        public void setNext(A next) {}
    }
    public static class Alternating<T,U> {
        public Alternating<U,T> getNext() { return null; }
        public void setNext(Alternating<U,T> next) {}
        public T getValue() { return null; }
        public void setValue(T value) {}
    }
    public static class Grow<T> {
        public Grow<List<T>> getNext() { return null; }
        public void setNext(Grow<List<T>> next) {}
    }
    public static class Duo<T,U> {
        public T getFirst() { return null; }
        public void setFirst(T value) {}
        public U getSecond() { return null; }
        public void setSecond(U value) {}
    }
    public static class DoubleGrow<T> {
        public DoubleGrow<Duo<T,T>> getNext() { return null; }
        public void setNext(DoubleGrow<Duo<T,T>> value) {}
    }
    public static class BadA {
        public Node getGood() { return null; }
        public void setGood(Node value) {}
        public BadB getNext() { return null; }
        public void setNext(BadB value) {}
    }
    public static class BadB {
        public BadA getNext() { return null; }
        public void setNext(BadA value) {}
        public Object getUnsupported() { return null; }
        public void setUnsupported(Object value) {}
    }
    public interface Api {
        Node tree();
        A mutual();
        Alternating<String,Long> alternating();
        Grow<String> growing();
        DoubleGrow<String> doubling();
        BadA bad();
        BadB badAgain();
        Node goodAgain();
        List<Node[]> nested();
    }
    static final Map<String,TypeShape> ROOTS;
    static {
        var roots = new HashMap<String,TypeShape>();
        MethodCatalog.inspect(Api.class).entries().values().forEach(m ->
                roots.put(m.signature().methodName(), m.canonicalView().returnType()));
        ROOTS = Map.copyOf(roots);
    }
    static final Set<Class<?>> BEANS = Set.of(Node.class, A.class, B.class, Alternating.class,
            Grow.class, DoubleGrow.class, BadA.class, BadB.class, Duo.class);
    static final Set<Class<?>> LEAVES = Set.of(long.class, Long.class, String.class);

    /**
     * Candidate preparation transaction per method. Only fully checked closures reach completed.
     * attempted counts unique logical shapes across the service, including unsuccessful attempts.
     */
    static final class Preparation {
        final int maxNodes;
        final Budget budget;
        final Set<TypeShape> attempted = new HashSet<>();
        final Map<TypeShape, Access> completed = new HashMap<>();
        int inspections;
        Preparation(int nodes, int depth, int work) {
            maxNodes = nodes;
            budget = new Budget(depth, work);
        }
        void method(String... names) throws Exception {
            var pending = new ArrayDeque<TypeShape>();
            for (var name : names) pending.add(ROOTS.get(name));
            var visited = new HashSet<TypeShape>();
            var staged = new HashMap<TypeShape, Access>();
            while (!pending.isEmpty()) {
                TypeShape current = pending.removeFirst();
                budget.inspect(current);
                if (!attempted.contains(current)) {
                    need(attempted.size() < maxNodes, "prepare-nodes");
                    attempted.add(current);
                }
                if (!visited.add(current) || completed.containsKey(current)) continue;
                if (current instanceof TypeShape.Array a) pending.add(a.component());
                else if (current instanceof Parameterized p && p.rawClass() == List.class) {
                    need(complete(p), "unbound");
                    pending.add(p.arguments().getFirst());
                } else {
                    var type = raw(current);
                    if (LEAVES.contains(type)) continue;
                    need(BEANS.contains(type) && complete(current), "unsupported");
                    var access = InheritanceProbe.inspect(current, budget, false);
                    inspections++;
                    // Small experiment fixtures have at most three slots; general slot quota is separate.
                    staged.put(current, access);
                    for (var slot : access.slots()) pending.add(slot.type());
                }
            }
            completed.putAll(staged);
        }
    }
    interface TestAction { void run() throws Throwable; }
    static void rejected(String reason, TestAction action) throws Throwable {
        try { action.run(); }
        catch (Reject ex) { check(ex.getMessage().equals(reason), "expected " + reason + " got " + ex); return; }
        throw new AssertionError("accepted " + reason);
    }
    static Preparation prep(int count) { return new Preparation(count, 64, 65536); }

    static Access closure() throws Throwable {
        reset();
        var exact = prep(2);
        exact.method("tree");
        check(exact.attempted.size() == 2 && exact.completed.size() == 1, "node self");
        var small = prep(1);
        rejected("prepare-nodes", () -> small.method("tree"));
        check(small.completed.isEmpty(), "no partial node");

        var mutual = prep(2);
        mutual.method("mutual");
        check(mutual.attempted.size() == 2 && mutual.completed.size() == 2, "mutual");
        var alt = prep(4);
        alt.method("alternating");
        check(alt.attempted.size() == 4 && alt.completed.size() == 2, "full shape alternate");
        check(alt.completed.values().stream().map(a -> a.slots().get(1).type()).collect(java.util.stream.Collectors.toSet())
                .equals(Set.of(new Named(Long.class),new Named(String.class))), "different args");

        // Use observed work cost to exercise both sides of the same deterministic bound.
        int work = exact.budget.used;
        var exactWork = new Preparation(2, 64, work);
        exactWork.method("tree");
        check(exactWork.budget.used == work, "work exact");
        var tooLittle = new Preparation(2, 64, work - 1);
        rejected("prepare-work", () -> tooLittle.method("tree"));
        check(tooLittle.completed.isEmpty(), "work failure");
        TypeShape deep = new Named(String.class);
        for (int i = 0; i < 11; i++) deep = new Parameterized(List.class, null, List.of(deep));
        TypeShape atDepth = deep;
        new Budget(12,1000).inspect(atDepth);
        rejected("shape-depth", () -> new Budget(11,1000).inspect(atDepth));

        for (boolean badFirst : List.of(false, true)) {
            var session = prep(128);
            if (!badFirst) session.method("tree");
            rejected("unsupported", () -> session.method("bad"));
            rejected("unsupported", () -> session.method("badAgain"));
            check(session.completed.keySet().stream().noneMatch(t -> raw(t) == BadA.class || raw(t) == BadB.class), "invalid not published");
            if (badFirst) session.method("tree");
            int scans = session.inspections;
            session.method("goodAgain", "nested");
            check(session.completed.size() == 1 && session.inspections == scans, "reuse completed closure");
            System.out.println("R staging badFirst=" + badFirst + " inspections=" + scans + " published=1");
        }
        var multiRoot = prep(128);
        rejected("unsupported", () -> multiRoot.method("tree","bad"));
        check(multiRoot.completed.isEmpty(), "whole method atomic");
        multiRoot.method("tree");
        check(multiRoot.completed.size() == 1, "recovery after type failure");

        var growing = new Preparation(4096, 12, 65536);
        rejected("shape-depth", () -> growing.method("growing"));
        check(growing.completed.isEmpty(), "growth no publication");
        var nodeCap = new Preparation(5, 64, 65536);
        rejected("prepare-nodes", () -> nodeCap.method("growing"));
        check(nodeCap.attempted.size() == 5 && nodeCap.completed.isEmpty(), "growth node cap");
        var doubling = new Preparation(4096, 64, 4096);
        rejected("prepare-work", () -> doubling.method("doubling"));
        check(doubling.budget.used == 4096 && doubling.completed.isEmpty(), "expansion work cap");
        var normalGrowth = prep(4096);
        rejected("shape-depth", () -> normalGrowth.method("growing"));
        var normalDoubling = prep(4096);
        rejected("prepare-work", () -> normalDoubling.method("doubling"));
        check(normalGrowth.completed.isEmpty() && normalDoubling.completed.isEmpty(), "candidate caps");

        // Independent DAG: repeated references share an object but record hashCode visits both branches.
        TypeShape shape = new Named(String.class);
        for (int i = 0; i < 25; i++) shape = new Parameterized(Duo.class, new Named(RecursiveTypeProbe.class), List.of(shape,shape));
        TypeShape huge = shape;
        Budget dag = new Budget(64, 1024);
        rejected("prepare-work", () -> dag.inspect(huge));
        check(dag.used == 1024, "pre-hash expansion check");
        trace("");
        System.out.println("R closed nodes self=2 mutual=2 alternating=4, exactWork=" + work
                + " growDepthInspections=" + growing.inspections + " growNodeCap=5 doubleWork=4096 DAG=1024");
        System.out.println("R depth12 exact / 11 reject; candidate 64/65536 grow=" + normalGrowth.inspections
                + " double=" + normalDoubling.inspections + " (no publication)");
        return exact.completed.get(ROOTS.get("tree"));
    }

    static final JsonFactory JSON = JsonFactory.builder()
            .disable(StreamWriteFeature.AUTO_CLOSE_CONTENT).build();
    static final class Values {
        final int maxDepth;
        int left;
        final Access access;
        final Set<Object> path = Collections.newSetFromMap(new IdentityHashMap<>());
        Values(int maxDepth, int maxValues, Access access) {
            this.maxDepth = maxDepth; left = maxValues; this.access = access;
        }
        void charge() { need(left > 0, "values"); left--; }
        void depth(int d) { need(d <= maxDepth, "depth"); }
        void write(JsonGenerator gen, Object value, int depth) throws Throwable {
            charge();
            if (value == null) { gen.writeNull(); return; }
            depth(depth);
            need(value.getClass() == Node.class, "subclass");
            need(path.add(value), "cycle");
            try {
                gen.writeStartObject();
                for (var slot : access.slots()) {
                    need(left > 0, "values");
                    Object child = slot.read().invoke(value);
                    gen.writeFieldName(slot.name());
                    if (slot.name().equals("id")) { charge(); gen.writeNumber((Long) child); }
                    else write(gen, child, depth + 1);
                }
                gen.writeEndObject();
            } finally { path.remove(value); }
        }
        Object read(JsonParser parser, int depth) throws Throwable {
            charge();
            if (parser.currentToken() == VALUE_NULL) return null;
            depth(depth);
            need(parser.currentToken() == START_OBJECT, "object");
            need(left >= access.slots().size(), "values");
            Object[] values = new Object[access.slots().size()];
            BitSet seen = new BitSet();
            while (parser.nextToken() != END_OBJECT) {
                need(parser.currentToken() == FIELD_NAME, "field");
                Integer pos = access.byName().get(parser.currentName());
                need(pos != null && !seen.get(pos), "field");
                parser.nextToken();
                if (access.slots().get(pos).type().equals(new Named(long.class))) {
                    charge();
                    need(parser.currentToken() == VALUE_NUMBER_INT, "long");
                    values[pos] = Long.parseLong(parser.getText());
                } else values[pos] = read(parser, depth + 1);
                seen.set(pos);
            }
            need(seen.cardinality() == values.length, "missing");
            Object value = access.create().invoke();
            for (int i = 0; i < values.length; i++) access.slots().get(i).write().invoke(value, values[i]);
            return value;
        }
        String save(Node n) throws Throwable {
            var out = new StringWriter();
            try (var generator = JSON.createGenerator(out)) { write(generator, n, 1); }
            finally { check(path.isEmpty(), "path cleanup"); }
            return out.toString();
        }
        Node load(String text) throws Throwable {
            try (var parser = JSON.createParser(new StringReader(text))) {
                parser.nextToken();
                Node n = (Node) read(parser, 1);
                need(parser.nextToken() == null, "trailing");
                return n;
            }
        }
    }
    static Node tree(long id) {
        var root = new Node(); root.id = id;
        var leaf = new Node(); leaf.id = id + 1;
        root.left = root.right = leaf;
        reset();
        return root;
    }
    static String roundtrip(Access access, long id) throws Throwable {
        var input = tree(id);
        String wire = new Values(2,10,access).save(input);
        trace("ililrrilr");
        reset();
        Node recovered = new Values(2,10,access).load(wire);
        check(recovered.id == id && recovered.left.id == id+1 && recovered.right.id == id+1
                && recovered.left != recovered.right && recovered.left.left == null, "shared by value");
        trace("CILRCILRCILR");
        return wire;
    }
    static void values(Access access) throws Throwable {
        String wire = roundtrip(access, 7);
        var input = tree(7);
        rejected("depth", () -> new Values(1,10,access).save(input));
        reset();
        rejected("depth", () -> new Values(1,10,access).load(wire));
        trace("");
        reset();
        rejected("values", () -> new Values(2,9,access).save(input));
        reset();
        rejected("values", () -> new Values(2,9,access).load(wire));
        trace("CILR"); // Only the first leaf could finish.
        reset();
        int[] calls = {0};
        String bad = wire.replace("\"right\":{\"id\":8", "\"right\":{\"id\":\"8\"");
        rejected("long", () -> { new Values(2,10,access).load(bad); calls[0]++; });
        trace("CILR");
        reset();
        rejected("trailing", () -> { new Values(2,10,access).load(wire+"[]"); calls[0]++; });
        trace("CILRCILRCILR");
        check(calls[0] == 0, "invalid request has no simulated dispatch");
        reset();
        input.left = input;
        rejected("cycle", () -> new Values(4,20,access).save(input));
        trace("il"); // No second visit to the ancestor getters.
        input.left = input.right;
        reset();
        check(new Values(2,10,access).save(input).equals(wire), "after cycle");

        try (var pool = Executors.newFixedThreadPool(4)) {
            var barrier = new CyclicBarrier(4);
            var futures = new ArrayList<Future<Void>>();
            for (int i = 0; i < 4; i++) {
                int base = i * 100;
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    try {
                        for (int j = 0; j < 100; j++) {
                            var cycle = tree(base+j);
                            cycle.left = cycle;
                            rejected("cycle", () -> new Values(4,20,access).save(cycle));
                            roundtrip(access, base+j);
                        }
                    } catch (Throwable t) { throw new AssertionError(t); }
                    finally { TRACE.remove(); }
                    return null;
                }));
            }
            for (var future : futures) future.get(30, TimeUnit.SECONDS);
        }
        System.out.println("R values shared twice D=2 N=10 exact, D=1/N=9 reject, cycle before repeated getter, 4x100 pairs");
    }
    public static void main(String[] args) throws Throwable {
        Access index = closure();
        values(index);
    }
}
