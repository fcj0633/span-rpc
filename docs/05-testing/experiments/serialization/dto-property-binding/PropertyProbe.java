package edu.swu.fcj.spanrpc.experiment.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.swu.fcj.spanrpc.model.MethodCatalog;
import edu.swu.fcj.spanrpc.model.MethodSignature;
import edu.swu.fcj.spanrpc.model.TypeShape;
import edu.swu.fcj.spanrpc.model.TypeShape.*;

import java.beans.Introspector;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.*;
import java.util.*;

/** Isolated counterexamples. Only the fixture subset of type substitution is modeled. */
public final class PropertyProbe {
    public static class Flags {
        public boolean isEnabled() { return true; }
        public boolean getEnabled() { return false; }
        public void setEnabled(boolean value) {}
    }
    public static class Boxed {
        public Boolean isOpen() { return true; }
        public void setOpen(Boolean value) {}
    }
    public static class Overload {
        public String getCode() { return "x"; }
        public void setCode(String value) {}
        public void setCode(Object value) {}
    }
    public static class Names {
        public String getURL() { return "ok"; }
        public void setURL(String value) {}
    }
    public static class Clash {
        public int getX() { return 1; }
        public int getx() { return 2; }
        public void setX(int value) {}
    }
    public static class Mismatch {
        public List<Long> getIds() { return List.of(); }
        public void setIds(List<String> ids) {}
    }
    public static class Fields { public String name; }
    public record Point(int x) {}
    public static class ReadOnly { public String getName() { return ""; } }
    public static class Alias {
        @com.fasterxml.jackson.annotation.JsonIgnore
        public String getSecret() { return "example"; }
        public void setSecret(String value) {}
        public String getName() { return "shown"; }
        public void setName(String value) {}
    }
    public static class WriteOnly { public void setName(String s) {} }
    public static class Fluent {
        public int getId() { return 0; }
        public Fluent setId(int id) { return this; }
    }
    public static class PrivateCtor {
        private PrivateCtor() {}
        public int getId() { return 1; }
        public void setId(int id) {}
    }
    static class HiddenParent {
        public String getSecret() { return "s"; }
        public void setSecret(String s) {}
    }
    public static class Visible extends HiddenParent {
        public int getAge() { return 1; }
        public void setAge(int age) {}
    }
    public static class Parent<T> {
        private T value;
        public T getValue() { return value; }
        public void setValue(T value) { this.value = value; }
    }
    public static class Derived extends Parent<String> {
        @Override public String getValue() { return super.getValue(); }
        @Override public void setValue(String value) { super.setValue(value); }
    }
    public static class Middle<T> extends Parent<List<T[]>> {}
    public static class Grow<T> {
        public Grow<List<T>> getNext() { return null; }
        public void setNext(Grow<List<T>> value) {}
    }
    public static class Link {
        public Link getNext() { return null; }
        public void setNext(Link n) {}
    }
    public static class Shadow<T> {
        public <T> T getValue() { return null; }
        public void setValue(T v) {}
    }
    public interface Api {
        Parent<String> text();
        Parent<Long> number();
        Parent<?> wildcard();
        Parent raw();
        Middle<Long> nested();
        Grow<String> expanding();
        Link recursive();
        Shadow<Long> shadow();
    }
    static final MethodCatalog CATALOG = MethodCatalog.inspect(Api.class);
    static TypeShape root(String method) {
        return CATALOG.find(new MethodSignature(method, List.of())).orElseThrow().canonicalView().returnType();
    }
    static void check(boolean ok, String label) { if (!ok) throw new AssertionError(label); }

