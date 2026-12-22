package edu.swu.fcj.spanrpc.model;

import edu.swu.fcj.spanrpc.server.ServiceDefinition;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DirectoryBudgetTest {
    static class Pair<A, B> {}
    interface Level0<T> { T expand(T value); }
    interface Level1<T> extends Level0<Pair<T, T>> {}
    interface Level2<T> extends Level1<Pair<T, T>> {}
    interface Level3<T> extends Level2<Pair<T, T>> {}
    interface Level4<T> extends Level3<Pair<T, T>> {}
    interface Level5<T> extends Level4<Pair<T, T>> {}
    interface Level6<T> extends Level5<Pair<T, T>> {}
    interface Level7<T> extends Level6<Pair<T, T>> {}
    interface Level8<T> extends Level7<Pair<T, T>> {}
    interface Level9<T> extends Level8<Pair<T, T>> {}
    interface Level10<T> extends Level9<Pair<T, T>> {}
    interface Level11<T> extends Level10<Pair<T, T>> {}
    interface Level12<T> extends Level11<Pair<T, T>> {}
    interface Level13<T> extends Level12<Pair<T, T>> {}
    interface Level14<T> extends Level13<Pair<T, T>> {}
    interface Level15<T> extends Level14<Pair<T, T>> {}
    interface Level16<T> extends Level15<Pair<T, T>> {}
    interface Deep extends Level16<String> {}
    interface Small extends Level3<String> {}

    @Test
    void rejectsQ7LogicalExpansionAndPreservesSmallBinding() {
        for (int i = 0; i < 2; i++) {
            assertWorkFailure(() -> MethodCatalog.inspect(Deep.class));
            var view = MethodCatalog.inspect(Small.class).entries().values().iterator().next().canonicalView();
            TypeShape leaf = new TypeShape.Named(String.class);
            TypeShape owner = new TypeShape.Named(DirectoryBudgetTest.class);
            for (int depth = 0; depth < 3; depth++) {
                leaf = new TypeShape.Parameterized(Pair.class, owner, List.of(leaf, leaf));
            }
            assertEquals(leaf, view.returnType());
            assertEquals(List.of(leaf), view.parameterTypes());
        }
    }

    interface Base { String read(); }
    interface Middle extends Base {}
    interface Leaf extends Middle {}
    interface Nested { List<List<String>> read(); }
    interface Generic<T> { List<T> read(); }
    interface Substituted extends Generic<List<String>> {}

    @Test
    void exactInterfaceAndTypeDepthAreAccepted() {
        for (Class<?> root : List.of(Leaf.class, Nested.class, Substituted.class)) {
            assertEquals(1, MethodCatalog.inspect(root, new DirectoryBudget(3, 10_000)).entries().size());
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> MethodCatalog.inspect(root, new DirectoryBudget(2, 10_000)));
            assertEquals("Directory depth limit exceeded", failure.getMessage());
        }
    }

    interface Left { Number value(); }
    interface Right { Integer value(); }
    interface Many extends Left, Right {
        void a(); void b(); void c(); void d();
        default void local() {}
    }
    interface Bounded<T> { <U extends Comparable<U>> T convert(U value); }
    interface Bridge extends Bounded<String> {
        @Override <V extends Comparable<V>> String convert(V value);
    }
    interface InheritedBridge extends Bridge, Many {}
    interface P1 { void p1(); }
    interface P2 { void p2(); }
    interface P3 { void p3(); }
    interface P4 { void p4(); }
    interface P5 { void p5(); }
    interface P6 { void p6(); }
    interface P7 { void p7(); }
    interface P8 { void p8(); }
    interface Wide extends P1, P2, P3, P4, P5, P6, P7, P8, Many {}

    @Test
    void completePreparationHasExactCumulativeWorkBoundary() {
        for (Class<?> root : List.of(Small.class, Many.class, Wide.class, InheritedBridge.class)) {
            DirectoryBudget measured = new DirectoryBudget(64, 65_536);
            var catalog = MethodCatalog.inspect(root, measured);
            long used = 65_536 - measured.remainingWork();
            System.out.printf("DIR-A03 %s work=%d%n", root.getSimpleName(), used);
            DirectoryBudget exact = new DirectoryBudget(64, used);
            assertEquals(catalog.entries().keySet(), MethodCatalog.inspect(root, exact).entries().keySet());
            assertEquals(0, exact.remainingWork());
            assertWorkFailure(() -> MethodCatalog.inspect(root, new DirectoryBudget(64, used - 1)));
        }
        assertEquals(13, MethodCatalog.inspect(Wide.class).entries().size());
        assertWorkFailure(() -> MethodCatalog.inspect(Wide.class, new DirectoryBudget(64, 30)));
    }

    @Test
    void bridgeOwnerAndSubsignatureCannotResetRootBudget() throws Exception {
        DirectoryBudget budget = new DirectoryBudget(64, 65_536);
        InterfaceTypeResolver.inspect(InheritedBridge.class, budget);
        long afterRoot = budget.remainingWork();
        var owner = InterfaceTypeResolver.inspect(Bridge.class, budget);
        assertTrue(budget.remainingWork() < afterRoot);
        long afterOwner = budget.remainingWork();
        assertTrue(owner.isSubsignature(Bridge.class.getDeclaredMethod("convert", Comparable.class),
                Bounded.class.getDeclaredMethod("convert", Comparable.class)));
        assertTrue(budget.remainingWork() < afterOwner);
        var catalog = MethodCatalog.inspect(InheritedBridge.class);
        assertEquals(Integer.class, catalog.find(new MethodSignature("value", List.of()))
                .orElseThrow().canonicalView().descriptor().returnType());
        assertTrue(catalog.resolveLocal(Many.class.getMethod("local")).isEmpty());
        assertTrue(catalog.resolveLocal(Bounded.class.getMethod("convert", Comparable.class)).isPresent());
    }

    @Test
    void failureDoesNotPublishOrInvokeAndConcurrentPreparationsAreIndependent() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Object target = Proxy.newProxyInstance(Deep.class.getClassLoader(), new Class<?>[]{Deep.class},
                (proxy, method, arguments) -> { calls.incrementAndGet(); return null; });
        assertWorkFailure(() -> ServiceDefinition.prepare(Deep.class, target));
        assertEquals(0, calls.get());
        try (var executor = Executors.newFixedThreadPool(4)) {
            var futures = executor.invokeAll(List.of(
                    () -> { assertWorkFailure(() -> MethodCatalog.inspect(Deep.class)); return true; },
                    () -> ServiceDefinition.prepare(Base.class, (Base) () -> "ok").catalog().entries().size() == 1,
                    () -> MethodCatalog.inspect(Small.class).entries().size() == 1,
                    () -> { assertWorkFailure(() -> MethodCatalog.inspect(Deep.class)); return true; }),
                    10, TimeUnit.SECONDS);
            for (var future : futures) {
                assertEquals(true, future.get());
            }
        }
        assertEquals(0, calls.get());
    }

    private static void assertWorkFailure(org.junit.jupiter.api.function.Executable operation) {
        assertEquals("Directory work limit exceeded",
                assertThrows(IllegalArgumentException.class, operation).getMessage());
    }
}
