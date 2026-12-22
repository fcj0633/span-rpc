package edu.swu.fcj.spanrpc.codec;

import edu.swu.fcj.spanrpc.model.*;
import edu.swu.fcj.spanrpc.model.TypeShape.*;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

@SuppressWarnings("rawtypes")
public class PlanPreparerTest {
    static Map<ServiceMethod, PlanEntry> prepare(MethodCatalog catalog) {
        return new PlanPreparer().prepare(catalog, PrepareLimits.defaults(), StructureLimits.defaults());
    }

    static ServiceMethod method(MethodCatalog catalog, String name) {
        return catalog.entries().values().stream().filter(m -> m.signature().methodName().equals(name)).findFirst().orElseThrow();
    }

    static MethodPlan ready(Map<ServiceMethod, PlanEntry> entries, MethodCatalog catalog, String name) {
        return assertInstanceOf(PlanEntry.Ready.class, entries.get(method(catalog, name))).plan();
    }

    static PlanFailure failure(Class<?> type, PrepareLimits limits) {
        return assertThrows(PlanFailure.class, () -> new PlanPreparer().prepare(MethodCatalog.inspect(type), limits,
                StructureLimits.defaults()));
    }

    public interface Raw { ArrayList<Long> split(List input); }
    public interface Typed { List split(List<Long> input); }
    public interface Split extends Raw, Typed {}
    public interface Reversed extends Typed, Raw {}
    public interface RawOverride extends Typed { List split(List input); }
    public interface RawBean { Cell echo(Cell input); List[] array(List[] input); }
    public interface TypedBean { Cell<Long> echo(Cell<Long> input); List<Long>[] array(List<Long>[] input); }
    public interface Both extends RawBean, TypedBean {}

    @Test
    void mergesEachSlotIndependentlyAndPreservesRawAliases() {
        var list = new Parameterized(List.class, null, List.of(new Named(Long.class)));
        for (Class<?> root : List.of(Split.class, Reversed.class)) {
            var catalog = MethodCatalog.inspect(root);
            var plan = ready(prepare(catalog), catalog, "split");
            assertEquals(List.of(list), plan.arguments());
            assertEquals(new Parameterized(ArrayList.class, null, List.of(new Named(Long.class))), plan.result());
        }
        assertEquals(PlanFailure.Reason.NO_READY, failure(RawOverride.class, PrepareLimits.defaults()).reason());
        var catalog = MethodCatalog.inspect(Both.class);
        var entries = prepare(catalog);
        var bean = ready(entries, catalog, "echo");
        assertEquals(bean.result(), bean.arguments().getFirst());
        assertNotNull(bean.beans().find(bean.result()));
        assertEquals(new TypeShape.Array(list), ready(entries, catalog, "array").result());
    }

    public static class Cell<T> {
        private T data;
        public T getData() { return data; }
        public void setData(T data) { this.data = data; }
    }
    public static class Batch<T> extends Cell<List<T[]>> {
        public int getVersion() { return 1; }
        public void setVersion(int value) {}
    }
    public static class RawCell extends Cell {}
    public interface Wide {
        List<? extends Number> upper();
        List<? super Long> lower();
        Collection<Long> collection();
        Object object();
        Number number();
        Cell<List<Long[]>> bean();
        Cell<List<Long[]>>[] array();
        Cell<Long> unchecked();
        List<Long> custom();
    }
    public interface Narrow {
        ArrayList<Long> upper();
        List<Long> lower();
        ArrayList<Long> collection();
        String object();
        Long number();
        Batch<Long> bean();
        Batch<Long>[] array();
        RawCell unchecked();
        LinkedList<Long> custom();
    }
    public interface WideFirst extends Wide, Narrow {}
    public interface NarrowFirst extends Narrow, Wide {}

