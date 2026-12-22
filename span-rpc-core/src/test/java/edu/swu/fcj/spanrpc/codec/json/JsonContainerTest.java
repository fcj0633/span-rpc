package edu.swu.fcj.spanrpc.codec.json;

import edu.swu.fcj.spanrpc.codec.*;
import edu.swu.fcj.spanrpc.model.*;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;
import static edu.swu.fcj.spanrpc.codec.json.JsonTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

public class JsonContainerTest {
    public static class Cell<T> {
        private T value;
        public T getValue() { return value; }
        public void setValue(T value) { this.value = value; }
    }
    public static class Extra extends Cell<Long> {
        public int getExtra() { return 0; }
        public void setExtra(int value) {}
    }
    public enum Flag { YES, NO }

    public interface Api {
        byte[] bytes();
        boolean[] bools();
        short[] shorts();
        int[] ints();
        long[] longs();
        char[] chars();
        float[] floats();
        double[] doubles();
        Integer[] boxed();
        String[][] multi();
        Flag[] flags();
        List<Long>[] generic();
        Cell<Long>[] beans();
        List<Long> list();
        ArrayList<Long> arrayList();
        Set<Long> set();
        HashSet<Long> hashSet();
        LinkedHashSet<Long> linkedSet();
        Map<String, Long> map();
        HashMap<String, Long> hashMap();
        LinkedHashMap<String, Long> linkedMap();
    }

    private final MethodCatalog catalog = MethodCatalog.inspect(Api.class);
    private final Map<ServiceMethod, PlanEntry> entries = prepare(catalog);
    private MethodPlan plan(String name) { return JsonTestSupport.plan(catalog, entries, name); }

    @Test
    void binaryCanonicalBase64AndActualLogicalByteBoundaries() throws Exception {
        byte[] all = new byte[256];
        for (int i = 0; i < all.length; i++) all[i] = (byte) i;
        for (byte[] data : List.of(new byte[0], new byte[]{-1}, new byte[]{1,2}, new byte[]{1,2,3}, all, new byte[4096])) {
            var plan = plan("bytes");
            byte[] output = encode(plan, data);
            assertEquals("\"" + Base64.getEncoder().encodeToString(data) + "\"", new String(output, StandardCharsets.UTF_8));
            assertArrayEquals(data, (byte[]) decode(plan, output));
        }
        assertNull(decode(plan("bytes"), "null"));
        assertArrayEquals(new byte[0], (byte[]) decode(plan("bytes"), "\"\""));
        assertArrayEquals(new byte[]{'f'}, (byte[]) decode(plan("bytes"), "\"Z\\u0067==\""));
        for (String bad : List.of("Zg", "Zh==", "Zm9=", "====", "AA=A", "A===", "Zg= ", "-w==", "Zg==\\n", "Zg==AAAA")) {
            rejected(() -> decode(plan("bytes"), "\"" + bad + "\""));
        }
        rejected(() -> decode(plan("bytes"), "[1,2]"));
        var limits = new StructureLimits(1, 1, 2, 4, 32);
        var codec = new JsonValueCodec(limits);
        byte[] encoded = encode(codec, limits, plan("bytes"), new byte[]{1}, 6, new Capacity(12));
        assertArrayEquals(new byte[]{1}, (byte[]) decode(codec, limits, plan("bytes"), encoded, 6));
        rejected(LIMIT, () -> decode(codec, limits, plan("bytes"), utf8("\"AQI=\""), 6));
        rejected(LIMIT, () -> encode(codec, limits, plan("bytes"), new byte[]{1}, 5, new Capacity(10)));
        var oneLess = new StructureLimits(1, 1, 1, 4, 32);
        rejected(LIMIT, () -> decode(new JsonValueCodec(oneLess), oneLess, plan("bytes"), encoded, 6));
        var tooDeep = new StructureLimits(0, 1, 2, 4, 32);
        rejected(LIMIT, () -> decode(new JsonValueCodec(tooDeep), tooDeep, plan("bytes"), encoded, 6));
    }

