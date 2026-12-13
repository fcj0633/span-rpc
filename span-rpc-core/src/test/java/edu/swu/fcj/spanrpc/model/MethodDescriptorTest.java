package edu.swu.fcj.spanrpc.model;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MethodDescriptorTest {
    private record User(long id) {
    }

    private interface Parent<T> {
        T echo(T value);
        void ping();
    }

    private interface Catalog extends Parent<User> {
        List<User> find(List<? extends Number> ids, int limit);
        void batch(int[] ids, String... labels);
        boolean equals(Object other);
        boolean equals(String name);
        int hashCode();
        String toString();

        @Override
        default void ping() {}
        static void utility() {}
        private void helper() {}
    }

    private interface StringService extends Parent<String> {
        @Override
        String echo(String value);
    }

    private abstract static class AbstractService {
        public abstract void run();
    }

    @Test
    void preservesGenericDeclarationsAlongsideTheErasedSignature() throws NoSuchMethodException {
        Method method = Catalog.class.getMethod("find", List.class, int.class);
        MethodDescriptor descriptor = MethodDescriptor.from(method);

        assertEquals(new MethodSignature("find", List.of("java.util.List", "int")), descriptor.signature());
        assertEquals(List.of(List.class, int.class), descriptor.parameterTypes());
        assertEquals(List.class, descriptor.returnType());
        assertEquals(List.of(method.getGenericParameterTypes()), descriptor.genericParameterTypes());
        ParameterizedType result = assertInstanceOf(ParameterizedType.class, descriptor.genericReturnType());
        assertEquals(method.getGenericReturnType(), result);
        assertEquals(User.class, result.getActualTypeArguments()[0]);
        assertFalse(descriptor.varArgs());
        assertThrows(UnsupportedOperationException.class, () -> descriptor.parameterTypes().clear());
        assertThrows(UnsupportedOperationException.class, () -> descriptor.genericParameterTypes().clear());
    }

    @Test
    void keepsTheDeclaringInterfaceAndUnresolvedTypeVariable() throws NoSuchMethodException {
        MethodDescriptor descriptor = MethodDescriptor.from(Catalog.class.getMethod("echo", Object.class));
        Type variable = Parent.class.getTypeParameters()[0];

        assertEquals(Parent.class, descriptor.declaringInterface());
        assertEquals(List.of(Object.class), descriptor.parameterTypes());
        assertEquals(Object.class, descriptor.returnType());
        assertEquals(List.of(variable), descriptor.genericParameterTypes());
        assertEquals(variable, descriptor.genericReturnType());
    }

    @Test
    void preservesVoidAndTreatsVarargsAsOneArrayParameter() throws NoSuchMethodException {
        MethodDescriptor descriptor = MethodDescriptor.from(
                Catalog.class.getMethod("batch", int[].class, String[].class));
        assertTrue(descriptor.varArgs());
        assertEquals(List.of(int[].class, String[].class), descriptor.parameterTypes());
        assertEquals(void.class, descriptor.returnType());
    }

    @Test
    void rejectsOnlyTheExactObjectSignaturesEvenWhenRedeclared() throws NoSuchMethodException {
        for (Method method : List.of(Catalog.class.getMethod("equals", Object.class),
                Catalog.class.getMethod("hashCode"), Catalog.class.getMethod("toString"))) {
            assertThrows(IllegalArgumentException.class, () -> MethodDescriptor.from(method), method.getName());
        }
        Method overload = Catalog.class.getMethod("equals", String.class);
        assertEquals(MethodSignature.from(overload), MethodDescriptor.from(overload).signature());
    }

    @Test
    void validatesOnlyTheSuppliedMethodWithoutResolvingOverrides() throws NoSuchMethodException {
        Method parent = Parent.class.getMethod("ping");
        Method overridden = Catalog.class.getDeclaredMethod("ping");
        assertEquals(MethodDescriptor.from(parent).signature(), MethodSignature.from(overridden));
        assertThrows(IllegalArgumentException.class, () -> MethodDescriptor.from(null));
        for (Method method : List.of(overridden, Catalog.class.getDeclaredMethod("utility"),
                Catalog.class.getDeclaredMethod("helper"), AbstractService.class.getMethod("run"))) {
            assertThrows(IllegalArgumentException.class, () -> MethodDescriptor.from(method), method.getName());
        }
    }

    @Test
    void rejectsCompilerGeneratedBridgeButAcceptsTheDeclaredOverride() throws NoSuchMethodException {
        Method bridge = StringService.class.getDeclaredMethod("echo", Object.class);
        assertTrue(bridge.isBridge());
        assertTrue(bridge.isSynthetic());
        assertThrows(IllegalArgumentException.class, () -> MethodDescriptor.from(bridge));

        Method override = StringService.class.getDeclaredMethod("echo", String.class);
        assertEquals(String.class, MethodDescriptor.from(override).returnType());
    }
}
