package edu.swu.fcj.spanrpc.codec;

import edu.swu.fcj.spanrpc.model.MethodCatalog;
import edu.swu.fcj.spanrpc.model.TypeShape;
import edu.swu.fcj.spanrpc.model.TypeShape.*;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static edu.swu.fcj.spanrpc.codec.PlanPreparerTest.*;
import static org.junit.jupiter.api.Assertions.*;

public class BeanPreparationTest {
    public static class ReadBase<T> {
        protected T value;
        public T getValue() { return value; }
    }
    public static class Split extends ReadBase<Long> {
        public void setValue(Long value) { this.value = value; }
    }
    public static class WrongSplit extends ReadBase<Long> {
        public void setValue(String value) {}
    }
    public static class WriteBase<T> {
        protected T value;
        public void setValue(T value) { this.value = value; }
    }
    public static class SplitRead extends WriteBase<Long> {
        public Long getValue() { return value; }
    }
    public interface Read<T> {
        default T getValue() { return read(); }
        T read();
    }
    public interface Left<T> extends Read<T> {}
    public interface Right<T> extends Read<T> {}
    public interface Write<T> {
        default void setValue(T value) { write(value); }
        void write(T value);
    }
    public static class Diamond<T> implements Left<T>, Right<T>, Write<T> {
        private T value;
        public T read() { return value; }
        public void write(T value) { this.value = value; }
    }
    public static class ArraysSplit<T> extends ReadBase<List<T[]>> {
        public void setValue(List<T[]> value) { this.value = value; }
    }
    public static class Parent<T> {
        private T value;
        public T getValue() { return value; }
        public void setValue(T value) { this.value = value; }
    }
    public static class Strings extends Parent<String> {
        @Override public String getValue() { return super.getValue(); }
        @Override public void setValue(String value) { super.setValue(value); }
    }
    public static class Overloaded extends Strings {
        public void setValue(Integer value) {}
    }
    public interface NumberReader { Number getValue(); }
    public static class Covariant implements NumberReader {
        private Long value;
        public Long getValue() { return value; }
        public void setValue(Long value) { this.value = value; }
    }
    public interface PairPort<T> { T getValue(); void setValue(T value); }
    public static class StringMethods {
        private String value;
        public String getValue() { return value; }
        public void setValue(String value) { this.value = value; }
    }
    public static class InheritedTarget extends StringMethods implements PairPort<String> {}
    public interface CollectionReader { Collection<Long> getValue(); }
    public static class ListCovariant implements CollectionReader {
        private List<Long> value;
        public List<Long> getValue() { return value; }
        public void setValue(List<Long> value) { this.value = value; }
    }
    public interface ObjectReader { Object getValue(); }
    public static class ArrayCovariant implements ObjectReader {
        private String[] value;
        public String[] getValue() { return value; }
        public void setValue(String[] value) { this.value = value; }
    }
    static class HiddenWrite { public void setValue(Object value) {} }
    public static class VisibilityOverload extends HiddenWrite {
        public String getValue() { return ""; }
        public void setValue(String value) {}
    }
    static class HiddenGeneric<T> { public void setValue(T value) {} }
    public static class LateVisibility<U extends CharSequence> extends HiddenGeneric<String> {
        public U getValue() { return null; }
        public void setValue(U value) {}
    }
    public static class VarargsBean {
        private String[] values;
        public String[] getValues() { return values; }
        public void setValues(String... values) { this.values = values; }
    }
    public static class Shadow<T> {
        public <T> T getValue() { return null; }
        public void setValue(T value) {}
    }
    @SuppressWarnings("rawtypes")
    public static class RawParent extends Parent {}
    public static class NamesWithHelper {
        private boolean enabled;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean value) { enabled = value; }
        public String island() { return ""; }
    }
    public static class Flags {
        public boolean isEnabled() { return true; }
        public boolean getEnabled() { return false; }
        public void setEnabled(boolean value) {}
    }
    public static class Fields extends Strings { public String field; }
    public static class Resource extends Strings implements AutoCloseable {
        @Override public void close() {}
    }
    public static class PrivateCtor extends Strings { private PrivateCtor() {} }
    public static class Annotated extends Strings {
        @Override @java.beans.Transient public String getValue() { return super.getValue(); }
    }
    public record Point(int x) {}
    public class Inner extends Strings {}
    public static class Names {
        static final AtomicInteger calls = new AtomicInteger();
        private String URL;
        private int id;
        public Names() { calls.incrementAndGet(); }
        public String getURL() { calls.incrementAndGet(); return URL; }
        public void setURL(String value) { calls.incrementAndGet(); URL = value; }
        public int getId() { calls.incrementAndGet(); return id; }
        public void setId(int value) { calls.incrementAndGet(); id = value; }
    }

    public interface Api {
        Split split();
        SplitRead splitRead();
        WrongSplit wrong();
        Diamond<String> text();
        Diamond<Long> number();
        ArraysSplit<Long> arrays();
        Strings strings();
        Overloaded overloaded();
        Covariant covariant();
        InheritedTarget inherited();
        ListCovariant listCovariant();
        ArrayCovariant arrayCovariant();
        VisibilityOverload visibilityOverload();
        LateVisibility<String> late();
        VarargsBean varargs();
        Shadow<Long> shadow();
        RawParent rawParent();
        NamesWithHelper helper();
        Flags flags();
        Fields fields();
        Resource resource();
        PrivateCtor privateCtor();
        Point point();
        Inner inner();
        Names names();
        Annotated annotated();
    }

    @Test
    void bindsInheritedGenericAndCovariantPropertiesAndRejectsAmbiguousShapes() throws Throwable {
        Names.calls.set(0);
        var catalog = MethodCatalog.inspect(Api.class);
        var entries = prepare(catalog);
        assertEquals(0, Names.calls.get());
        var types = Map.ofEntries(Map.entry("split", new Named(Long.class)), Map.entry("splitRead", new Named(Long.class)),
                Map.entry("text", new Named(String.class)), Map.entry("number", new Named(Long.class)),
                Map.entry("arrays", new Parameterized(List.class, null, List.of(new TypeShape.Array(new Named(Long.class))))),
                Map.entry("strings", new Named(String.class)), Map.entry("covariant", new Named(Long.class)),
                Map.entry("listCovariant", new Parameterized(List.class, null, List.of(new Named(Long.class)))),
                Map.entry("arrayCovariant", new TypeShape.Array(new Named(String.class))),
                Map.entry("inherited", new Named(String.class)), Map.entry("varargs", new TypeShape.Array(new Named(String.class))),
                Map.entry("helper", new Named(boolean.class)));
        for (var entry : types.entrySet()) {
            var plan = ready(entries, catalog, entry.getKey());
            BeanAccess access = plan.beans().find(plan.result());
            assertEquals(1, access.properties().size(), entry.getKey());
            PropertySlot slot = access.properties().getFirst();
            assertEquals(entry.getValue(), slot.type(), entry.getKey());
            Object value = switch (entry.getKey()) {
                case "arrays" -> List.<Long[]>of(new Long[]{42L});
                case "varargs", "arrayCovariant" -> new String[]{"a", "b"};
                case "listCovariant" -> List.of(42L);
                case "helper" -> true;
                default -> entry.getValue().equals(new Named(Long.class)) ? 42L : "42";
            };
            Object bean = access.create();
            slot.set(bean, value);
            assertEquals(value, slot.get(bean));
        }
        var names = ready(entries, catalog, "names");
        BeanAccess access = names.beans().find(names.result());
        assertEquals(List.of("URL", "id"), access.properties().stream().map(PropertySlot::name).toList());
        assertEquals(0, access.slotOf("URL"));
        assertEquals(-1, access.slotOf("url"));
        assertEquals(0, Names.calls.get());
        Object bean = access.create();
        access.properties().get(0).set(bean, "value");
        access.properties().get(1).set(bean, 7);
        assertEquals("value", access.properties().get(0).get(bean));
        assertEquals(7, access.properties().get(1).get(bean));
        assertEquals(5, Names.calls.get());
        for (String name : List.of("wrong","overloaded","visibilityOverload","late","shadow","rawParent","flags",
                "fields","resource","privateCtor","point","inner","annotated")) {
            assertInstanceOf(PlanEntry.Unsupported.class, entries.get(method(catalog, name)), name);
        }
        assertEquals(PlanReason.ANNOTATION, ((PlanEntry.Unsupported) entries.get(method(catalog, "annotated"))).reason());
    }

    public static class Node {
        public Node getNext() { return null; }
        public void setNext(Node next) {}
    }
    public static class A {
        public B getNext() { return null; }
        public void setNext(B next) {}
    }
    public static class B {
        public A getNext() { return null; }
        public void setNext(A next) {}
    }
    public static class Alternating<T, U> {
        public Alternating<U, T> getNext() { return null; }
        public void setNext(Alternating<U, T> next) {}
        public T getValue() { return null; }
        public void setValue(T value) {}
    }
    public static class Grow<T> {
        public Grow<List<T>> getNext() { return null; }
        public void setNext(Grow<List<T>> next) {}
    }
    public static class Duo<T, U> {
        public T getFirst() { return null; }
        public void setFirst(T value) {}
        public U getSecond() { return null; }
        public void setSecond(U value) {}
    }
    public static class DoubleGrow<T> {
        public DoubleGrow<Duo<T,T>> getNext() { return null; }
        public void setNext(DoubleGrow<Duo<T,T>> next) {}
    }
    public interface Recursive { Node node(); A mutual(); Alternating<String, Long> alternate(); }
    public interface Growing { Grow<String> grow(); String ok(); }
    public interface Doubling { DoubleGrow<String> doubleGrow(); String ok(); }

    public interface NameLimit { Names names(); String ok(); }

    @Test
    void propertyNameUsesTheSharedStaticTextLimit() {
        var catalog = MethodCatalog.inspect(NameLimit.class);
        var preparer = new PlanPreparer();
        var limits = PrepareLimits.defaults();
        var allowed = preparer.prepare(catalog, limits, new StructureLimits(32, 4096, 16384, 3, 32));
        ready(allowed, catalog, "names");
        for (int chars : List.of(2, 0)) {
            var rejected = preparer.prepare(catalog, limits, new StructureLimits(32, 4096, 16384, chars, 32));
            assertEquals(PlanReason.PROPERTY, assertInstanceOf(PlanEntry.Unsupported.class,
                    rejected.get(method(catalog, "names"))).reason());
            ready(rejected, catalog, "ok");
        }
    }

    @Test
    void finiteRecursiveClosuresReuseCompleteShapeAndGrowthFailsOverall() {
        var catalog = MethodCatalog.inspect(Recursive.class);
        var entries = prepare(catalog);
        var node = ready(entries, catalog, "node");
        var next = node.beans().find(node.result()).properties().getFirst().type();
        assertSame(node.beans().find(node.result()), node.beans().find(next));
        assertNotNull(node.beans().find(new Named(A.class)));
        assertNotNull(node.beans().find(new Named(B.class)));
        var alternate = ready(entries, catalog, "alternate");
        var alternatingNext = alternate.beans().find(alternate.result()).properties().getFirst().type();
        assertNotEquals(alternate.result(), alternatingNext);
        assertEquals(alternate.result(), alternate.beans().find(alternatingNext).properties().getFirst().type());
        for (Class<?> api : List.of(Growing.class, Doubling.class)) {
            assertEquals(PlanFailure.Reason.PREPARE_LIMIT, failure(api, PrepareLimits.defaults()).reason());
        }
        assertEquals(3, prepare(catalog).size());
    }
}
