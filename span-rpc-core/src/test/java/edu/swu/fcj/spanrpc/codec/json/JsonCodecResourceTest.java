package edu.swu.fcj.spanrpc.codec.json;

import com.fasterxml.jackson.core.util.BufferRecycler;
import com.fasterxml.jackson.core.util.RecyclerPool;
import edu.swu.fcj.spanrpc.codec.*;
import edu.swu.fcj.spanrpc.model.*;
import org.junit.jupiter.api.Test;

import java.io.*;
import java.lang.management.ManagementFactory;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;
import static edu.swu.fcj.spanrpc.codec.Operation.Direction.*;
import static edu.swu.fcj.spanrpc.codec.json.JsonTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

public class JsonCodecResourceTest {
    public static class Bean {
        private String value;
        public String getValue() { return value; }
        public void setValue(String value) { this.value = value; }
    }
    public interface Api {
        String text();
        List<String> texts();
        Bean bean();
        int[] numbers();
        byte[] binary();
        Map<String, byte[]> map(Map<String, byte[]> values);
        JsonBeanTest.Node node();
    }

    private final MethodCatalog catalog = MethodCatalog.inspect(Api.class);
    private final Map<ServiceMethod, PlanEntry> entries = prepare(catalog);
    private MethodPlan plan(String name) { return JsonTestSupport.plan(catalog, entries, name); }

    /** 仅观测实际租还，不把租用峰当作完整库堆峰。 */
    private static final class ObservedPool implements RecyclerPool<BufferRecycler> {
        private int acquired, released, active, peak, returned;

        @Override public synchronized BufferRecycler acquirePooled() {
            acquired++;
            return new ObservedRecycler(this);
        }
        @Override public synchronized void releasePooled(BufferRecycler value) { released++; }

        synchronized void rent(int size) {
            active += size;
            peak = Math.max(peak, active);
        }
        synchronized void giveBack(int original, int actual) {
            active -= original;
            returned = Math.max(returned, actual);
            assertTrue(active >= 0);
        }
        synchronized void empty() {
            assertEquals(0, active);
            assertEquals(acquired, released);
        }

        synchronized void report(String label) {
            empty();
            System.out.printf("SER-03 %s recycler rentPeak=%d maxReturned=%d acquired/released=%d/%d%n",
                    label, peak, returned, acquired, released);
        }
    }

    private static final class ObservedRecycler extends BufferRecycler {
        private final ObservedPool pool;
        private final int[] byteRents = new int[4], charRents = new int[4];
        ObservedRecycler(ObservedPool pool) { this.pool = pool; }

        @Override public byte[] allocByteBuffer(int index, int size) {
            byte[] bytes = super.allocByteBuffer(index, size);
            byteRents[index] = bytes.length;
            pool.rent(bytes.length);
            return bytes;
        }
        @Override public char[] allocCharBuffer(int index, int size) {
            char[] chars = super.allocCharBuffer(index, size);
            charRents[index] = 2 * chars.length;
            pool.rent(2 * chars.length);
            return chars;
        }
        @Override public void releaseByteBuffer(int index, byte[] bytes) {
            if (bytes != null) {
                pool.giveBack(byteRents[index], bytes.length);
                byteRents[index] = 0;
            }
            super.releaseByteBuffer(index, bytes);
        }
        @Override public void releaseCharBuffer(int index, char[] chars) {
            if (chars != null) {
                pool.giveBack(charRents[index], 2 * chars.length);
                charRents[index] = 0;
            }
            super.releaseCharBuffer(index, chars);
        }
    }

