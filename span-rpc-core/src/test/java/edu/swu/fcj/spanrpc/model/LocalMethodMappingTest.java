package edu.swu.fcj.spanrpc.model;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LocalMethodMappingTest {
    interface Sink<T> { void set(T value); }
    interface Specialized extends Sink<String> {
        @Override void set(String value);
        void set(Integer value);
    }

    @Test
    void normalizesActualProxyBridgeWithoutAddingAWireAliasOrGuessingByValue() throws NoSuchMethodException {
        MethodCatalog catalog = MethodCatalog.inspect(Specialized.class);
        List<Method> seen = new ArrayList<>();
        Specialized proxy = (Specialized) Proxy.newProxyInstance(Specialized.class.getClassLoader(),
                new Class<?>[]{Specialized.class}, (ignored, method, args) -> {
                    seen.add(method);
                    return null;
                });
        Sink<String> parent = proxy;
        parent.set(null);
        proxy.set((String) null);
        proxy.set((Integer) null);

        Method bridge = seen.getFirst();
        assertTrue(bridge.isBridge() && bridge.isDefault());
        ServiceMethod stringEntry = catalog.resolveLocal(bridge).orElseThrow();
        assertSame(stringEntry, catalog.resolveLocal(seen.get(1)).orElseThrow());
        assertSame(stringEntry, catalog.resolveLocal(Sink.class.getMethod("set", Object.class)).orElseThrow());
        assertNotSame(stringEntry, catalog.resolveLocal(seen.get(2)).orElseThrow());
        assertEquals(Specialized.class.getMethod("set", String.class), stringEntry.newInvocationMethod());
        assertTrue(catalog.find(MethodSignature.from(bridge)).isEmpty());
        assertEquals(2, catalog.entries().size());
    }

    interface Bounded<T extends CharSequence> extends Sink<T> {
        @Override void set(T value);
        void set(String value);
    }
    interface BoundString extends Bounded<String> {}

    @Test
    void inheritedBridgeKeepsItsOriginalTargetWhenLaterBindingMakesOverloadsLookIdentical()
            throws NoSuchMethodException {
        Method bridge = Bounded.class.getDeclaredMethod("set", Object.class);
        assertTrue(bridge.isBridge());
        MethodCatalog catalog = MethodCatalog.inspect(BoundString.class);
        ServiceMethod entry = catalog.resolveLocal(bridge).orElseThrow();
        assertEquals(Bounded.class.getDeclaredMethod("set", CharSequence.class), entry.newInvocationMethod());
        assertSame(entry, catalog.resolveLocal(Sink.class.getMethod("set", Object.class)).orElseThrow());
        assertNotSame(entry, catalog.resolveLocal(Bounded.class.getMethod("set", String.class)).orElseThrow());
        assertEquals(2, catalog.entries().size());
        assertTrue(catalog.find(MethodSignature.from(bridge)).isEmpty());
    }

    interface DefaultSink extends Sink<String> {
        @Override default void set(String value) {}
        void other();
    }

    @Test
    void blocksDefaultTargetItsBridgeAndTheParentView() throws NoSuchMethodException {
        MethodCatalog catalog = MethodCatalog.inspect(DefaultSink.class);
        Method bridge = DefaultSink.class.getDeclaredMethod("set", Object.class);
        assertTrue(bridge.isBridge());
        for (Method method : List.of(bridge, Sink.class.getMethod("set", Object.class),
                DefaultSink.class.getMethod("set", String.class))) {
            assertTrue(catalog.resolveLocal(method).isEmpty());
            assertTrue(catalog.find(MethodSignature.from(method)).isEmpty());
        }
        assertTrue(catalog.resolveLocal(DefaultSink.class.getMethod("other")).isPresent());
    }

    interface Generic<T> { <U> T convert(U value); }
    interface Renamed extends Generic<String> { @Override <V> String convert(V value); }
    interface Typed<T> { T convert(List<T> values); }
    @SuppressWarnings("rawtypes")
    interface RawOverride extends Typed<String> { @Override String convert(List values); }
    interface Mixed<T> { <U> T convert(T first, U second); }
    interface MixedOverride extends Mixed<String> { @Override <V> String convert(String first, V second); }

    @Test
    void resolvesAllThreeSubsignatureCounterexamplesFromTheReflectionExperiment() throws NoSuchMethodException {
        for (Class<?> root : List.of(Renamed.class, RawOverride.class, MixedOverride.class)) {
            MethodCatalog catalog = MethodCatalog.inspect(root);
            Method bridge = Arrays.stream(root.getDeclaredMethods()).filter(Method::isBridge).findFirst().orElseThrow();
            Method source = root.getInterfaces()[0].getMethod("convert", bridge.getParameterTypes());
            ServiceMethod entry = catalog.resolveLocal(bridge).orElseThrow();
            assertSame(entry, catalog.resolveLocal(source).orElseThrow());
            assertEquals(root, entry.newInvocationMethod().getDeclaringClass());
            assertEquals(String.class, entry.newInvocationMethod().getReturnType());
            assertFalse(entry.newInvocationMethod().isBridge());
            assertEquals(1, catalog.entries().size());
        }
    }

    interface Base<T> { T get(); }
    interface Layer<T extends CharSequence> extends Base<T> { @Override T get(); }
    interface Leaf extends Layer<String> { @Override String get(); }

    @Test
    void mapsMultipleCovariantBridgesAndAncestorsToTheRealLeaf() throws NoSuchMethodException {
        MethodCatalog catalog = MethodCatalog.inspect(Leaf.class);
        ServiceMethod entry = catalog.find(new MethodSignature("get", List.of())).orElseThrow();
        assertEquals(String.class, entry.newInvocationMethod().getReturnType());
        for (Method method : Leaf.class.getMethods()) {
            assertSame(entry, catalog.resolveLocal(method).orElseThrow());
        }
        assertSame(entry, catalog.resolveLocal(Base.class.getMethod("get")).orElseThrow());
        assertSame(entry, catalog.resolveLocal(Layer.class.getMethod("get")).orElseThrow());
    }

    interface Original { String name(); }
    interface OverrideSameKey extends Original { @Override String name(); }
    interface WithDefault { default Number number() { return 0; } }
    interface AbstractAgain extends WithDefault { @Override Integer number(); }

    @Test
    void acceptsOverriddenAbstractAncestorsButNeverMapsAnOrdinaryDefault() throws NoSuchMethodException {
        MethodCatalog catalog = MethodCatalog.inspect(OverrideSameKey.class);
        assertEquals(OverrideSameKey.class.getMethod("name"),
                catalog.resolveLocal(Original.class.getMethod("name")).orElseThrow().newInvocationMethod());

        MethodCatalog reopened = MethodCatalog.inspect(AbstractAgain.class);
        assertTrue(reopened.resolveLocal(WithDefault.class.getMethod("number")).isEmpty());
        assertEquals(Integer.class, reopened.entries().values().iterator().next().newInvocationMethod().getReturnType());
    }
}
