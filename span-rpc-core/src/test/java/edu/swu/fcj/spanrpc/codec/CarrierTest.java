package edu.swu.fcj.spanrpc.codec;

import org.junit.jupiter.api.Test;
import java.io.*;
import java.nio.ReadOnlyBufferException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;
import static edu.swu.fcj.spanrpc.codec.Operation.Direction.*;
import static edu.swu.fcj.spanrpc.codec.OperationTest.*;
import static org.junit.jupiter.api.Assertions.*;

class CarrierTest {
    /** 有限本地测试配额；生产实例协调者留后续集成。 */
    static final class Ledger implements ByteCapacity {
        private final long maximum;
        private long used, peak;
        private int acquired, released, rejected;
        private final List<Integer> capacities = new ArrayList<>();

        Ledger(long maximum) { this.maximum = maximum; }

        @Override
        public synchronized Reservation tryAcquire(int bytes) {
            assertTrue(bytes > 0);
            if (bytes > maximum - used) {
                rejected++;
                return null;
            }
            used += bytes;
            peak = Math.max(peak, used);
            acquired++;
            capacities.add(bytes);
            return new Reservation() {
                private boolean done;
                @Override public void release() {
                    synchronized (Ledger.this) {
                        assertFalse(done, "duplicate release");
                        done = true;
                        used -= bytes;
                        released++;
                        assertTrue(used >= 0);
                    }
                }
            };
        }

        synchronized long used() { return used; }
        synchronized long peak() { return peak; }
        synchronized int acquired() { return acquired; }
        synchronized int released() { return released; }
        synchronized int rejected() { return rejected; }
        synchronized List<Integer> capacities() { return List.copyOf(capacities); }

        synchronized void assertEmpty() {
            assertEquals(0, used);
            assertEquals(acquired, released);
        }
    }

    @Test
    void inputExposesOnlyCurrentSliceAndBorrowedCloseKeepsOriginalCapacity() throws Exception {
        byte[] frame = {99, 98, 10, 20, 30, 40, 97, 96};
        var ledger = new Ledger(frame.length);
        var original = ledger.tryAcquire(frame.length);
        assertNotNull(original);
        try {
            var input = new BoundedInput(operation(READ_ARGUMENTS, 4, StructureLimits.defaults()), frame, 2, 4);
            InputStream view = input.stream();
            assertEquals(4, view.available());
            assertEquals(10, view.read());
            assertEquals(0, view.skip(-1));
            byte[] target = {77, 77, 77, 77, 77};
            assertEquals(3, view.read(target, 1, 4));
            assertArrayEquals(new byte[]{77,20,30,40,77}, target);
            assertEquals(0, input.remaining());
            assertEquals(-1, view.read());
            assertEquals(-1, view.read(target, 0, target.length));
            assertEquals(0, view.read(target, target.length, 0));
            assertEquals(0, view.skip(Long.MAX_VALUE));
            view.close();
            assertEquals(8, ledger.used());
            input.close();
            assertEquals(8, ledger.used());
            expect(INTERNAL, view::read);
        } finally {
            original.release();
        }
        ledger.assertEmpty();

        try (var input = new BoundedInput(operation(READ_VALUE, 3, StructureLimits.defaults()), frame, 2, 3)) {
            assertEquals(3, input.stream().skip(Long.MAX_VALUE));
            assertEquals(0, input.remaining());
        }
        try (var empty = new BoundedInput(operation(READ_ERROR, 0, StructureLimits.defaults()), frame, frame.length, 0)) {
            assertEquals(-1, empty.stream().read());
        }
        expect(LIMIT, () -> new BoundedInput(operation(READ_VALUE, 3, StructureLimits.defaults()), frame, 2, 4));
        assertThrows(IndexOutOfBoundsException.class,
                () -> new BoundedInput(operation(READ_VALUE, 4, StructureLimits.defaults()), frame, Integer.MAX_VALUE, 4));
        assertThrows(IndexOutOfBoundsException.class,
                () -> new BoundedInput(operation(READ_VALUE, 4, StructureLimits.defaults()), frame, 1, Integer.MAX_VALUE));
    }

    @Test
    void stoppedInputNeverAdvancesBeyondLastSuccessfulRead() throws Exception {
        AtomicBoolean stopped = new AtomicBoolean();
        var op = new Operation(StructureLimits.defaults(), 3, READ_VALUE, () -> {
            if (stopped.get()) throw new CodecFailure(STOPPED, READ_VALUE);
        });
        try (var input = new BoundedInput(op, new byte[]{1, 2, 3}, 0, 3)) {
            assertEquals(1, input.stream().read());
            stopped.set(true);
            expect(STOPPED, () -> input.stream().read(new byte[2]));
            assertEquals(2, input.remaining());
        }
    }

