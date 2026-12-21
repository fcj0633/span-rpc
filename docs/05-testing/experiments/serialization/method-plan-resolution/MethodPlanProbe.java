package edu.swu.fcj.spanrpc.experiment.dto;

import edu.swu.fcj.spanrpc.model.*;
import edu.swu.fcj.spanrpc.model.TypeShape.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import static edu.swu.fcj.spanrpc.experiment.dto.BindingProbe.Access;
import static edu.swu.fcj.spanrpc.experiment.dto.CatalogProbe.Cell;
import static edu.swu.fcj.spanrpc.experiment.dto.CatalogProbe.Batch;

/** Isolated experiment using the actual D1-02 catalog and the V2-02 binding fixtures. */
@SuppressWarnings({"rawtypes", "unchecked"})
public final class MethodPlanProbe {
    public interface Raw { List echo(List input); }
    public interface Typed { List<Long> echo(List<Long> input); }
    public interface RawFirst extends Raw, Typed {}
    public interface TypedFirst extends Typed, Raw {}
    public interface RawOverride extends Typed { List echo(List input); }
    public interface RawParameter { ArrayList<Long> split(List input); }
    public interface TypedParameter { List split(List<Long> input); }
    public interface Split extends RawParameter, TypedParameter {}
    public interface Generic<T> { T bridge(T value); }
    public interface Bridge extends Generic<String> { String bridge(String value); }
    public interface SameContext<T> { T overload(T value); }
    public interface Concrete { String overload(String value); }
    public interface DifferentKeys extends SameContext<String>, Concrete {}
    public interface Bounded<T extends CharSequence> extends Generic<T> {
        @Override T bridge(T value);
        String bridge(String value);
    }
    public interface BoundString extends Bounded<String> {}
    public interface Wide {
        List<? extends Number> upper();
        List<? super Long> lower();
        Collection<Long> collection();
        Object object();
        Number number();
        edu.swu.fcj.spanrpc.experiment.dto.PropertyProbe.Parent<List<Cell<Long>[]>>[] array();
        edu.swu.fcj.spanrpc.experiment.dto.PropertyProbe.Parent<List<Cell<Long>[]>> bean();
        List<?> any();
    }
    public interface Narrow {
        ArrayList<Long> upper();
        List<Number> lower(); // Number is not an admitted leaf; use LowerGood below.
        ArrayList<Long> collection();
        String object();
        Long number();
        Batch<Long>[] array();
        Batch<Long> bean();
        List<String> any();
    }
    public interface WideFirst extends Wide, Narrow {}
    public interface NarrowFirst extends Narrow, Wide {}
    public interface LowerWide { List<? super Integer> lower(); }
    public interface LowerGood { List<Integer> lower(); }
    public interface LowerBoth extends LowerWide, LowerGood {}
    public interface StandardWide { List<Long> custom(); }
    public interface UnsupportedNarrow { LinkedList<Long> custom(); }
    public interface CustomBoth extends StandardWide, UnsupportedNarrow { String ok(); }
    public static class RawCell extends Cell {}
    public interface CellWide { Cell<Long> unchecked(); }
    public interface CellNarrow { RawCell unchecked(); }
    public interface Unchecked extends CellWide, CellNarrow {}
    public interface MethodVar { <T> T variable(); }
    public interface RawBean { Cell rawBean(Cell input); }
    public interface TypedBean { Cell<Long> rawBean(Cell<Long> input); }
    public interface BeanBoth extends RawBean, TypedBean {}
    public interface RawArray { List[] rawArray(List[] input); }
    public interface TypedArray { List<Long>[] rawArray(List<Long>[] input); }
    public interface ArrayBoth extends RawArray, TypedArray {}
    public interface RawOnly { List unsupported(); }
    public static class Broken<T> {
        private Cell<T> cell;
        private Object extra;
        public Cell<T> getCell() { return cell; }
        public void setCell(Cell<T> value) { cell = value; }
        public Object getExtra() { return extra; }
        public void setExtra(Object value) { extra = value; }
    }
    public interface Mixed extends RawOnly {
        Batch<Long> batch(Batch<Long> value);
        Cell<Long> cell();
        Cell<String> text();
        Broken<Long> bad(Cell<String> value);
        void done();
        int count(int n, Integer boxed);
        String[] spread(String... values);
        default String ignored() { throw new AssertionError("default invoked"); }
    }