    @Test
    void actualLongTextFieldNameBinaryAndSegmentedArrayWorkspaceReturnsOnSuccessAndFailure() throws Exception {
        var shortPool = new ObservedPool();
        var shortCodec = new JsonValueCodec(DEFAULTS, shortPool);
        assertEquals("ok", decode(shortCodec, DEFAULTS, plan("text"), utf8("\"ok\""), MAX_BODY));
        shortPool.report("short-read");

        var longPool = new ObservedPool();
        var codec = new JsonValueCodec(DEFAULTS, longPool);
        String longText = "中".repeat(65536);
        var capacity = new Capacity(2L * MAX_BODY);
        byte[] wire = encode(codec, DEFAULTS, plan("text"), longText, MAX_BODY, capacity);
        capacity.empty();
        assertEquals(longText, decode(codec, DEFAULTS, plan("text"), wire, MAX_BODY));
        longPool.report("max-text-read-write");
        System.out.printf("SER-03 max-text body=%d outputPeak=%d%n", wire.length, capacity.peak());

        var overPool = new ObservedPool();
        var overCodec = new JsonValueCodec(DEFAULTS, overPool);
        rejected(LIMIT, () -> decode(overCodec, DEFAULTS, plan("text"), utf8("\"" + "x".repeat(65537) + "\""), MAX_BODY));
        rejected(LIMIT, () -> encode(overCodec, DEFAULTS, plan("text"), "x".repeat(65537), MAX_BODY, capacity));
        capacity.empty();
        overPool.report("over-text");

        var fieldPool = new ObservedPool();
        var fieldCodec = new JsonValueCodec(DEFAULTS, fieldPool);
        rejected(SHAPE, () -> decode(fieldCodec, DEFAULTS, plan("bean"), utf8("{\"" + "f".repeat(65536) + "\":null}"), MAX_BODY));
        rejected(LIMIT, () -> decode(fieldCodec, DEFAULTS, plan("bean"), utf8("{\"" + "f".repeat(65537) + "\":null}"), MAX_BODY));
        fieldPool.report("max-and-over-field");

        var blockPool = new ObservedPool();
        var blockCodec = new JsonValueCodec(DEFAULTS, blockPool);
        byte[] binary = new byte[4096];
        int[] array = new int[4096];
        Arrays.fill(binary, (byte) 0xFF);
        for (int i = 0; i < array.length; i++) array[i] = i;
        byte[] binaryWire = encode(blockCodec, DEFAULTS, plan("binary"), binary, MAX_BODY, capacity);
        assertArrayEquals(binary, (byte[]) decode(blockCodec, DEFAULTS, plan("binary"), binaryWire, MAX_BODY));
        byte[] arrayWire = encode(blockCodec, DEFAULTS, plan("numbers"), array, MAX_BODY, capacity);
        assertArrayEquals(array, (int[]) decode(blockCodec, DEFAULTS, plan("numbers"), arrayWire, MAX_BODY));
        rejected(LIMIT, () -> decode(blockCodec, DEFAULTS, plan("numbers"), utf8("[" + "0,".repeat(4096) + "0]"), MAX_BODY));
        capacity.empty();
        blockPool.report("binary-and-segmented");

        // 已预热固定路径；线程分配字节仅作为分配量观察，非存活峰。
        if (ManagementFactory.getThreadMXBean() instanceof com.sun.management.ThreadMXBean allocation
                && allocation.isThreadAllocatedMemorySupported() && allocation.isThreadAllocatedMemoryEnabled()) {
            long thread = Thread.currentThread().threadId();
            for (var sample : List.of(Map.entry("text", wire), Map.entry("numbers", arrayWire), Map.entry("binary", binaryWire))) {
                long before = allocation.getThreadAllocatedBytes(thread);
                Object decoded = decode(blockCodec, DEFAULTS, plan(sample.getKey()), sample.getValue(), MAX_BODY);
                long after = allocation.getThreadAllocatedBytes(thread);
                assertNotNull(decoded);
                System.out.printf("SER-03 %s allocated bytes (single read)=%d%n", sample.getKey(), after - before);
            }
            blockPool.empty();
        }
    }

