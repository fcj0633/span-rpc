package edu.swu.fcj.spanrpc.experiment.v2;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.type.TypeFactory;
import edu.swu.fcj.spanrpc.model.*;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Isolated research fixture: not the production type policy or codec. */
public class TypeAdapterProbeTest {
    public static class User {
        public long id;
        public String name;
        public User() {}
        User(long id, String name) { this.id = id; this.name = name; }
    }
    public static class Admin extends User {
        public String permission = "admin";
    }
    public static class Box<T> { public T value; }
    public static class Outer<T> {
        public class Inner<U> { public T outer; public U inner; }
        public static class Nested<U> { public U value; }
    }
    public interface Base<T> {
        List<T> users();
        Map<String, List<T[]>> nested();
        List<T>[] arrays();
        Box<T> box();
    }
    public interface Svc extends Base<User> {
        List raw();
        List<?> wildcard();
        <X> X variable();
        Outer<String>.Inner<Integer> first();
        Outer<Long>.Inner<Integer> second();
        Outer.Nested<User> staticNested();
        Map<Integer, User> badMap();
        User user();
        int[] ints();
    }
    private final ObjectMapper mapper = new ObjectMapper();
    private final MethodCatalog catalog = MethodCatalog.inspect(Svc.class);

    private TypeShape shape(String name) throws Exception {
        return catalog.find(MethodSignature.from(Svc.class.getMethod(name)))
                .orElseThrow().canonicalView().returnType();
    }

    private JavaType adapt(TypeShape shape) {
        TypeFactory tf = mapper.getTypeFactory();
        return switch (shape) {
            case TypeShape.Named n -> {
                Class<?> c = n.type();
                if (c == void.class || c == Object.class || c.getTypeParameters().length != 0
                        || (c.isMemberClass() && !Modifier.isStatic(c.getModifiers()))) {
                    throw new IllegalArgumentException("Incomplete or unsupported research shape");
                }
                yield tf.constructType(c);
            }
            case TypeShape.Array a -> tf.constructArrayType(adapt(a.component()));
            case TypeShape.Parameterized p -> {
                Class<?> raw = p.rawClass();
                if (raw.isMemberClass() && !Modifier.isStatic(raw.getModifiers())) {
                    throw new IllegalArgumentException("Non-static owner requires separate policy");
                }
                if (p.owner() != null && (!(p.owner() instanceof TypeShape.Named owner)
                        || owner.type() != raw.getDeclaringClass())) {
                    throw new IllegalArgumentException("Owner is not a simple enclosing class");
                }
                JavaType[] arguments = p.arguments().stream().map(this::adapt).toArray(JavaType[]::new);
                if (raw == List.class) yield tf.constructCollectionType(List.class, arguments[0]);
                if (raw == Set.class) yield tf.constructCollectionType(Set.class, arguments[0]);
                if (raw == Map.class) {
                    if (!arguments[0].hasRawClass(String.class)) throw new IllegalArgumentException("Map key");
                    yield tf.constructMapType(Map.class, arguments[0], arguments[1]);
                }
                yield tf.constructParametricType(raw, arguments);
            }
            case TypeShape.Variable v -> throw new IllegalArgumentException("Unbound variable");
            case TypeShape.Wildcard w -> throw new IllegalArgumentException("Wildcard");
        };
    }

    @Test void declarationRatherThanRawClass() throws Exception {
        String json = "[{\"id\":7,\"name\":\"A\"}]";
        List<?> raw = mapper.readValue(json, List.class);
        assertInstanceOf(Map.class, raw.getFirst());
        JavaType type = adapt(shape("users"));
        assertEquals(User.class, type.getContentType().getRawClass());
        List<?> typed = mapper.readerFor(type).readValue(json);
        User user = assertInstanceOf(User.class, typed.getFirst());
        assertEquals(7L, user.id);
        assertEquals("A", user.name);
    }

    @Test void nestedAndGenericArrays() throws Exception {
        JavaType type = adapt(shape("nested"));
        Map<?, ?> restored = mapper.readerFor(type).readValue("{\"a\":[[{\"id\":9,\"name\":\"B\"}]]}");
        List<?> list = assertInstanceOf(List.class, restored.get("a"));
        User[] array = assertInstanceOf(User[].class, list.getFirst());
        assertEquals(9L, array[0].id);
        List<?>[] arrayOfLists = mapper.readerFor(adapt(shape("arrays")))
                .readValue("[[{\"id\":3,\"name\":\"C\"}]]");
        assertEquals(3L, assertInstanceOf(User.class, arrayOfLists[0].getFirst()).id);
        assertArrayEquals(new int[]{1, 2}, (int[]) mapper.readerFor(adapt(shape("ints"))).readValue("[1,2]"));
    }

    @Test void genericDtoAndReusableReadersWriters() throws Exception {
        JavaType type = adapt(shape("box"));
        ObjectReader reader = mapper.readerFor(type);
        ObjectWriter writer = mapper.writerFor(type);
        Box<User> box = new Box<>();
        box.value = new User(11, "D");
        for (int i = 0; i < 2; i++) {
            Box<?> result = reader.readValue(writer.writeValueAsString(box));
            User u = assertInstanceOf(User.class, result.value);
            assertEquals(11L, u.id);
            assertEquals("D", u.name);
        }
    }

    @Test void incompleteTypesAndOwners() throws Exception {
        TypeShape first = shape("first");
        TypeShape second = shape("second");
        assertNotEquals(first, second);
        for (String method : List.of("raw", "wildcard", "variable", "first", "second", "badMap")) {
            TypeShape unsupported = shape(method);
            assertThrows(IllegalArgumentException.class, () -> adapt(unsupported), method);
        }
        Outer.Nested<?> nested = mapper.readerFor(adapt(shape("staticNested")))
                .readValue("{\"value\":{\"id\":8,\"name\":\"N\"}}");
        assertEquals(8L, assertInstanceOf(User.class, nested.value).id);
    }

    @Test void declaredWriterDoesNotProveNoDataLoss() throws Exception {
        Admin value = new Admin();
        value.id = 12;
        value.name = "E";
        JsonNode dynamic = mapper.readTree(mapper.writeValueAsString(value));
        JsonNode declared = mapper.readTree(mapper.writerFor(adapt(shape("user"))).writeValueAsString(value));
        assertTrue(dynamic.has("permission"));
        // This expectation is a hypothesis based on ObjectWriter's static root typing.
        // If it fails, record real behavior; never relax the RPC no-data-loss requirement.
        assertFalse(declared.has("permission"));
        assertEquals(12L, declared.get("id").longValue());
        System.out.println("dynamic=" + dynamic + "; declared=" + declared);
    }
}