    // Compare two discovery policies. The strict fixture check uses public methods only.
    static String jdk(Class<?> type) throws Exception {
        var properties = Introspector.getBeanInfo(type, Object.class, Introspector.IGNORE_ALL_BEANINFO);
        var parts = new TreeSet<String>();
        for (var p : properties.getPropertyDescriptors()) {
            var read = p.getReadMethod();
            var write = p.getWriteMethod();
            parts.add(p.getName() + "=" + (read == null ? "-" : read.getName()) + "/"
                    + (write == null ? "-" : write.getParameterTypes()[0].getSimpleName()));
        }
        return parts.toString();
    }
    record Pair(String name, Method read, Method write) {}
    static String inspect(Class<?> type, boolean reverse) throws Exception {
        return inspect(type, reverse, new ArrayList<>());
    }
    static String inspect(Class<?> type, boolean reverse, List<Pair> pairs) throws Exception {
        if (type.isRecord()) return "record";
        if (Arrays.stream(type.getFields()).anyMatch(f -> !Modifier.isStatic(f.getModifiers()))) return "field";
        try { MethodHandles.publicLookup().unreflectConstructor(type.getConstructor()); }
        catch (NoSuchMethodException | IllegalAccessException ex) { return "constructor"; }
        var methods = new ArrayList<>(List.of(type.getMethods()));
        if (reverse) Collections.reverse(methods);
        var reads = new TreeMap<String, List<Method>>();
        var writes = new TreeMap<String, List<Method>>();
        // A bridge with no non-bridge candidate of that name can hide inherited state.
        var bridges = new TreeSet<String>();
        var plain = new TreeSet<String>();
        for (var m : methods) {
            if (Modifier.isStatic(m.getModifiers()) || m.getDeclaringClass() == Object.class) continue;
            String n = m.getName();
            boolean is = n.startsWith("is");
            boolean write = n.startsWith("set");
            int prefix = is ? 2 : 3;
            if (!(is || write || n.startsWith("get")) || n.length() == prefix) continue;
            if (m.getParameterCount() != (write ? 1 : 0)) continue;
            if (m.isBridge() || m.isSynthetic()) { bridges.add(n); continue; }
            plain.add(n);
            if (is && m.getReturnType() != boolean.class) return "boolean";
            if (write != (m.getReturnType() == void.class)) return "signature";
            String key = Introspector.decapitalize(n.substring(prefix));
            (write ? writes : reads).computeIfAbsent(key, k -> new ArrayList<>()).add(m);
        }
        if (!plain.containsAll(bridges)) return "bridge-only";
        if (reads.isEmpty() || !reads.keySet().equals(writes.keySet())) return "pair";
        for (var name : reads.keySet()) {
            if (reads.get(name).size() != 1 || writes.get(name).size() != 1) return "ambiguous";
            var r = reads.get(name).getFirst();
            var w = writes.get(name).getFirst();
            MethodHandles.publicLookup().unreflect(r);
            MethodHandles.publicLookup().unreflect(w);
            if (!r.getGenericReturnType().equals(w.getGenericParameterTypes()[0])) return "mismatch";
            pairs.add(new Pair(name, r, w));
        }
        return "ok";
    }
    static void discovery() throws Exception {
        var mapper = new ObjectMapper();
        check(mapper.version().toString().equals("2.21.10"), "version");
        var flags = mapper.readTree(mapper.writeValueAsString(new Flags()));
        var names = mapper.writeValueAsString(new Names());
        System.out.println("Jackson flags=" + flags + " names=" + names);
        var json = mapper.writeValueAsString(new Alias());
        check(!mapper.readTree(json).has("secret"), "annotation");
        System.out.println("Alias Jackson=" + json + " JDK=" + jdk(Alias.class));
        for (var c : List.of(Flags.class, Boxed.class, Overload.class, Names.class, Mismatch.class,
                Derived.class, Visible.class)) {
            System.out.println("JDK " + c.getSimpleName() + " " + jdk(c));
        }
        var expectations = Map.ofEntries(
                Map.entry(Flags.class, "ambiguous"), Map.entry(Boxed.class, "boolean"),
                Map.entry(Overload.class, "ambiguous"), Map.entry(Clash.class, "ambiguous"),
                Map.entry(Names.class, "ok"), Map.entry(Mismatch.class, "mismatch"),
                Map.entry(Fields.class, "field"), Map.entry(Point.class, "record"),
                Map.entry(ReadOnly.class, "pair"), Map.entry(WriteOnly.class, "pair"),
                Map.entry(Fluent.class, "signature"), Map.entry(PrivateCtor.class, "constructor"),
                Map.entry(Derived.class, "ok"), Map.entry(Visible.class, "bridge-only"));
        for (var entry : expectations.entrySet()) {
            for (boolean reverse : List.of(false, true)) {
                String got = inspect(entry.getKey(), reverse);
                check(entry.getValue().equals(got), entry.getKey().getSimpleName() + " " + got);
            }
        }
        for (var c : List.of(Derived.class, Visible.class)) {
            var bridgeNames = Arrays.stream(c.getMethods()).filter(Method::isBridge)
                    .map(Method::getName).sorted().toList();
            System.out.println(c.getSimpleName() + " bridges=" + bridgeNames);
        }
        System.out.println("P checked=" + expectations.size() + " x 2 orders");
    }

