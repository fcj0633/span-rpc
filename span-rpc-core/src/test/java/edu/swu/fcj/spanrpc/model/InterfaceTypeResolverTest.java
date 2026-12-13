package edu.swu.fcj.spanrpc.model;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class InterfaceTypeResolverTest {
    static class Outer<T> { class Member<U> {} }
    interface Base<T> {
        T read();
        List<T[]> nested(Map<String, List<T>> input);
        List<? super T[]> bounds(List<? extends T> values);
        Outer<T>.Member<Integer> member();
        <T> T shadow(T value);
        <U extends T> void consume(U[] values);
    }
    interface Middle<X> extends Base<List<X>> {}
    interface Left extends Middle<String> {}
    interface Right extends Base<List<String>> {}
    interface Diamond extends Left, Right {}
    @SuppressWarnings("rawtypes")
    interface Raw extends Base {}

    private static final TypeShape STRING = new TypeShape.Named(String.class);
    private static final TypeShape STRINGS = listOf(STRING);

    private static TypeShape.Parameterized listOf(TypeShape element) {
        return new TypeShape.Parameterized(List.class, null, List.of(element));
    }

    @Test
    void resolvesBothPathsThroughTheDiamondWithoutChangingDescriptors() throws NoSuchMethodException {
        MethodCatalog catalog = MethodCatalog.inspect(Diamond.class);
        Method nested = Base.class.getMethod("nested", Map.class);
        ServiceMethod entry = catalog.resolveLocal(nested).orElseThrow();
        assertEquals(1, entry.views().size());
        var view = entry.canonicalView();
        assertEquals(List.of(new TypeShape.Parameterized(Map.class, null, List.of(STRING, listOf(STRINGS)))),
                view.parameterTypes());
        assertEquals(listOf(new TypeShape.Array(STRINGS)), view.returnType());
        assertEquals(nested.getGenericReturnType(), view.descriptor().genericReturnType());
        assertEquals(List.of(nested.getGenericParameterTypes()), view.descriptor().genericParameterTypes());

        var read = catalog.resolveLocal(Base.class.getMethod("read")).orElseThrow().canonicalView();
        assertEquals(STRINGS, read.returnType());
        assertEquals(Base.class.getTypeParameters()[0], read.descriptor().genericReturnType());
    }

    @Test
    void retainsOwnerBoundsAndUnresolvedVariablesByDeclaration() throws NoSuchMethodException {
        var resolver = InterfaceTypeResolver.inspect(Diamond.class);
        var bounds = resolver.resolve(Base.class.getMethod("bounds", List.class));
        assertEquals(List.of(listOf(new TypeShape.Wildcard(List.of(STRINGS), List.of()))), bounds.parameterTypes());
        assertEquals(listOf(new TypeShape.Wildcard(List.of(new TypeShape.Named(Object.class)),
                List.of(new TypeShape.Array(STRINGS)))), bounds.returnType());
        var owner = new TypeShape.Parameterized(Outer.class, new TypeShape.Named(InterfaceTypeResolverTest.class),
                List.of(STRINGS));
        assertEquals(new TypeShape.Parameterized(Outer.Member.class, owner, List.of(new TypeShape.Named(Integer.class))),
                resolver.resolve(Base.class.getMethod("member")).returnType());

        Method shadow = Base.class.getMethod("shadow", Object.class);
        var methodVariable = new TypeShape.Variable(shadow.getTypeParameters()[0]);
        assertEquals(methodVariable, resolver.resolve(shadow).returnType());
        assertEquals(List.of(methodVariable), resolver.resolveParameters(shadow));
        var unbound = InterfaceTypeResolver.inspect(Raw.class).resolve(Base.class.getMethod("read")).returnType();
        assertEquals(new TypeShape.Variable(Base.class.getTypeParameters()[0]), unbound);
        assertNotEquals(unbound, methodVariable);
        assertThrows(IllegalArgumentException.class, () -> resolver.resolveParameters(Object.class.getMethod("wait")));
    }

    // 独立静态声明只用来比较签名，避免不同的泛型界在测试接口中产生继承冲突。
    interface Original {
        static <X extends Comparable<X> & Runnable> void check(List<X> input) {}
        static void accept(List<String> input) {}
    }
    @SuppressWarnings("rawtypes")
    interface Renamed {
        static <Y extends Comparable<Y> & Runnable> void check(List<Y> input) {}
        static void accept(List input) {}
        static void consume(List[] input) {}
    }
    interface Reordered {
        static <Y extends Runnable & Comparable<Y>> void check(List<Y> input) {}
    }
    interface Signatures extends Diamond, Original, Renamed, Reordered {}

    @Test
    void comparesRecursiveBoundsInOrderAndErasesOnlyInTheOverrideDirection() throws NoSuchMethodException {
        var resolver = InterfaceTypeResolver.inspect(Signatures.class);
        Method generic = Original.class.getDeclaredMethod("check", List.class);
        assertTrue(resolver.isSubsignature(Renamed.class.getDeclaredMethod("check", List.class), generic));
        assertFalse(resolver.isSubsignature(Reordered.class.getDeclaredMethod("check", List.class), generic));
        Method raw = Renamed.class.getDeclaredMethod("accept", List.class);
        Method typed = Original.class.getDeclaredMethod("accept", List.class);
        assertTrue(resolver.isSubsignature(raw, typed));
        assertFalse(resolver.isSubsignature(typed, raw));
        assertTrue(resolver.isSubsignature(Renamed.class.getDeclaredMethod("consume", List[].class),
                Base.class.getMethod("consume", Object[].class)));
    }

    @Test
    void copiesTypeListsAndRejectsInconsistentShapes() {
        List<TypeShape> input = new ArrayList<>(List.of(STRING));
        var type = new TypeShape.Parameterized(List.class, null, input);
        var wildcard = new TypeShape.Wildcard(input, List.of());
        input.clear();
        assertEquals(STRINGS, type);
        assertEquals(List.of(STRING), wildcard.upperBounds());
        assertThrows(UnsupportedOperationException.class, () -> type.arguments().clear());
        assertThrows(UnsupportedOperationException.class, () -> wildcard.upperBounds().clear());
        assertThrows(IllegalArgumentException.class, () -> new TypeShape.Named(int[].class));
        assertThrows(IllegalArgumentException.class, () -> new TypeShape.Parameterized(Map.class, null, List.of(STRING)));
        assertThrows(IllegalArgumentException.class, () -> new TypeShape.Wildcard(null, List.of()));
    }
}
