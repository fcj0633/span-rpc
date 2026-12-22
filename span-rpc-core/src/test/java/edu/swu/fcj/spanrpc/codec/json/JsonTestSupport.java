package edu.swu.fcj.spanrpc.codec.json;

import edu.swu.fcj.spanrpc.codec.*;
import edu.swu.fcj.spanrpc.model.*;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static edu.swu.fcj.spanrpc.codec.Operation.Direction.*;
import static org.junit.jupiter.api.Assertions.*;

final class JsonTestSupport {
    static final StructureLimits DEFAULTS = StructureLimits.defaults();
    static final JsonValueCodec CODEC = new JsonValueCodec(DEFAULTS);
    static final int MAX_BODY = 1 << 20;

    static final class Capacity implements ByteCapacity {
        private final long maximum;
        private long used, peak;
        private int acquired, released;
        Capacity(long maximum) { this.maximum = maximum; }

        @Override
        public synchronized Reservation tryAcquire(int bytes) {
            if (bytes > maximum - used) return null;
            used += bytes;
            peak = Math.max(peak, used);
            acquired++;
            return new Reservation() {
                private boolean done;
                @Override public void release() {
                    synchronized (Capacity.this) {
                        assertFalse(done, "duplicate release");
                        done = true;
                        used -= bytes;
                        released++;
                    }
                }
            };
        }

        synchronized long used() { return used; }
        synchronized long peak() { return peak; }
        synchronized int acquired() { return acquired; }
        synchronized void empty() {
            assertEquals(0, used);
            assertEquals(acquired, released);
        }
    }

    static Map<ServiceMethod, PlanEntry> prepare(MethodCatalog catalog) {
        return new PlanPreparer().prepare(catalog, PrepareLimits.defaults(), DEFAULTS);
    }

    static ServiceMethod method(MethodCatalog catalog, String name) {
        return catalog.entries().values().stream().filter(m -> m.signature().methodName().equals(name)).findFirst().orElseThrow();
    }

    static MethodPlan plan(MethodCatalog catalog, Map<ServiceMethod, PlanEntry> entries, String name) {
        return assertInstanceOf(PlanEntry.Ready.class, entries.get(method(catalog, name))).plan();
    }

    static Operation operation(StructureLimits limits, int body, Operation.Direction direction) {
        return new Operation(limits, body, direction, () -> {});
    }

    static byte[] encode(JsonValueCodec codec, StructureLimits limits, MethodPlan plan, Object value,
                         int body, Capacity capacity) throws CodecFailure {
        var op = operation(limits, body, WRITE_VALUE);
        try (var sealed = BoundedSink.encode(op, capacity, out -> codec.writeValue(plan, value, out, op))) {
            // 仅测试复制，生产载体保留原 backing。
            byte[] bytes = new byte[sealed.length()];
            sealed.readOnlyBytes().get(bytes);
            return bytes;
        }
    }

    static byte[] encode(MethodPlan plan, Object value) throws CodecFailure {
        var capacity = new Capacity(2L * MAX_BODY);
        try {
            return encode(CODEC, DEFAULTS, plan, value, MAX_BODY, capacity);
        } finally {
            capacity.empty();
        }
    }

    static Object decode(JsonValueCodec codec, StructureLimits limits, MethodPlan plan, byte[] data, int body)
            throws CodecFailure {
        var op = operation(limits, body, READ_VALUE);
        try (var input = new BoundedInput(op, data, 0, data.length)) {
            Object value = codec.readValue(plan, input.stream(), op);
            assertEquals(0, input.remaining());
            return value;
        }
    }

    static Object decode(MethodPlan plan, byte[] data) throws CodecFailure {
        return decode(CODEC, DEFAULTS, plan, data, MAX_BODY);
    }

    static Object decode(MethodPlan plan, String json) throws CodecFailure {
        return decode(plan, utf8(json));
    }

    static byte[] arguments(JsonValueCodec codec, StructureLimits limits, MethodPlan plan, Object[] args, int body)
            throws CodecFailure {
        var capacity = new Capacity(2L * body);
        var op = operation(limits, body, WRITE_ARGUMENTS);
        try (var sealed = BoundedSink.encode(op, capacity, out -> codec.writeArguments(plan, args, out, op))) {
            byte[] bytes = new byte[sealed.length()];
            sealed.readOnlyBytes().get(bytes);
            return bytes;
        } finally {
            capacity.empty();
        }
    }

    static Object[] readArguments(JsonValueCodec codec, StructureLimits limits, MethodPlan plan, byte[] data)
            throws CodecFailure {
        var op = operation(limits, MAX_BODY, READ_ARGUMENTS);
        try (var input = new BoundedInput(op, data, 0, data.length)) {
            Object[] result = codec.readArguments(plan, input.stream(), op);
            assertEquals(0, input.remaining());
            return result;
        }
    }

    static byte[] utf8(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    static void rejected(org.junit.jupiter.api.function.Executable action) {
        CodecFailure failure = assertThrows(CodecFailure.class, action);
        assertNull(failure.getCause());
        assertTrue(failure.getMessage().length() < 512);
    }

    static void rejected(CodecFailure.Reason expected, org.junit.jupiter.api.function.Executable action) {
        CodecFailure failure = assertThrows(CodecFailure.class, action);
        assertEquals(expected, failure.reason());
        assertNull(failure.getCause());
    }
}