    @Test
    void selectsActualNarrowReturnWithGenericProjectionAndRejectsUncheckedOrUnsupportedNarrow() {
        var a = MethodCatalog.inspect(WideFirst.class);
        var b = MethodCatalog.inspect(NarrowFirst.class);
        var first = prepare(a);
        var second = prepare(b);
        for (String name : List.of("upper", "lower", "collection", "object", "number", "bean", "array")) {
            assertEquals(ready(first, a, name).result(), ready(second, b, name).result(), name);
        }
        var bean = ready(first, a, "bean");
        assertEquals(List.of("data", "version"), bean.beans().find(bean.result()).properties().stream().map(PropertySlot::name).toList());
        for (String name : List.of("unchecked", "custom")) {
            assertInstanceOf(PlanEntry.Unsupported.class, first.get(method(a, name)));
        }
        var budget = new PrepareBudget(PrepareLimits.defaults());
        var resolver = new ShapeResolver(budget);
        var source = new Parameterized(ArrayList.class, null, List.of(new Named(Long.class)));
        assertFalse(resolver.narrower(source, new Parameterized(List.class, null, List.of(new Named(String.class))), false));
        var nested = new Parameterized(List.class, null, List.of(source));
        var constraint = new Parameterized(List.class, null, List.of(new Parameterized(List.class, null, List.of(new Named(Long.class)))));
        assertFalse(resolver.narrower(nested, constraint, false));
    }

    public interface Parent<T> { T echo(T value); }
    public interface Bridge extends Parent<String> { String echo(String value); }
    public interface Independent { String echo(String value); }
    public interface Distinct extends Parent<String>, Independent {}
    public interface Bounded<T extends CharSequence> extends Parent<T> {
        @Override T echo(T value);
        String echo(String value);
    }
    public interface Bound extends Bounded<String> {}

    @Test
    void usesRealCatalogIdentityForBridgeAndDistinctKeys() throws Exception {
        var catalog = MethodCatalog.inspect(Bridge.class);
        var entries = prepare(catalog);
        Method bridge = Arrays.stream(Bridge.class.getDeclaredMethods()).filter(Method::isBridge).findFirst().orElseThrow();
        ServiceMethod target = catalog.resolveLocal(bridge).orElseThrow();
        assertSame(entries.get(target), entries.get(catalog.resolveLocal(Parent.class.getMethod("echo", Object.class)).orElseThrow()));
        assertTrue(catalog.find(MethodSignature.from(bridge)).isEmpty());
        var other = MethodCatalog.inspect(Bridge.class);
        assertNull(entries.get(method(other, "echo")));
        for (Class<?> root : List.of(Distinct.class, Bound.class)) {
            var separate = MethodCatalog.inspect(root);
            var plans = prepare(separate);
            assertEquals(2, plans.size());
            var values = plans.values().stream().map(e -> assertInstanceOf(PlanEntry.Ready.class, e).plan()).toList();
            assertEquals(values.get(0).arguments(), values.get(1).arguments());
            assertNotSame(values.get(0), values.get(1));
        }
    }

    public static class Orphan {
        public String getText() { return ""; }
        public void setText(String value) {}
    }
    public static class Broken {
        public Orphan getA() { return null; }
        public void setA(Orphan value) {}
        public Object getZ() { return null; }
        public void setZ(Object value) {}
    }
    public interface Mixed {
        Broken aBad(Cell<String> value);
        Cell<Long> bGood(Cell<Long> value);
        Cell<Long> cShared();
        int count(int value, Integer boxed);
        void done();
        String[] spread(String... args);
        List raw();
        default String ignored() { throw new AssertionError(); }
    }