    static void check(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); }
    static final class Unsupported extends RuntimeException {
        Unsupported(String reason) { super(reason); }
    }
    static final class Exhausted extends RuntimeException {}
    static final class Budget {
        int left;
        final Runnable charge;
        Budget(int work) { this(work, () -> {}); }
        Budget(int work, Runnable charge) { left = work; this.charge = charge; }
        void tick(int depth) {
            if (depth > 64 || left <= 0) throw new Exhausted();
            charge.run();
            left--;
        }
        void inspect(TypeShape s, int depth) {
            tick(depth);
            switch (s) {
                case TypeShape.Array a -> inspect(a.component(), depth + 1);
                case Parameterized p -> {
                    if (p.owner() != null) inspect(p.owner(), depth + 1);
                    for (var arg : p.arguments()) inspect(arg, depth + 1);
                }
                case Wildcard w -> {
                    for (var bound : w.upperBounds()) inspect(bound, depth + 1);
                    for (var bound : w.lowerBounds()) inspect(bound, depth + 1);
                }
                default -> {}
            }
        }
    }
    static Class<?> erasure(TypeShape s) {
        return switch (s) {
            case Named n -> n.type();
            case Parameterized p -> p.rawClass();
            case TypeShape.Array a -> {
                Class<?> c = erasure(a.component());
                yield c == null ? null : c.arrayType();
            }
            default -> null;
        };
    }
    static boolean complete(TypeShape s) {
        return switch (s) {
            case Named n -> n.type().getTypeParameters().length == 0;
            case TypeShape.Array a -> complete(a.component());
            case Parameterized p -> (p.owner() == null || Modifier.isStatic(p.rawClass().getModifiers())
                    || complete(p.owner())) && p.arguments().stream().allMatch(MethodPlanProbe::complete);
            default -> false;
        };
    }
    static boolean rawAlias(TypeShape full, TypeShape other) {
        if (full instanceof TypeShape.Array a && other instanceof TypeShape.Array b)
            return rawAlias(a.component(), b.component());
        return full instanceof Parameterized p && other instanceof Named n && p.rawClass() == n.type();
    }
    static TypeShape substitute(Type t, Map<TypeVariable<?>, TypeShape> env, Budget budget, int depth) {
        budget.tick(depth);
        return switch (t) {
            case Class<?> c -> c.isArray()
                    ? new TypeShape.Array(substitute(c.componentType(), env, budget, depth + 1)) : new Named(c);
            case GenericArrayType a -> new TypeShape.Array(substitute(a.getGenericComponentType(), env, budget, depth + 1));
            case TypeVariable<?> v -> env.getOrDefault(v, new Variable(v));
            case ParameterizedType p -> {
                var args = new ArrayList<TypeShape>();
                for (Type arg : p.getActualTypeArguments()) args.add(substitute(arg, env, budget, depth + 1));
                TypeShape owner = p.getOwnerType() == null ? null : substitute(p.getOwnerType(), env, budget, depth + 1);
                yield new Parameterized((Class<?>) p.getRawType(), owner, args);
            }
            default -> throw new Unsupported("projection-type");
        };
    }
    // Trusted ancestor projection, all reachable paths must provide the same shape.
    static TypeShape project(TypeShape source, Class<?> target, Budget budget) {
        var pending = new ArrayDeque<TypeShape>();
        var visited = new HashSet<TypeShape>();
        TypeShape result = null;
        pending.add(source);
        while (!pending.isEmpty()) {
            TypeShape current = pending.removeFirst();
            budget.inspect(current, 1);
            if (!visited.add(current)) continue;
            Class<?> raw = erasure(current);
            if (raw == target) {
                if (result != null && !result.equals(current)) throw new Unsupported("projection-conflict");
                result = current;
                continue;
            }
            // An erased generic edge cannot supply a target's missing type arguments.
            if (!complete(current)) return null;
            var edges = new ArrayList<Type>(List.of(raw.getGenericInterfaces()));
            if (raw.getGenericSuperclass() != null) edges.add(raw.getGenericSuperclass());
            for (Type edge : edges) {
                budget.tick(1);
                Class<?> parent = edge instanceof ParameterizedType p ? (Class<?>) p.getRawType() : (Class<?>) edge;
                if (target.isAssignableFrom(parent)) {
                    TypeShape shape = substitute(edge, InheritanceProbe.bindings(current), budget, 1);
                    budget.inspect(shape, 1);
                    pending.add(shape);
                }
            }
        }
        return result;
    }
    static boolean narrower(TypeShape full, TypeShape wide, Budget budget) {
        budget.inspect(full, 1);
        budget.inspect(wide, 1);
        if (full.equals(wide)) return true;
        Class<?> a = erasure(full), b = erasure(wide);
        if (a == null || b == null || a.isPrimitive() || b.isPrimitive() || !b.isAssignableFrom(a)) return false;
        if (wide instanceof Named) return true;
        if (wide instanceof TypeShape.Array w && full instanceof TypeShape.Array f)
            return narrower(f.component(), w.component(), budget);
        if (!(wide instanceof Parameterized w)) return false;
        TypeShape projected = project(full, b, budget);
        if (!(projected instanceof Parameterized p) || !complete(p)) return false;
        if (!Objects.equals(p.owner(), w.owner())) return false;
        for (int i = 0; i < p.arguments().size(); i++) {
            TypeShape actual = p.arguments().get(i), expected = w.arguments().get(i);
            if (expected instanceof Wildcard wildcard) {
                for (var upper : wildcard.upperBounds()) if (!narrower(actual, upper, budget)) return false;
                for (var lower : wildcard.lowerBounds()) if (!complete(lower) || !narrower(lower, actual, budget)) return false;
            } else if (!actual.equals(expected)) return false; // invariant, including nested parameterized types
        }
        return true;
    }
    static TypeShape choose(List<TypeShape> views, boolean result, Budget budget) {
        var candidates = new LinkedHashSet<TypeShape>();
        for (var view : views) {
            budget.inspect(view, 1);
            if (complete(view)) candidates.add(view);
        }
        var winners = new ArrayList<TypeShape>();
        for (var full : candidates) {
            boolean ok = true;
            for (var other : views) {
                budget.inspect(full, 1);
                budget.inspect(other, 1);
                if (!(result ? narrower(full, other, budget) : full.equals(other) || rawAlias(full, other))) {
                    ok = false; break;
                }
            }
            if (ok) winners.add(full);
        }
        if (winners.size() != 1) throw new Unsupported(result ? "return" : "parameter");
        return winners.getFirst();
    }
    record Roots(List<TypeShape> args, TypeShape result) {
        Roots { args = List.copyOf(args); }
    }
    static Roots merge(ServiceMethod method, Budget budget) {
        var views = method.views();
        var args = new ArrayList<TypeShape>();
        for (int i = 0; i < views.getFirst().parameterTypes().size(); i++) {
            final int slot = i;
            args.add(choose(views.stream().map(v -> v.parameterTypes().get(slot)).toList(), false, budget));
        }
        var result = choose(views.stream().map(ServiceMethod.DeclarationView::returnType).toList(), true, budget);
        for (var v : views) {
            for (int i = 0; i < args.size(); i++)
                if (!v.descriptor().parameterTypes().get(i).isAssignableFrom(erasure(args.get(i))))
                    throw new Unsupported("erased-parameter");
            if (!v.descriptor().returnType().isAssignableFrom(erasure(result))) throw new Unsupported("erased-return");
        }
        return new Roots(args, result);
    }
    record Plan(Roots roots, Map<TypeShape, Access> beans) {}
    sealed interface Entry {}
    record Ready(Plan plan) implements Entry {}
    record Unavailable(String reason) implements Entry {}
    record Side(MethodCatalog catalog, Map<ServiceMethod, Entry> entries) {
        Entry local(Method method) { return entries.get(catalog.resolveLocal(method).orElseThrow()); }
        Entry remote(MethodSignature key) { return entries.get(catalog.find(key).orElseThrow()); }
    }
    // Only fixture types; reuse V2-02 access discovery. Separate logical merge and DTO budgets in this probe.
    static final Set<Class<?>> LEAVES = Set.of(String.class, Long.class, Integer.class, int.class);
    static final Set<Class<?>> BEANS = Set.of(Cell.class, Batch.class, Broken.class);
    static void closure(Roots roots, Map<TypeShape, Access> completed, Budget budget,
                        InheritanceProbe.Budget beanBudget, boolean injected) throws Exception {
        var pending = new ArrayDeque<>(roots.args());
        if (!roots.result().equals(new Named(void.class))) pending.add(roots.result());
        var visited = new HashSet<TypeShape>();
        var staged = new HashMap<TypeShape, Access>();
        while (!pending.isEmpty()) {
            var t = pending.removeFirst();
            budget.inspect(t, 1);
            if (!visited.add(t) || completed.containsKey(t)) continue;
            if (t instanceof TypeShape.Array a) pending.add(a.component());
            else if (t instanceof Parameterized p && Set.of(List.class, ArrayList.class).contains(p.rawClass()))
                pending.addAll(p.arguments());
            else if (LEAVES.contains(erasure(t))) continue;
            else if (BEANS.contains(erasure(t)) && complete(t)) {
                Access access = InheritanceProbe.inspect(t, beanBudget, false);
                staged.put(t, access);
                for (var slot : access.slots()) pending.add(slot.type());
            } else throw new Unsupported("type");
        }
        if (injected) throw new IllegalStateException("injected internal failure");
        completed.putAll(staged);
    }
    static Side prepare(Class<?> api, int work, boolean injected) throws Exception {
        return prepare(api, new Budget(work), new InheritanceProbe.Budget(64, 65536), injected);
    }
    static Side prepare(Class<?> api, Budget budget, InheritanceProbe.Budget beanBudget,
                        boolean injected) throws Exception {
        var catalog = MethodCatalog.inspect(api);
        var completed = new HashMap<TypeShape, Access>();
        var entries = new HashMap<ServiceMethod, Entry>();
        var roots = new HashMap<ServiceMethod, Roots>();
        var ordered = catalog.entries().values().stream()
                .sorted(Comparator.comparing(m -> m.signature().toString())).toList();
        for (var method : ordered) {
            try {
                Roots r = merge(method, budget);
                closure(r, completed, budget, beanBudget, injected && !roots.isEmpty());
                roots.put(method, r);
            } catch (Unsupported failure) {
                entries.put(method, new Unavailable(failure.getMessage()));
            }
        }
        if (roots.isEmpty()) throw new Unsupported("no-ready-method");
        var beans = Map.copyOf(completed);
        roots.forEach((method, r) -> entries.put(method, new Ready(new Plan(r, beans))));
        return new Side(catalog, Map.copyOf(entries));
    }
    static ServiceMethod method(MethodCatalog catalog, String name) {
        return catalog.entries().values().stream().filter(m -> m.signature().methodName().equals(name)).findFirst().orElseThrow();
    }
    static Roots roots(Class<?> api, String name) {
        return merge(method(MethodCatalog.inspect(api), name), new Budget(65536));
    }
    static void rejectMerge(Class<?> api, String name) {
        try { roots(api, name); throw new AssertionError("unexpected merge " + api); }
        catch (Unsupported expected) { System.out.println(api.getSimpleName() + " rejected " + expected.getMessage()); }
    }
    static void declarations() throws Exception {
        check(roots(RawFirst.class, "echo").equals(roots(TypedFirst.class, "echo")), "parent order");
        check(roots(RawFirst.class, "echo").args().getFirst() instanceof Parameterized, "typed parameter");
        var split = method(MethodCatalog.inspect(Split.class),"split");
        Roots combined = merge(split,new Budget(1000));
        check(split.views().size() == 2 && split.views().stream().noneMatch(v ->
                complete(v.parameterTypes().getFirst()) && complete(v.returnType())), "no complete whole view");
        check(combined.args().getFirst() instanceof Parameterized && erasure(combined.result()) == ArrayList.class,
                "independent slots with actual complete declarations");
        rejectMerge(RawOverride.class, "echo");
        rejectMerge(Unchecked.class, "unchecked");
        rejectMerge(MethodVar.class, "variable");
        check(roots(BeanBoth.class, "rawBean").args().getFirst() instanceof Parameterized, "raw DTO alias");
        check(roots(ArrayBoth.class, "rawArray").args().getFirst() instanceof TypeShape.Array, "raw array alias");
        for (String name : List.of("upper","lower","collection","object","number","array","bean","any")) {
            Roots a = roots(WideFirst.class, name), b = roots(NarrowFirst.class, name);
            check(a.equals(b), "return order " + name);
            System.out.println("return " + name + " -> " + a.result());
        }
        check(roots(LowerBoth.class, "lower").result() instanceof Parameterized, "lower bound");
        var leaf = new Named(Long.class);
        var wrong = new Parameterized(List.class, null, List.of(new Named(String.class)));
        var good = new Parameterized(ArrayList.class, null, List.of(leaf));
        check(!narrower(good, wrong, new Budget(1000)), "erasure insufficient");
        var nested = new Parameterized(List.class, null, List.of(good));
        var wide = new Parameterized(List.class, null, List.of(new Parameterized(List.class, null, List.of(leaf))));
        check(!narrower(nested, wide, new Budget(1000)), "nested invariance");
        var bridge = MethodCatalog.inspect(Bridge.class);
        Method alias = Arrays.stream(Bridge.class.getDeclaredMethods()).filter(Method::isBridge).findFirst().orElseThrow();
        var target = bridge.resolveLocal(alias).orElseThrow();
        check(target == bridge.resolveLocal(Generic.class.getMethod("bridge", Object.class)).orElseThrow(), "ancestor alias");
        check(bridge.find(MethodSignature.from(alias)).isEmpty() && bridge.find(target.signature()).orElseThrow() == target, "wire key");
        check(merge(target,new Budget(1000)).args().equals(List.of(new Named(String.class))), "bridge plan");
        var distinct = MethodCatalog.inspect(DifferentKeys.class);
        check(distinct.entries().size() == 2, "real overload keys");
        var distinctRoots = distinct.entries().values().stream().map(m -> merge(m, new Budget(1000))).toList();
        check(distinctRoots.getFirst().equals(distinctRoots.getLast()), "same context but distinct keys");
        var bounded = MethodCatalog.inspect(BoundString.class);
        var origin = bounded.resolveLocal(Generic.class.getMethod("bridge", Object.class)).orElseThrow();
        var boundedKey = MethodSignature.from(Bounded.class.getMethod("bridge", CharSequence.class));
        var stringKey = MethodSignature.from(Bounded.class.getMethod("bridge", String.class));
        check(origin == bounded.find(boundedKey).orElseThrow() && origin != bounded.find(stringKey).orElseThrow(), "inherited bridge");
        check(merge(origin,new Budget(1000)).equals(merge(bounded.find(stringKey).orElseThrow(),new Budget(1000))), "bridge root equality");
        var testMethod = method(MethodCatalog.inspect(WideFirst.class), "bean");
        var counted = new Budget(65536);
        merge(testMethod, counted);
        int work = 65536 - counted.left;
        merge(testMethod, new Budget(work));
        try { merge(testMethod, new Budget(work-1)); throw new AssertionError("merge quota"); }
        catch (Exhausted expected) {}
        System.out.println("projection exact work=" + work + ", one less rejected");
        System.out.println("declarations, projection, bridge and distinct keys passed");
    }
    static final class Echo implements RawFirst {
        int calls;
        public List<Long> echo(List input) { calls++; return new ArrayList<Long>(input); }
    }
    static void aliasesAndBinding() throws Throwable {
        for (Class<?> api : List.of(RawFirst.class, TypedFirst.class)) {
            var client = prepare(api, 65536, false);
            var server = prepare(api, 65536, false);
            var raw = client.local(Raw.class.getMethod("echo", List.class));
            check(raw == client.local(Typed.class.getMethod("echo", List.class)), "one entry for two local views");
            var target = new Echo();
            // A synthetic proxy for this single-key experiment; no actual transport.
            var proxy = Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[]{api}, (p,m,args) -> {
                var cm = client.catalog().resolveLocal(m).orElseThrow();
                Plan local = ((Ready) client.entries().get(cm)).plan();
                var rm = server.catalog().find(cm.signature()).orElseThrow();
                Plan remote = ((Ready) server.entries().get(rm)).plan();
                var cp = new CatalogProbe.Plan(local.roots().args().getFirst(), local.roots().result(), local.beans());
                var sp = new CatalogProbe.Plan(remote.roots().args().getFirst(), remote.roots().result(), remote.beans());
                var limits = new CatalogProbe.Limits(5, 4, 16);
                String request = CatalogProbe.save(cp, true, args[0], limits);
                Object received = CatalogProbe.load(sp, true, request, limits);
                // Invoke the fixture's interface view, which is valid for both parent orders.
                Object returned = Raw.class.getMethod("echo",List.class).invoke(target, received);
                return CatalogProbe.load(cp, false, CatalogProbe.save(sp,false,returned,limits), limits);
            });
            check(((Raw)proxy).echo(List.of(42L)).equals(List.of(42L)), "raw call");
            check(((Typed)proxy).echo(List.of(43L)).equals(List.of(43L)), "typed call");
            try { ((Raw)proxy).echo(List.of("wrong")); throw new AssertionError("raw bypass"); }
            catch (UndeclaredThrowableException expected) {
                check(expected.getUndeclaredThrowable() instanceof java.io.IOException
                        && expected.getUndeclaredThrowable().getMessage().equals("wrong leaf")
                        && target.calls == 2, "invalid does not invoke");
            }
            check(target.calls == 2, "exact target calls");
        }
        var side = prepare(WideFirst.class, 65536, false);
        check(side.entries().get(method(side.catalog(),"lower")) instanceof Unavailable, "complete but unsupported leaf");
        check(side.entries().get(method(side.catalog(),"upper")) instanceof Ready, "wildcard constraint");
        check(side.entries().get(method(side.catalog(),"collection")) instanceof Ready, "wide collection constraint");
        var custom = prepare(CustomBoth.class,65536,false);
        check(custom.entries().get(method(custom.catalog(),"custom")) instanceof Unavailable,
                "must not fall back from unsupported narrow type to supported wide type");
        var bean = ((Ready)side.entries().get(method(side.catalog(),"bean"))).plan();
        var plan = new CatalogProbe.Plan(bean.roots().result(), bean.roots().result(), bean.beans());
        Object value = CatalogProbe.load(plan,false,CatalogProbe.RESULT,CatalogProbe.EXACT);
        CatalogProbe.verify(value,42);
        check(CatalogProbe.save(plan,false,value,CatalogProbe.EXACT).contains("\"version\":\"v1\""), "narrow property retained");
        System.out.println("two proxy parent orders, raw wrong-element rejection, covariant DTO field retention passed");
    }
    static void transactions() throws Throwable {
        var client = prepare(Mixed.class, 65536, false);
        var server = prepare(Mixed.class, 65536, false);
        check(client.entries().size() == 8 && client.entries().values().stream().filter(Ready.class::isInstance).count() == 6, "mixed");
        Plan batch = ((Ready) client.local(Mixed.class.getMethod("batch", Batch.class))).plan();
        Plan cell = ((Ready) client.local(Mixed.class.getMethod("cell"))).plan();
        check(batch.beans() == cell.beans() && batch.beans().size() == 3, "shared closure");
        check(client.catalog().resolveLocal(Mixed.class.getMethod("ignored")).isEmpty(), "default");
        Plan count = ((Ready) client.local(Mixed.class.getMethod("count", int.class, Integer.class))).plan();
        check(count.roots().args().equals(List.of(new Named(int.class),new Named(Integer.class)))
                && count.roots().result().equals(new Named(int.class)), "primitive and argument order");
        Plan done = ((Ready) client.local(Mixed.class.getMethod("done"))).plan();
        check(done.roots().args().isEmpty() && done.roots().result().equals(new Named(void.class)), "void plan");
        Plan spread = ((Ready) client.local(Mixed.class.getMethod("spread",String[].class))).plan();
        check(spread.roots().args().equals(List.of(new TypeShape.Array(new Named(String.class))))
                && spread.roots().result().equals(spread.roots().args().getFirst()), "varargs is one array slot");
        check(client.local(Mixed.class.getMethod("bad", Cell.class)) instanceof Unavailable, "bad result");
        check(server.remote(MethodSignature.from(Mixed.class.getMethod("unsupported"))) instanceof Unavailable, "wire unsupported");
        try { prepare(RawOnly.class, 65536, false); throw new AssertionError("all unsupported"); }
        catch (Unsupported u) { check(u.getMessage().equals("no-ready-method"), "all unsupported"); }
        try { prepare(Mixed.class, 4, false); throw new AssertionError("budget"); }
        catch (Exhausted expected) {}
        try { prepare(Mixed.class, 65536, true); throw new AssertionError("internal"); }
        catch (IllegalStateException expected) {}
        // Bad closure after a supported DTO root must leave the successful index untouched.
        var staged = new HashMap<TypeShape, Access>();
        try {
            closure(roots(Mixed.class,"bad"), staged,
                    new Budget(1000), new InheritanceProbe.Budget(64,1000), false);
            throw new AssertionError("bad root");
        } catch (Unsupported expected) { check(staged.isEmpty(), "no partial bean"); }
        Plan remote = ((Ready) server.remote(MethodSignature.from(Mixed.class.getMethod("batch", Batch.class)))).plan();
        check(batch.roots().equals(remote.roots()) && batch.beans() != remote.beans(), "independent sides");
        var cp = new CatalogProbe.Plan(batch.roots().args().getFirst(), batch.roots().result(), batch.beans());
        var sp = new CatalogProbe.Plan(remote.roots().args().getFirst(), remote.roots().result(), remote.beans());
        String wire = CatalogProbe.REQUEST;
        var value = CatalogProbe.load(sp, true, wire, CatalogProbe.EXACT);
        Object result = CatalogProbe.load(cp, false, CatalogProbe.save(sp, false, value, CatalogProbe.EXACT), CatalogProbe.EXACT);
        CatalogProbe.verify(result, 42);
        check(client.entries().get(method(server.catalog(),"batch")) == null, "catalog identity");
        var pool = Executors.newFixedThreadPool(4);
        try {
            var jobs = new ArrayList<Callable<Void>>();
            for (int i=0;i<400;i++) jobs.add(() -> {
                check(client.local(Mixed.class.getMethod("batch",Batch.class)) instanceof Ready, "concurrent local");
                check(server.remote(MethodSignature.from(Mixed.class.getMethod("unsupported"))) instanceof Unavailable, "concurrent unsupported");
                return null;
            });
            for (var job : pool.invokeAll(jobs)) job.get();
        } finally { pool.shutdownNow(); }
        System.out.println("mixed 6 ready / 2 unsupported, rollback, independent JSON roundtrip, 400 concurrent lookups passed");
    }
    public static void main(String[] args) throws Throwable {
        declarations();
        aliasesAndBinding();
        transactions();
    }
}