    @Test
    void primitiveReferenceMultidimensionalAndGenericArraysRestoreExactDeclaredClass() throws Exception {
        var arrays = Map.<String, Object>of(
                "bools", new boolean[]{true,false}, "shorts", new short[]{Short.MIN_VALUE, Short.MAX_VALUE},
                "ints", new int[]{Integer.MIN_VALUE, 1, Integer.MAX_VALUE},
                "longs", new long[]{Long.MIN_VALUE, Long.MAX_VALUE},
                "chars", new char[]{0, 0xD800, 65535},
                "floats", new float[]{-0.0f, Float.MIN_VALUE}, "doubles", new double[]{-0.0d, Double.MAX_VALUE},
                "boxed", new Integer[]{null, 1}, "multi", new String[][]{{"中", null}, null, {}},
                "flags", new Flag[]{Flag.NO, null, Flag.YES});
        for (var entry : arrays.entrySet()) {
            Object restored = decode(plan(entry.getKey()), encode(plan(entry.getKey()), entry.getValue()));
            assertEquals(entry.getValue().getClass(), restored.getClass());
            assertTrue(Objects.deepEquals(entry.getValue(), restored), entry.getKey());
        }
        var generic = new ArrayList<?>[]{new ArrayList<>(List.of(1L)), null};
        Object restored = decode(plan("generic"), encode(plan("generic"), generic));
        assertEquals(List[].class, restored.getClass());
        assertEquals(List.of(1L), ((List<?>[]) restored)[0]);
        assertArrayEquals(new Cell<?>[]{null}, (Cell<?>[]) decode(plan("beans"), encode(plan("beans"), new Extra[]{null})));
        rejected(TYPE, () -> encode(plan("beans"), new Extra[]{new Extra()}));
        rejected(TYPE, () -> encode(plan("ints"), new long[]{1}));
        rejected(TYPE, () -> decode(plan("ints"), "[null]"));
        rejected(NUMBER, () -> decode(plan("generic"), "[[1.0]]"));
        int[] segmented = new int[4096];
        for (int i = 0; i < segmented.length; i++) segmented[i] = i;
        assertArrayEquals(segmented, (int[]) decode(plan("ints"), encode(plan("ints"), segmented)));
    }

    @Test
    void exactlyEightCollectionDeclarationsAndSpecialMapKeys() throws Exception {
        var list = new ArrayList<>(Arrays.asList(1L, null, 1L));
        var set = new LinkedHashSet<>(Arrays.asList(-1L, null, 2L));
        Map<String, Long> map = new LinkedHashMap<>();
        map.put("", null);
        map.put("a\u0000\uD800", 9_007_199_254_740_993L);
        map.put("@type", 2L);
        for (String name : List.of("list", "arrayList")) {
            var restored = decode(plan(name), encode(plan(name), list));
            assertEquals(ArrayList.class, restored.getClass());
            assertEquals(list, restored);
            assertNull(decode(plan(name), "null"));
        }
        for (String name : List.of("set", "hashSet", "linkedSet")) {
            var restored = decode(plan(name), encode(plan(name), set));
            assertEquals(LinkedHashSet.class, restored.getClass());
            assertEquals(set, restored);
            rejected(SHAPE, () -> decode(plan(name), "[null,null]"));
            rejected(SHAPE, () -> decode(plan(name), "[1,1]"));
        }
        for (String name : List.of("map", "hashMap", "linkedMap")) {
            var restored = decode(plan(name), encode(plan(name), map));
            assertEquals(LinkedHashMap.class, restored.getClass());
            assertEquals(map, restored);
            rejected(SHAPE, () -> decode(plan(name), "[\"x\",null,\"x\",3]"));
            rejected(SHAPE, () -> decode(plan(name), "[\"x\"]"));
            rejected(TYPE, () -> decode(plan(name), "[null,1]"));
            rejected(() -> decode(plan(name), "[1,2]"));
        }
        rejected(TYPE, () -> encode(plan("arrayList"), new LinkedList<>(List.of(1L))));
        rejected(TYPE, () -> encode(plan("list"), List.of(1)));
        rejected(TYPE, () -> encode(plan("map"), Collections.singletonMap(null, 1L)));
        rejected(TYPE, () -> encode(plan("map"), Map.of(1, 2L)));
    }

    @Test
    void iteratorDoesNotUseSizeHintsOrReadBeyondBudgetAndDuplicateMapKeySkipsValue() throws Exception {
        AtomicInteger retrieved = new AtomicInteger();
        List<Long> source = new AbstractList<>() {
            @Override public int size() { throw new AssertionError("size hint"); }
            @Override public Long get(int index) { throw new AssertionError("indexed read"); }
            @Override public Iterator<Long> iterator() {
                return new Iterator<>() {
                    @Override public boolean hasNext() { return retrieved.get() < 3; }
                    @Override public Long next() { return (long) retrieved.incrementAndGet(); }
                };
            }
        };
        var limited = new StructureLimits(1, 2, 8, 10, 32);
        rejected(LIMIT, () -> encode(new JsonValueCodec(limited), limited, plan("list"), source, 100, new Capacity(200)));
        assertEquals(2, retrieved.get());
        var seenValues = new AtomicInteger();
        Map<String, Long> repeated = new AbstractMap<>() {
            @Override public Set<Entry<String, Long>> entrySet() {
                return new AbstractSet<>() {
                    @Override public int size() { throw new AssertionError("size hint"); }
                    @Override public Iterator<Entry<String, Long>> iterator() {
                        return List.<Entry<String, Long>>of(new SimpleEntry<>("same", null) {
                            @Override public Long getValue() { seenValues.incrementAndGet(); return null; }
                        }, new SimpleEntry<>("same", 2L) {
                            @Override public Long getValue() { throw new AssertionError("duplicate value read"); }
                        }).iterator();
                    }
                };
            }
        };
        rejected(SHAPE, () -> encode(plan("map"), repeated));
        assertEquals(1, seenValues.get());
    }
}
