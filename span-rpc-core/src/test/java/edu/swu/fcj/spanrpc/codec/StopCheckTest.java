package edu.swu.fcj.spanrpc.codec;

import edu.swu.fcj.spanrpc.codec.json.JsonValueCodec;
import edu.swu.fcj.spanrpc.model.MethodCatalog;
import edu.swu.fcj.spanrpc.time.Deadline;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;
import static edu.swu.fcj.spanrpc.codec.Operation.Direction.*;
import static org.junit.jupiter.api.Assertions.*;

public class StopCheckTest {
    @Test
    void factoryChecksDirectionAndPreservesExistingLambdaContract() throws Exception {
        assertThrows(NullPointerException.class, () -> StopCheck.forOperation(null, WRITE_VALUE));
        assertThrows(NullPointerException.class, () -> StopCheck.forOperation(() -> false, null));
        var check = StopCheck.forOperation(() -> true, READ_ERROR);
        var stopped = assertThrows(CodecFailure.class, check::checkpoint);
        assertEquals(STOPPED, stopped.reason());
        assertEquals(READ_ERROR, stopped.direction());
        var old = new Operation(StructureLimits.defaults(), 1, READ_VALUE, () -> {});
        assertDoesNotThrow(old::checkpoint);
    }

    @Test
    void deadlineAndRevocationStopActualCarriersAndPreserveFirstFailure() throws Exception {
        var clock = new AtomicLong();
        var deadline = Deadline.afterMillis(clock::get, 2);
        var held = new AtomicInteger();
        ByteCapacity capacity = bytes -> { held.addAndGet(bytes); return () -> held.addAndGet(-bytes); };
        var write = new Operation(StructureLimits.defaults(), 4096, WRITE_VALUE,
                StopCheck.forOperation(deadline::expired, WRITE_VALUE));
        var stopped = assertThrows(CodecFailure.class, () -> BoundedSink.encode(write, capacity, out -> {
            out.write(1);
            assertTrue(held.get() > 0);
            clock.set(2_000_000);
            out.write(2);
        }));
        assertEquals(STOPPED, stopped.reason());
        assertEquals(0, held.get());
        assertEquals(STOPPED, assertThrows(CodecFailure.class, write::checkpoint).reason());

        var revoked = new AtomicBoolean();
        var read = new Operation(StructureLimits.defaults(), 1, READ_VALUE,
                StopCheck.forOperation(revoked::get, READ_VALUE));
        try (var input = new BoundedInput(read, new byte[]{1}, 0, 1)) {
            revoked.set(true);
            assertEquals(STOPPED, assertThrows(CodecFailure.class, () -> input.stream().read()).reason());
            revoked.set(false);
            assertEquals(STOPPED, assertThrows(CodecFailure.class, read::checkpoint).reason());
        }
    }

    @Test
    void unexpectedCheckerRuntimeAndErrorKeepExistingFailureContract() {
        var broken = new Operation(StructureLimits.defaults(), 1, READ_VALUE,
                StopCheck.forOperation(() -> { throw new IllegalStateException(); }, READ_VALUE));
        assertEquals(INTERNAL, assertThrows(CodecFailure.class, broken::checkpoint).reason());
        var fatal = new AssertionError("fatal");
        var operation = new Operation(StructureLimits.defaults(), 1, READ_VALUE,
                StopCheck.forOperation(() -> { throw fatal; }, READ_VALUE));
        assertSame(fatal, assertThrows(AssertionError.class, operation::checkpoint));
    }

    public interface Api { Bean value(); }

    public static class Bean {
        private Runnable onGet = () -> {};
        public Bean() {}
        public String getText() { onGet.run(); return "text"; }
        public void setText(String value) {}
    }

    @Test
    void actualJsonCodecChecksDeadlineAfterAccessorAndReleasesCapacity() throws Exception {
        var limits = StructureLimits.defaults();
        var catalog = MethodCatalog.inspect(Api.class);
        var method = catalog.entries().values().iterator().next();
        var plan = assertInstanceOf(PlanEntry.Ready.class,
                new PlanPreparer().prepare(catalog, PrepareLimits.defaults(), limits).get(method)).plan();
        var codec = new JsonValueCodec(limits);
        var clock = new AtomicLong();
        var held = new AtomicInteger();
        ByteCapacity capacity = bytes -> { held.addAndGet(bytes); return () -> held.addAndGet(-bytes); };
        var deadline = Deadline.afterMillis(clock::get, 1);
        var op = new Operation(limits, 4096, WRITE_VALUE, StopCheck.forOperation(deadline::expired, WRITE_VALUE));
        var bean = new Bean();
        bean.onGet = () -> clock.set(1_000_000);
        assertEquals(STOPPED, assertThrows(CodecFailure.class, () -> BoundedSink.encode(op, capacity,
                out -> codec.writeValue(plan, bean, out, op))).reason());
        assertEquals(0, held.get());

        var fresh = Deadline.afterMillis(clock::get, 1);
        var next = new Operation(limits, 4096, WRITE_VALUE, StopCheck.forOperation(fresh::expired, WRITE_VALUE));
        try (var body = BoundedSink.encode(next, capacity, out -> codec.writeValue(plan, new Bean(), out, next))) {
            assertTrue(body.length() > 0);
        }
        assertEquals(0, held.get());
    }
}