    @Test
    void freezesOneIndexAndDiscardsFailedMethodClosureThenAllowsConcurrentReads() throws Exception {
        var catalog = MethodCatalog.inspect(Mixed.class);
        var entries = prepare(catalog);
        var good = ready(entries, catalog, "bGood");
        assertSame(good.beans(), ready(entries, catalog, "cShared").beans());
        assertSame(good.beans(), ready(entries, catalog, "done").beans());
        assertEquals(new Named(void.class), ready(entries, catalog, "done").result());
        assertEquals(List.of(new Named(int.class), new Named(Integer.class)), ready(entries, catalog, "count").arguments());
        assertEquals(List.of(new TypeShape.Array(new Named(String.class))), ready(entries, catalog, "spread").arguments());
        assertInstanceOf(PlanEntry.Unsupported.class, entries.get(method(catalog, "aBad")));
        assertInstanceOf(PlanEntry.Unsupported.class, entries.get(method(catalog, "raw")));
        assertNull(good.beans().find(new Named(Broken.class)));
        assertNull(good.beans().find(new Named(Orphan.class)));
        assertNull(good.beans().find(new Parameterized(Cell.class, new Named(PlanPreparerTest.class), List.of(new Named(String.class)))));
        assertThrows(UnsupportedOperationException.class, entries::clear);
        assertThrows(UnsupportedOperationException.class, good.arguments()::clear);
        assertThrows(UnsupportedOperationException.class, good.beans().find(good.result()).properties()::clear);
        var separate = prepare(catalog);
        assertNotSame(good.beans(), ready(separate, catalog, "bGood").beans());
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int i = 0; i < 400; i++) tasks.add(() -> good.beans().find(good.result()).beanClass() == Cell.class
                    && entries.get(method(catalog, "raw")) instanceof PlanEntry.Unsupported);
            for (var result : pool.invokeAll(tasks, 10, TimeUnit.SECONDS)) assertTrue(result.get());
        }
    }

    enum Sample { A }
    public interface Scalars {
        boolean bool(boolean v, Boolean boxed);
        byte b(byte v, Byte boxed);
        short s(short v, Short boxed);
        int i(int v, Integer boxed);
        long l(long v, Long boxed);
        float f(float v, Float boxed);
        double d(double v, Double boxed);
        char c(char v, Character boxed);
        String text(String v);
        Sample en(Sample value);
        byte[] bytes(byte[] v);
        int[][] ints(int[][] v);
        List<String> list(ArrayList<Integer> v);
        Set<Long> set(HashSet<Integer> v, LinkedHashSet<Long> other);
        Map<String, String> map(HashMap<String, Integer> v, LinkedHashMap<String, String> other);
        <T> T variable();
        Void boxedVoid();
        Map<Integer, String> wrongMap();
        List<?> wild();
    }

    @Test
    void supportsOnlyTheApprovedTypeMatrix() {
        var catalog = MethodCatalog.inspect(Scalars.class);
        var entries = prepare(catalog);
        for (String name : List.of("bool","b","s","i","l","f","d","c","text","en","bytes","ints","list","set","map")) {
            ready(entries, catalog, name);
        }
        for (String name : List.of("variable","boxedVoid","wrongMap","wild")) {
            assertInstanceOf(PlanEntry.Unsupported.class, entries.get(method(catalog, name)));
        }
    }

    @Test
    void exactCumulativeBudgetIncludesFailedMethodsAndFreeze() {
        for (Class<?> api : List.of(Mixed.class, WideFirst.class, BeanPreparationTest.Api.class)) {
            var catalog = MethodCatalog.inspect(api);
            var limits = PrepareLimits.defaults();
            var measured = new PrepareBudget(limits);
            var preparer = new PlanPreparer();
            preparer.prepare(catalog, measured, StructureLimits.defaults());
            long used = limits.maxWork() - measured.remainingWork();
            var exact = new PrepareBudget(new PrepareLimits(64, 4096, 256, used));
            preparer.prepare(catalog, exact, StructureLimits.defaults());
            assertEquals(0, exact.remainingWork());
            var error = assertThrows(PlanFailure.class, () -> preparer.prepare(catalog,
                    new PrepareLimits(64, 4096, 256, used - 1), StructureLimits.defaults()));
            assertEquals(PlanFailure.Reason.PREPARE_LIMIT, error.reason());
            assertEquals("Preparation work limit exceeded", error.getMessage());
            assertEquals(catalog.entries().size(), prepare(catalog).size());
            System.out.printf("SER-01 %s cumulative work=%d%n", api.getSimpleName(), used);
        }
    }
}
