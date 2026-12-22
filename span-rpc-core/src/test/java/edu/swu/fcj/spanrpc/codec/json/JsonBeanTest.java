package edu.swu.fcj.spanrpc.codec.json;

import edu.swu.fcj.spanrpc.codec.*;
import edu.swu.fcj.spanrpc.model.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;
import static edu.swu.fcj.spanrpc.codec.json.JsonTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

public class JsonBeanTest {
    public static class Parent<T> {
        private T data;
        public T getData() { return data; }
        public void setData(T value) { data = value; }
    }
    public static class Cell<T> {
        private T value;
        public T getValue() { return value; }
        public void setValue(T value) { this.value = value; }
    }
    public static class Batch<T> extends Parent<List<Cell<T>[]>> {
        private int version;
        public int getVersion() { return version; }
        public void setVersion(int value) { version = value; }
    }
    public static class Node {
        private Node left, right;
        private int id;
        public Node getLeft() { return left; }
        public void setLeft(Node value) { left = value; }
        public Node getRight() { return right; }
        public void setRight(Node value) { right = value; }
        public int getId() { return id; }
        public void setId(int value) { id = value; }
    }
    public static class Item {
        static final AtomicInteger constructed = new AtomicInteger();
        static final AtomicInteger reads = new AtomicInteger();
        static final AtomicInteger writes = new AtomicInteger();
        static boolean failConstructor, failRead, failWrite;
        static final List<String> order = new ArrayList<>();
        private String URL;
        private int id;

        public Item() {
            constructed.incrementAndGet();
            if (failConstructor) throw new IllegalStateException("PRIVATE_CONSTRUCTOR");
        }
        public String getURL() {
            reads.incrementAndGet();
            if (failRead) throw new IllegalStateException("PRIVATE_GETTER");
            return URL;
        }
        public void setURL(String value) {
            writes.incrementAndGet();
            order.add("URL");
            if (failWrite) throw new IllegalStateException("PRIVATE_SETTER");
            URL = value;
        }
        public int getId() { reads.incrementAndGet(); return id; }
        public void setId(int value) { writes.incrementAndGet(); order.add("id"); id = value; }

        static void reset() {
            constructed.set(0);
            reads.set(0);
            writes.set(0);
            failConstructor = failRead = failWrite = false;
            order.clear();
        }
    }
    public static class More extends Item {
        public int getExtra() { return 1; }
        public void setExtra(int value) {}
    }
    public static class HiddenEquality {
        private int id;
        private int hidden;
        public int getId() { return id; }
        public void setId(int value) { id = value; }
        @Override public boolean equals(Object other) {
            return other instanceof HiddenEquality e && id == e.id && hidden == e.hidden;
        }
        @Override public int hashCode() { return Objects.hash(id, hidden); }
    }

    public interface Api {
        Batch<Long> batch(Batch<Long> input);
        Cell<String> text();
        Node node();
        Item item();
        Set<HiddenEquality> equality();
        Set<Cell<Long>> identity();
    }

    public interface Wide { Parent<List<Cell<Long>[]>> get(); }
    public interface Narrow { Batch<Long> get(); }
    public interface Covariant extends Wide, Narrow {}
    @SuppressWarnings("rawtypes")
    public interface Raw { List echo(List values); }
    public interface Typed { List<Long> echo(List<Long> values); }
    public interface Views extends Raw, Typed {}

    private final MethodCatalog catalog = MethodCatalog.inspect(Api.class);
    private final Map<ServiceMethod, PlanEntry> entries = prepare(catalog);
    private MethodPlan plan(String name) { return JsonTestSupport.plan(catalog, entries, name); }

    @SuppressWarnings("unchecked")
    private Batch<Long> batch() {
        var batch = new Batch<Long>();
        var cell = new Cell<Long>();
        cell.setValue(9_007_199_254_740_993L);
        batch.setData(List.<Cell<Long>[]>of(new Cell[]{cell, null}));
        batch.setVersion(7);
        return batch;
    }

    @Test
    void actualInheritedGenericDtoAndCovariantPlanPreserveNarrowFields() throws Exception {
        var value = batch();
        var plan = plan("batch");
        var restored = assertInstanceOf(Batch.class, decode(plan, encode(plan, value)));
        assertEquals(7, restored.getVersion());
        Cell<?>[] cells = (Cell<?>[]) ((List<?>) restored.getData()).getFirst();
        assertEquals(9_007_199_254_740_993L, cells[0].getValue());
        assertNull(cells[1]);
        var arguments = readArguments(CODEC, DEFAULTS, plan,
                arguments(CODEC, DEFAULTS, plan, new Object[]{value}, MAX_BODY));
        assertEquals(7, ((Batch<?>) arguments[0]).getVersion());
        var wide = MethodCatalog.inspect(Covariant.class);
        var narrow = JsonTestSupport.plan(wide, prepare(wide), "get");
        assertEquals(7, ((Batch<?>) decode(narrow, encode(narrow, value))).getVersion());
        var views = MethodCatalog.inspect(Views.class);
        var typed = JsonTestSupport.plan(views, prepare(views), "echo");
        rejected(TYPE, () -> arguments(CODEC, DEFAULTS, typed, new Object[]{List.of("wrong")}, MAX_BODY));
        assertEquals(List.of(3L), decode(typed, encode(typed, List.of(3L))));
        var text = new Cell<String>();
        text.setValue("x");
        assertEquals("x", ((Cell<?>) decode(plan("text"), encode(plan("text"), text))).getValue());
    }

