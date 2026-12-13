package edu.swu.fcj.spanrpc.model;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class MethodCatalogTest {
    interface Parent {
        void read(String id);
        void blocked();
    }

    interface Child extends Parent {
        void read(long id);
        boolean equals(Object other);
        boolean equals(String name);
        int hashCode();
        String toString();

        @Override
        default void blocked() {}
        static void utility() {}
        private void helper() {}
    }

    interface NoBusiness {
        String toString();
        default void ping() {}
    }

    interface Foreign {
        void read(String id);
    }

    @Test
    void usesEffectiveMembersAndChecksFullLocalMethodIdentity() throws NoSuchMethodException {
        MethodCatalog catalog = MethodCatalog.inspect(Child.class);
        Method inherited = Parent.class.getMethod("read", String.class);
        assertEquals(ServiceIdentity.of(Child.class), catalog.identity());
        assertEquals(Set.of(MethodSignature.from(inherited),
                MethodSignature.from(Child.class.getMethod("read", long.class)),
                MethodSignature.from(Child.class.getMethod("equals", String.class))), catalog.entries().keySet());
        assertSame(catalog.find(MethodSignature.from(inherited)).orElseThrow(),
                catalog.resolveLocal(Child.class.getMethod("read", String.class)).orElseThrow());

        for (Method excluded : List.of(Parent.class.getMethod("blocked"), Child.class.getMethod("blocked"),
                Child.class.getMethod("equals", Object.class), Child.class.getMethod("utility"),
                Child.class.getDeclaredMethod("helper"), Foreign.class.getMethod("read", String.class))) {
            assertTrue(catalog.resolveLocal(excluded).isEmpty(), excluded.getName());
        }
        assertTrue(catalog.find(new MethodSignature("blocked", List.of())).isEmpty());
    }

    @Test
    void rejectsInvalidInputAndEmptyCatalogs() {
        assertThrows(IllegalArgumentException.class, () -> MethodCatalog.inspect(null));
        assertThrows(IllegalArgumentException.class, () -> MethodCatalog.inspect(String.class));
        assertThrows(IllegalArgumentException.class, () -> MethodCatalog.inspect(NoBusiness.class));
        MethodCatalog catalog = MethodCatalog.inspect(Child.class);
        assertThrows(IllegalArgumentException.class, () -> catalog.find(null));
        assertThrows(IllegalArgumentException.class, () -> catalog.resolveLocal(null));
    }

    interface Wide { Number number(); }
    interface Narrow { Integer number(); }
    interface Both extends Wide, Narrow {}
    interface Reversed extends Narrow, Wide {}

    @Test
    void mergesCovariantReturnsAndOrdersAllViewsIndependentlyOfTheParentOrder() throws NoSuchMethodException {
        for (Class<?> root : List.of(Both.class, Reversed.class)) {
            MethodCatalog catalog = MethodCatalog.inspect(root);
            ServiceMethod entry = catalog.resolveLocal(Wide.class.getMethod("number")).orElseThrow();
            assertEquals(1, catalog.entries().size());
            assertSame(entry, catalog.resolveLocal(Narrow.class.getMethod("number")).orElseThrow());
            assertEquals(Integer.class, entry.canonicalView().descriptor().returnType());
            assertEquals(List.of(Narrow.class, Wide.class),
                    entry.views().stream().map(v -> v.descriptor().declaringInterface()).toList());
            assertEquals(Narrow.class.getMethod("number"), entry.newInvocationMethod());
        }
    }

    interface GenericResults<T> {
        T[] array();
        T scalar();
    }
    interface SpecificResults {
        CharSequence[] array();
        String scalar();
    }
    interface Results extends GenericResults<String>, SpecificResults {}

    @Test
    void selectsByContextualReturnBeforeUsingOriginalReturnAsATieBreaker() throws NoSuchMethodException {
        MethodCatalog catalog = MethodCatalog.inspect(Results.class);
        Method array = GenericResults.class.getMethod("array");
        Method scalar = SpecificResults.class.getMethod("scalar");
        assertEquals(array, catalog.resolveLocal(array).orElseThrow().newInvocationMethod());
        assertEquals(scalar, catalog.resolveLocal(scalar).orElseThrow().newInvocationMethod());
    }

    @SuppressWarnings("rawtypes")
    interface Raw { void accept(List values); }
    interface Typed { void accept(List<String> values); }
    interface Combined extends Raw, Typed {}

    @Test
    void prefersCompleteTypesAndFreezesCatalogAndDeclarationViews() throws NoSuchMethodException {
        MethodCatalog catalog = MethodCatalog.inspect(Combined.class);
        MethodCatalog copy = MethodCatalog.inspect(Combined.class);
        assertEquals(catalog.identity(), copy.identity());
        assertEquals(catalog.entries().keySet(), copy.entries().keySet());
        ServiceMethod entry = catalog.resolveLocal(Raw.class.getMethod("accept", List.class)).orElseThrow();
        assertEquals(2, entry.views().size());
        assertEquals(Typed.class, entry.canonicalView().descriptor().declaringInterface());
        assertThrows(UnsupportedOperationException.class, () -> catalog.entries().clear());
        assertThrows(UnsupportedOperationException.class, () -> entry.views().clear());

        var view = entry.canonicalView();
        var input = new ArrayList<>(view.parameterTypes());
        var rebuilt = new ServiceMethod.DeclarationView(view.descriptor(), input, view.returnType());
        input.clear();
        assertEquals(view, rebuilt);
        assertThrows(UnsupportedOperationException.class, () -> rebuilt.parameterTypes().clear());
        assertThrows(IllegalArgumentException.class,
                () -> new ServiceMethod.DeclarationView(view.descriptor(), List.of(), view.returnType()));
    }

    interface Generic<T> { void put(T value); }
    interface Concrete { void put(String value); }
    interface Merged extends Generic<String>, Concrete {}
    interface Overloaded<T> {
        void put(T value);
        void put(String value);
    }
    interface Specialized extends Overloaded<String> {}

    @Test
    void keepsDistinctErasedKeysWhenResolvedParametersCoincide() throws NoSuchMethodException {
        for (Class<?> root : List.of(Merged.class, Specialized.class)) {
            MethodCatalog catalog = MethodCatalog.inspect(root);
            ServiceMethod erased = catalog.resolveLocal(root.getMethod("put", Object.class)).orElseThrow();
            ServiceMethod concrete = catalog.resolveLocal(root.getMethod("put", String.class)).orElseThrow();
            assertEquals(2, catalog.entries().size());
            assertEquals(erased.canonicalView().parameterTypes(), concrete.canonicalView().parameterTypes());
            assertNotEquals(erased.signature(), concrete.signature());
            assertSame(erased, catalog.find(erased.signature()).orElseThrow());
            assertSame(concrete, catalog.find(concrete.signature()).orElseThrow());
        }
    }
}