    @Test
    void checkedBodyExactBoundAndRealGeneratorCloseFailureDoNotPublishOrLeak() throws Exception {
        var pool = new ObservedPool();
        var codec = new JsonValueCodec(DEFAULTS, pool);
        var capacity = new Capacity(100);
        byte[] exact = encode(codec, DEFAULTS, plan("text"), "hello", 7, capacity);
        assertArrayEquals(utf8("\"hello\""), exact);
        rejected(LIMIT, () -> encode(codec, DEFAULTS, plan("text"), "hello", 6, capacity));
        rejected(LIMIT, () -> decode(codec, DEFAULTS, plan("text"), exact, 6));
        assertEquals("hello", decode(codec, DEFAULTS, plan("text"), exact, 7));
        capacity.empty();
        pool.report("exact-body-and-generator-close");

        var huge = "PRIVATE_MARKER_" + "x".repeat(2000);
        var failure = assertThrows(CodecFailure.class, () -> decode(codec, DEFAULTS, plan("text"), utf8(huge), MAX_BODY));
        assertFalse(failure.getMessage().contains("PRIVATE_MARKER"));
        assertNull(failure.getCause());
        pool.empty();
    }

    @Test
    void fullOneMiBJsonBodyAndOneByteLessUseActualGrowthAndRelease() throws Exception {
        var pool = new ObservedPool();
        var codec = new JsonValueCodec(DEFAULTS, pool);
        var capacity = new Capacity(2L * MAX_BODY);
        var values = new ArrayList<String>(Collections.nCopies(15, "x".repeat(65536)));
        // 16个字符串的引号、分隔符及数组括号共49字节。
        values.add("y".repeat(MAX_BODY - 15 * 65536 - 49));
        byte[] wire = encode(codec, DEFAULTS, plan("texts"), values, MAX_BODY, capacity);
        assertEquals(MAX_BODY, wire.length);
        assertEquals(1_572_864, capacity.peak());
        assertEquals(values, decode(codec, DEFAULTS, plan("texts"), wire, MAX_BODY));
        rejected(LIMIT, () -> encode(codec, DEFAULTS, plan("texts"), values, MAX_BODY - 1, capacity));
        rejected(LIMIT, () -> decode(codec, DEFAULTS, plan("texts"), wire, MAX_BODY - 1));
        capacity.empty();
        pool.report("full-1MiB-and-one-less");
        System.out.printf("SER-03 full body=%d outputPeak=%d%n", wire.length, capacity.peak());
    }

    @Test
    void combinedActualVectorMapBinaryBudgetExactAndOneLess() throws Exception {
        var plan = plan("map");
        var limits = new StructureLimits(3, 3, 7, 4, 32);
        var codec = new JsonValueCodec(limits);
        var input = new Object[]{Map.of("a", new byte[]{1,2,3})};
        byte[] wire = arguments(codec, limits, plan, input, 30);
        assertArrayEquals(utf8("[[\"a\",\"AQID\"]]"), wire);
        var decoded = readArguments(codec, limits, plan, wire);
        assertArrayEquals(new byte[]{1,2,3}, (byte[]) ((Map<?, ?>) decoded[0]).get("a"));
        for (var smaller : List.of(new StructureLimits(2, 3, 7, 4, 32),
                new StructureLimits(3, 2, 7, 4, 32), new StructureLimits(3, 3, 6, 4, 32),
                new StructureLimits(3, 3, 7, 3, 32))) {
            var limited = new JsonValueCodec(smaller);
            rejected(LIMIT, () -> arguments(limited, smaller, plan, input, 30));
            rejected(LIMIT, () -> readArguments(limited, smaller, plan, wire));
        }
    }