    // Only scalar, nested static, array and parameterized shapes used in these fixtures.
    static TypeShape shape(Type t, Map<TypeVariable<?>, TypeShape> env) {
        return switch (t) {
            case Class<?> c -> c.isArray() ? new TypeShape.Array(shape(c.componentType(), env)) : new Named(c);
            case GenericArrayType a -> new TypeShape.Array(shape(a.getGenericComponentType(), env));
            case ParameterizedType p -> new Parameterized((Class<?>) p.getRawType(),
                    p.getOwnerType() == null ? null : shape(p.getOwnerType(), env),
                    Arrays.stream(p.getActualTypeArguments()).map(v -> shape(v, env)).toList());
            case TypeVariable<?> v -> env.getOrDefault(v, new Variable(v));
            default -> throw new AssertionError(t);
        };
    }
    static Map<TypeVariable<?>, TypeShape> env(Parameterized p) {
        var result = new HashMap<TypeVariable<?>, TypeShape>();
        var variables = p.rawClass().getTypeParameters();
        for (int i = 0; i < variables.length; i++) result.put(variables[i], p.arguments().get(i));
        return result;
    }
    static void generics() throws Throwable {
        var getter = Parent.class.getMethod("getValue");
        var setter = Parent.class.getMethod("setValue", Object.class);
        var index = new HashMap<TypeShape, TypeShape>();
        for (String name : List.of("text", "number", "nested")) {
            var p = (Parameterized) root(name);
            if (p.rawClass() == Middle.class) {
                p = (Parameterized) shape(Middle.class.getGenericSuperclass(), env(p));
            }
            var read = shape(getter.getGenericReturnType(), env(p));
            check(read.equals(shape(setter.getGenericParameterTypes()[0], env(p))), "pair");
            index.put(root(name), read);
        }
        check(index.size() == 3 && index.get(root("text")).equals(new Named(String.class))
                && index.get(root("number")).equals(new Named(Long.class)), "distinct");
        check(index.get(root("nested")).equals(new Parameterized(List.class, null,
                List.of(new TypeShape.Array(new Named(Long.class))))), "T[]");
        var lookup = MethodHandles.publicLookup();
        var instance = (Middle<?>) lookup.unreflectConstructor(Middle.class.getConstructor()).invoke();
        List<Long[]> values = List.<Long[]>of(new Long[]{42L});
        lookup.unreflect(setter).invoke(instance, values);
        List<?> restored = (List<?>) lookup.unreflect(getter).invoke(instance);
        check(restored.getFirst() instanceof Long[] a && a[0] == 42L, "bound accessor");
        lookup.unreflect(setter).invoke(instance, "erasure");
        check(lookup.unreflect(getter).invoke(instance) instanceof String, "erased setter");
        System.out.println("G access=List<Long[]> erased setter also accepted String");
        check(root("raw") instanceof Named && ((Parameterized) root("wildcard")).arguments()
                .getFirst() instanceof Wildcard, "unsupported");
        var shadow = (Parameterized) root("shadow");
        check(shape(Shadow.class.getMethod("getValue").getGenericReturnType(), env(shadow))
                instanceof Variable, "method variable must stay unresolved");
        check(shape(Link.class.getMethod("getNext").getGenericReturnType(), Map.of()).equals(root("recursive")),
                "self reference");
        var seen = new HashSet<TypeShape>();
        var next = (Parameterized) root("expanding");
        for (int count = 0; count < 4; count++) {
            check(seen.add(next), "new shape");
            next = (Parameterized) shape(Grow.class.getMethod("getNext").getGenericReturnType(), env(next));
        }
        check(!seen.contains(next), "stop before fifth");
        System.out.println("G distinct=3 nested=List<Long[]> shadow=unbound Link=back-edge Grow=4+new");
    }
    public static void main(String[] args) throws Throwable {
        discovery();
        generics();
    }
}