    @Test
    void smallBodyIsSealedWithoutTrimmingAndBorrowedCloseCannotRelease() throws Exception {
        var ledger = new Ledger(4096);
        var retained = new AtomicReference<OutputStream>();
        byte[] data = new byte[75];
        Arrays.fill(data, (byte) 19);
        try (var sealed = BoundedSink.encode(writing(1 << 20), ledger, out -> {
            retained.set(out);
            out.write(data);
            out.flush();
            out.close();
            assertEquals(4096, ledger.used());
        })) {
            assertEquals(75, sealed.length());
            assertEquals(4096, sealed.capacity());
            assertEquals(4096, ledger.used());
            assertEquals(List.of(4096), ledger.capacities());
            var bytes = sealed.readOnlyBytes();
            assertEquals(75, bytes.remaining());
            assertEquals(75, bytes.capacity());
            assertThrows(ReadOnlyBufferException.class, () -> bytes.put(0, (byte) 1));
            byte[] restored = new byte[75];
            bytes.get(restored);
            assertArrayEquals(data, restored);
            expect(INTERNAL, () -> retained.get().write(9));
        }
        ledger.assertEmpty();
    }

    @Test
    void growthRequiresFullOverlapAndPreservesEveryWrittenByte() throws Exception {
        byte[] content = new byte[8192];
        for (int i = 0; i < content.length; i++) content[i] = (byte) i;
        var exact = new Ledger(12_288);
        try (var body = BoundedSink.encode(writing(8192), exact, out -> {
            out.write(content, 0, 4096);
            out.write(content, 4096, 4096);
        })) {
            assertEquals(8192, body.length());
            assertEquals(8192, body.capacity());
            assertEquals(8192, exact.used());
            assertEquals(12_288, exact.peak());
            assertEquals(List.of(4096, 8192), exact.capacities());
            assertEquals(1, exact.released());
            byte[] restored = new byte[8192];
            body.readOnlyBytes().get(restored);
            assertArrayEquals(content, restored);
        }
        exact.assertEmpty();

        var shortBudget = new Ledger(12_287);
        AtomicInteger allocations = new AtomicInteger();
        expect(RESOURCE, () -> BoundedSink.encode(writing(8192), shortBudget,
                out -> {
                    out.write(content, 0, 4096);
                    out.write(1);
                }, capacity -> {
                    allocations.incrementAndGet();
                    return new byte[capacity];
                }));
        assertEquals(1, allocations.get());
        assertEquals(4096, shortBudget.peak());
        assertEquals(1, shortBudget.rejected());
        shortBudget.assertEmpty();

        var large = new Ledger(2L << 20);
        try (var body = BoundedSink.encode(writing(1 << 20), large, out -> {
            byte[] block = new byte[4096];
            for (int i = 0; i < 256; i++) out.write(block);
        })) {
            assertEquals(1 << 20, body.length());
            assertEquals(1 << 20, body.capacity());
            assertEquals(1_572_864, large.peak());
            assertEquals(1 << 20, large.used());
        }
        large.assertEmpty();
        System.out.printf("SER-02 output overlap=%d, one-less peak=%d, full1MiB peak=%d%n",
                exact.peak(), shortBudget.peak(), large.peak());
    }

    @Test
    void bodyLimitsAndIntegerBoundariesRejectBeforeGrowthOrPartialBlock() throws Exception {
        var zero = new Ledger(0);
        try (var body = BoundedSink.encode(writing(0), zero, out -> out.write(new byte[0]))) {
            assertEquals(0, body.length());
            assertEquals(0, body.capacity());
            assertEquals(0, zero.acquired());
        }
        zero.assertEmpty();
        expect(LIMIT, () -> BoundedSink.encode(writing(0), zero, out -> out.write(1)));
        zero.assertEmpty();

        var ledger = new Ledger(4096);
        expect(LIMIT, () -> BoundedSink.encode(writing(5), ledger, out -> {
            out.write(new byte[]{1, 2, 3});
            // Even if the adapter catches a limit violation, it cannot seal the partial result.
            expect(LIMIT, () -> out.write(new byte[]{4, 5, 6}));
        }));
        assertEquals(List.of(5), ledger.capacities());
        ledger.assertEmpty();
        expect(INTERNAL, () -> BoundedSink.encode(writing(5), ledger, out -> out.write(new byte[1], Integer.MAX_VALUE, 1)));
        ledger.assertEmpty();
        assertEquals(Integer.MAX_VALUE, BoundedSink.nextCapacity(Integer.MAX_VALUE, 1_500_000_000, 1_500_000_001));
        assertEquals(5000, BoundedSink.nextCapacity(5000, 4096, 4097));
    }