    @Test
    void exactPropertyNamesAndSlotsNoConstructionBeforeCompleteObjectAndGetterOnce() throws Exception {
        var plan = plan("item");
        Item.reset();
        var item = new Item();
        item.setId(7);
        item.setURL(null);
        Item.reset();
        byte[] bytes = encode(plan, item);
        assertEquals(2, Item.reads.get());
        assertArrayEquals(utf8("{\"URL\":null,\"id\":7}"), bytes);
        Item.reset();
        Item value = (Item) decode(plan, "{\"id\":7,\"URL\":null}");
        assertEquals(1, Item.constructed.get());
        assertEquals(2, Item.writes.get());
        assertEquals(List.of("URL", "id"), Item.order);
        assertEquals(7, value.id);
        assertNull(value.URL);
        for (String wire : List.of("{\"id\":7}", "{\"URL\":null}", "{\"URL\":null,\"id\":null}",
                "{\"URL\":null,\"id\":7,\"\\u0069d\":8}", "{\"url\":null,\"id\":7}",
                "{\"URL\":null,\"id\":7,\"@type\":\"x\"}", "{\"URL\":false,\"id\":7}")) {
            Item.reset();
            rejected(() -> decode(plan, wire));
            assertEquals(0, Item.constructed.get());
            assertEquals(0, Item.writes.get());
        }
        Item.reset();
        // 第一根 DTO 已完整，但尾随根使整个结果不可交付。
        rejected(MALFORMED, () -> decode(plan, "{\"URL\":null,\"id\":7} []"));
        assertEquals(1, Item.constructed.get());
        var subtype = new More();
        Item.reset();
        rejected(TYPE, () -> encode(plan, subtype));
        assertEquals(0, Item.reads.get());
    }

    @Test
    void accessorExceptionsMapSafelyAndDoNotSealOrReturnResults() throws Exception {
        var plan = plan("item");
        var item = new Item();
        Item.reset();
        try {
            Item.failRead = true;
            var capacity = new Capacity(4096);
            CodecFailure getter = assertThrows(CodecFailure.class,
                    () -> encode(CODEC, DEFAULTS, plan, item, 4096, capacity));
            assertEquals(ACCESS, getter.reason());
            assertFalse(getter.getMessage().contains("PRIVATE"));
            assertNull(getter.getCause());
            capacity.empty();
            assertEquals(1, Item.reads.get());

            Item.reset();
            Item.failConstructor = true;
            rejected(ACCESS, () -> decode(plan, "{\"URL\":null,\"id\":1}"));
            assertEquals(1, Item.constructed.get());
            assertEquals(0, Item.writes.get());

            Item.reset();
            Item.failWrite = true;
            CodecFailure setter = assertThrows(CodecFailure.class,
                    () -> decode(plan, "{\"URL\":null,\"id\":1}"));
            assertEquals(ACCESS, setter.reason());
            assertFalse(setter.getMessage().contains("PRIVATE"));
            assertEquals(1, Item.writes.get());
        } finally {
            Item.reset();
        }
        assertNotNull(decode(plan, encode(plan, item)));
    }

    @Test
    void recursiveSharedValuesAreByValueButActiveCycleRejects() throws Exception {
        var root = new Node();
        root.id = 1;
        var shared = new Node();
        shared.id = 2;
        root.left = root.right = shared;
        Node restored = (Node) decode(plan("node"), encode(plan("node"), root));
        assertEquals(2, restored.left.id);
        assertEquals(2, restored.right.id);
        assertNotSame(restored.left, restored.right);
        assertNull(restored.left.left);
        shared.left = root;
        rejected(CYCLE, () -> encode(plan("node"), root));
        shared.left = null;
        assertNotNull(decode(plan("node"), encode(plan("node"), root)));
    }

    @Test
    void setRecoveredEqualityRejectsDuplicatesWithoutCollapsingIdentityObjects() throws Exception {
        var a = new HiddenEquality();
        var b = new HiddenEquality();
        a.id = b.id = 1;
        b.hidden = 2;
        var distinct = new LinkedHashSet<>(List.of(a, b));
        byte[] wire = encode(plan("equality"), distinct);
        assertEquals(2, distinct.size());
        rejected(SHAPE, () -> decode(plan("equality"), wire));
        var first = new Cell<Long>();
        var second = new Cell<Long>();
        first.setValue(5L);
        second.setValue(5L);
        var identity = new LinkedHashSet<>(List.of(first, second));
        assertEquals(2, ((Set<?>) decode(plan("identity"), encode(plan("identity"), identity))).size());
    }
}