    @Test
    void strictReaderAcrossPhysicalSliceAndShortReadsDoesNotCloseBorrowedSource() throws Exception {
        String text = "中文\uD83D\uDE03\uD800";
        byte[] wire = utf8("\"中文\uD83D\uDE03\\uD800\"");
        byte[] backing = new byte[wire.length + 4];
        Arrays.fill(backing, (byte) 0xFF);
        System.arraycopy(wire, 0, backing, 2, wire.length);
        for (int chunk : List.of(1, 2, 3, 7)) {
            var op = operation(DEFAULTS, wire.length, READ_VALUE);
            try (var input = new BoundedInput(op, backing, 2, wire.length)) {
                var shortReads = new FilterInputStream(input.stream()) {
                    @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                        return super.read(bytes, offset, Math.min(length, chunk));
                    }
                    @Override public void close() { fail("borrowed source closed"); }
                };
                assertEquals(text, CODEC.readValue(plan("text"), shortReads, op));
                assertEquals(0, input.remaining());
            }
        }
    }

    @Test
    void realRecursiveDepthStopAndConcurrentFaultRecoveryUseSharedFactory() throws Exception {
        var head = new JsonBeanTest.Node();
        var tail = head;
        for (int i = 1; i < 32; i++) {
            var next = new JsonBeanTest.Node();
            tail.setLeft(next);
            tail = next;
        }
        byte[] deep = encode(plan("node"), head);
        assertNotNull(decode(plan("node"), deep));
        var depth31 = new StructureLimits(31, 4096, 16384, 65536, 32);
        rejected(LIMIT, () -> decode(new JsonValueCodec(depth31), depth31, plan("node"), deep, MAX_BODY));
        tail.setLeft(new JsonBeanTest.Node());
        rejected(LIMIT, () -> encode(plan("node"), head));

        var maxDepth = new StructureLimits(64, 4096, 16384, 65536, 32);
        var deepCodec = new JsonValueCodec(maxDepth);
        var at64 = new JsonBeanTest.Node();
        var cursor = at64;
        for (int i = 1; i < 64; i++) {
            var next = new JsonBeanTest.Node();
            cursor.setLeft(next);
            cursor = next;
        }
        var deepCapacity = new Capacity(2L * MAX_BODY);
        byte[] atBoundary = encode(deepCodec, maxDepth, plan("node"), at64, MAX_BODY, deepCapacity);
        assertNotNull(decode(deepCodec, maxDepth, plan("node"), atBoundary, MAX_BODY));
        cursor.setLeft(new JsonBeanTest.Node());
        rejected(LIMIT, () -> encode(deepCodec, maxDepth, plan("node"), at64, MAX_BODY, deepCapacity));
        deepCapacity.empty();
        assertThrows(IllegalArgumentException.class, () -> new JsonValueCodec(new StructureLimits(65, 4096, 16384, 65536, 32)));

        var pool = new ObservedPool();
        var codec = new JsonValueCodec(DEFAULTS, pool);
        var capacity = new Capacity(4L * 4096);
        var checks = new AtomicInteger();
        var stopped = new Operation(DEFAULTS, 4096, WRITE_VALUE, () -> {
            if (checks.incrementAndGet() >= 8) throw new CodecFailure(STOPPED, WRITE_VALUE);
        });
        rejected(STOPPED, () -> BoundedSink.encode(stopped, capacity, out -> codec.writeValue(plan("text"), "value", out, stopped)));
        capacity.empty();
        pool.empty();
        checks.set(0);
        var readStopped = new Operation(DEFAULTS, 4096, READ_VALUE, () -> {
            if (checks.incrementAndGet() >= 8) throw new CodecFailure(STOPPED, READ_VALUE);
        });
        byte[] stoppedWire = utf8("\"value\"");
        try (var input = new BoundedInput(readStopped, stoppedWire, 0, stoppedWire.length)) {
            rejected(STOPPED, () -> codec.readValue(plan("text"), input.stream(), readStopped));
        }
        pool.empty();

        try (var executor = Executors.newFixedThreadPool(4)) {
            var workers = new ArrayList<Callable<Void>>();
            for (int i = 0; i < 4; i++) workers.add(() -> {
                for (int j = 0; j < 100; j++) {
                    rejected(() -> decode(codec, DEFAULTS, plan("text"), utf8("\"valid\" []"), 4096));
                    byte[] bytes = encode(codec, DEFAULTS, plan("text"), "ok", 4096, capacity);
                    assertEquals("ok", decode(codec, DEFAULTS, plan("text"), bytes, 4096));
                }
                return null;
            });
            for (var result : executor.invokeAll(workers, 30, TimeUnit.SECONDS)) result.get();
        }
        capacity.empty();
        pool.report("400 concurrent bad/valid pairs");
        System.out.printf("SER-03 concurrent outputPeak=%d reservations=%d%n", capacity.peak(), capacity.acquired());
    }
}