    @Test
    void initialAndGrowthAllocationFailuresRollBackOnlyObtainedPermits() {
        var stoppedBeforeAllocation = new Ledger(4096);
        var stopped = new AtomicBoolean();
        var stopOp = new Operation(StructureLimits.defaults(), 4096, WRITE_VALUE, () -> {
            if (stopped.get()) throw new CodecFailure(STOPPED, WRITE_VALUE);
        });
        expect(STOPPED, () -> BoundedSink.encode(stopOp, bytes -> {
            var permit = stoppedBeforeAllocation.tryAcquire(bytes);
            stopped.set(true);
            return permit;
        }, out -> fail("writer called"), capacity -> fail("allocated after stop")));
        assertEquals(1, stoppedBeforeAllocation.acquired());
        stoppedBeforeAllocation.assertEmpty();

        var initial = new Ledger(4096);
        expect(INTERNAL, () -> BoundedSink.encode(writing(8192), initial, out -> fail("writer called"),
                capacity -> { throw new IllegalStateException("injected allocation failure"); }));
        assertEquals(1, initial.acquired());
        initial.assertEmpty();

        var growth = new Ledger(12_288);
        expect(INTERNAL, () -> BoundedSink.encode(writing(8192), growth, out -> {
            out.write(new byte[4096]);
            out.write(1);
        }, capacity -> {
            if (capacity == 8192) {
                assertEquals(12_288, growth.used());
                throw new IllegalStateException("injected allocation failure");
            }
            return new byte[capacity];
        }));
        assertEquals(2, growth.acquired());
        growth.assertEmpty();

        // 注入 Error，仅验证 finally 清理和致命错误传播，不制造实际堆耗尽。
        var fatal = new Ledger(12_288);
        assertThrows(OutOfMemoryError.class, () -> BoundedSink.encode(writing(8192), fatal, out -> {
            out.write(new byte[4096]);
            out.write(1);
        }, capacity -> {
            if (capacity == 8192) throw new OutOfMemoryError("injected");
            return new byte[capacity];
        }));
        fatal.assertEmpty();
    }

    @Test
    void adapterFlushCloseFailureOrStopAfterWriteNeverReturnsSealedBody() {
        var ledger = new Ledger(4096);
        var exception = assertThrows(CodecFailure.class, () -> BoundedSink.encode(writing(4096), ledger, out -> {
            try (var wrapper = new FilterOutputStream(out) {
                @Override public void close() throws IOException {
                    super.close();
                    throw new IOException("SECRET_FROM_ADAPTER");
                }
            }) {
                wrapper.write(1);
            }
        }));
        assertEquals(IO, exception.reason());
        assertFalse(exception.getMessage().contains("SECRET_FROM_ADAPTER"));
        ledger.assertEmpty();
        expect(IO, () -> BoundedSink.encode(writing(4096), ledger, out -> {
            out.write(1);
            throw new IOException("flush error");
        }));
        ledger.assertEmpty();
        var unbalanced = writing(4096);
        expect(INTERNAL, () -> BoundedSink.encode(unbalanced, ledger, out -> {
            unbalanced.enterContainer();
            out.write(1);
        }));
        ledger.assertEmpty();

        var stopped = new AtomicBoolean();
        var op = new Operation(StructureLimits.defaults(), 4096, WRITE_VALUE, () -> {
            if (stopped.get()) throw new CodecFailure(STOPPED, WRITE_VALUE);
        });
        expect(STOPPED, () -> BoundedSink.encode(op, ledger, out -> {
            out.write(1);
            stopped.set(true);
            assertEquals(4096, ledger.used());
        }));
        ledger.assertEmpty();
    }

    @Test
    void failedReleaseIsReportedAndNotRetriedWithUncertainAccounting() throws Exception {
        var ledger = new Ledger(12_288);
        var pending = new AtomicReference<ByteCapacity.Reservation>();
        var attempts = new AtomicInteger();
        ByteCapacity provider = bytes -> {
            var permit = ledger.tryAcquire(bytes);
            if (permit == null || bytes != 4096) return permit;
            pending.set(permit);
            return () -> {
                attempts.incrementAndGet();
                throw new IllegalStateException("private release error");
            };
        };
        expect(INTERNAL, () -> BoundedSink.encode(writing(8192), provider, out -> {
            out.write(new byte[4096]);
            // A failed old permit release must invalidate even a swallowed write error.
            expect(INTERNAL, () -> out.write(1));
        }));
        assertEquals(4096, ledger.used());
        assertEquals(1, attempts.get());
        pending.getAndSet(null).release(); // 测试提供者确认真实清理后归还残余
        ledger.assertEmpty();

        var primary = assertThrows(CodecFailure.class, () -> BoundedSink.encode(writing(4096), provider, out -> {
            throw new IOException("primary");
        }));
        assertEquals(IO, primary.reason());
        assertEquals(1, primary.getSuppressed().length);
        assertEquals("Local cleanup failed", primary.getSuppressed()[0].getMessage());
        assertEquals(4096, ledger.used());
        assertEquals(2, attempts.get());
        pending.getAndSet(null).release();
        ledger.assertEmpty();

        var sealed = BoundedSink.encode(writing(4096), provider, out -> out.write(1));
        expect(INTERNAL, sealed::close);
        sealed.close();
        assertThrows(IllegalStateException.class, sealed::readOnlyBytes);
        assertEquals(4096, ledger.used());
        assertEquals(3, attempts.get());
        pending.getAndSet(null).release();
        ledger.assertEmpty();
    }
}
