package edu.swu.fcj.spanrpc.codec;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static edu.swu.fcj.spanrpc.codec.CarrierTest.Ledger;
import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;
import static edu.swu.fcj.spanrpc.codec.Operation.Direction.*;
import static edu.swu.fcj.spanrpc.codec.OperationTest.*;
import static org.junit.jupiter.api.Assertions.*;

class CarrierConcurrencyTest {
    private static Operation stoppable(int bytes, AtomicBoolean stop) {
        return new Operation(StructureLimits.defaults(), bytes, WRITE_VALUE, () -> {
            if (stop.get()) throw new CodecFailure(STOPPED, WRITE_VALUE);
        });
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "test gate timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    @Test
    void cancellationWhileGrowthAllocationIsBlockedKeepsBothPermitsUntilWorkerExits() throws Exception {
        var ledger = new Ledger(12_288);
        var stopped = new AtomicBoolean();
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var op = stoppable(8192, stopped);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var worker = executor.submit(() -> assertThrows(CodecFailure.class, () ->
                    BoundedSink.encode(op, ledger, out -> {
                        out.write(new byte[4096]);
                        out.write(1);
                    }, capacity -> {
                        if (capacity == 8192) {
                            entered.countDown();
                            await(resume);
                        }
                        return new byte[capacity];
                    })));
            try {
                await(entered);
                assertEquals(12_288, ledger.used());
                stopped.set(true);
                assertEquals(12_288, ledger.used());
                assertEquals(0, ledger.released());
                expect(RESOURCE, () -> BoundedSink.encode(writing(1), ledger, out -> fail()));
            } finally {
                resume.countDown();
            }
            assertEquals(STOPPED, worker.get(10, TimeUnit.SECONDS).reason());
        }
        assertEquals(2, ledger.acquired());
        ledger.assertEmpty();
        try (var body = BoundedSink.encode(writing(8192), ledger, out -> out.write(new byte[8192]))) {
            assertEquals(8192, body.length());
        }
        ledger.assertEmpty();
    }

    @Test
    void sharedCapacityRejectsThirdWorkerAndStopDoesNotReleaseABlockedOwner() throws Exception {
        var ledger = new Ledger(8192);
        var entered = new CountDownLatch(2);
        var resume = new CountDownLatch(1);
        var stopped = new AtomicBoolean();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> BoundedSink.encode(writing(4096), ledger, out -> {
                out.write(1);
                entered.countDown();
                await(resume);
            }));
            var second = executor.submit(() -> assertThrows(CodecFailure.class, () ->
                    BoundedSink.encode(stoppable(4096, stopped), ledger, out -> {
                        out.write(2);
                        entered.countDown();
                        await(resume);
                    })));
            try {
                await(entered);
                assertEquals(8192, ledger.used());
                expect(RESOURCE, () -> BoundedSink.encode(writing(4096), ledger, out -> fail()));
                stopped.set(true);
                assertEquals(8192, ledger.used());
            } finally {
                resume.countDown();
            }
            try (var result = first.get(10, TimeUnit.SECONDS)) {
                assertEquals(STOPPED, second.get(10, TimeUnit.SECONDS).reason());
                assertEquals(4096, ledger.used());
                assertEquals(1, result.readOnlyBytes().get());
            }
        }
        ledger.assertEmpty();
    }

    @Test
    void fullSuccessorLeavesCurrentOwnerResponsibleForRealCapacity() throws Exception {
        var ledger = new Ledger(8192);
        var successor = new ArrayBlockingQueue<SealedBody>(1);
        var first = BoundedSink.encode(writing(4096), ledger, out -> out.write(1));
        assertTrue(successor.offer(first));
        try {
            try (var second = BoundedSink.encode(writing(4096), ledger, out -> out.write(2))) {
                assertEquals(8192, ledger.used());
                assertFalse(successor.offer(second));
                assertEquals(8192, ledger.used());
            }
            assertEquals(4096, ledger.used());
            try (var delivered = successor.remove()) {
                assertEquals(1, delivered.readOnlyBytes().get());
                assertEquals(4096, ledger.used());
            }
        } finally {
            while (!successor.isEmpty()) successor.remove().close();
        }
        ledger.assertEmpty();
    }

    @Test
    void concurrentCloseDetachesExactlyOnceAndDoesNotClaimEarlyReturnOfCapacity() throws Exception {
        var ledger = new Ledger(4096);
        var releasing = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        ByteCapacity provider = bytes -> {
            var permit = ledger.tryAcquire(bytes);
            if (permit == null) return null;
            return () -> {
                attempts.incrementAndGet();
                releasing.countDown();
                await(resume);
                permit.release();
            };
        };
        var body = BoundedSink.encode(writing(4096), provider, out -> out.write(1));
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> { body.close(); return null; });
            try {
                await(releasing);
                executor.submit(() -> { body.close(); return null; }).get(10, TimeUnit.SECONDS);
                assertEquals(1, attempts.get());
                assertEquals(4096, ledger.used()); // 真正的归还还被阻滞
                expect(RESOURCE, () -> BoundedSink.encode(writing(4096), ledger, out -> fail()));
                assertThrows(IllegalStateException.class, body::readOnlyBytes);
            } finally {
                resume.countDown();
            }
            first.get(10, TimeUnit.SECONDS);
        }
        body.close();
        assertEquals(1, attempts.get());
        ledger.assertEmpty();
    }

    @Test
    void actualSealedBodyHandoffAndCancelRaceOnlyReleaseFromWinningOwner() throws Exception {
        var ledger = new Ledger(4096);
        var successor = new ArrayBlockingQueue<SealedBody>(1);
        int transferred = 0, cancelled = 0;
        try (var executor = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 400; i++) {
                var body = BoundedSink.encode(writing(4096), ledger, out -> out.write(7));
                var stopped = new AtomicBoolean();
                var start = new CountDownLatch(1);
                var coordination = new Object();
                var handoff = executor.submit(() -> {
                    await(start);
                    synchronized (coordination) {
                        if (stopped.get()) return false;
                        return successor.offer(body);
                    }
                });
                var cancel = executor.submit(() -> {
                    await(start);
                    synchronized (coordination) {
                        stopped.set(true);
                    }
                });
                start.countDown();
                boolean handed = handoff.get(10, TimeUnit.SECONDS);
                cancel.get(10, TimeUnit.SECONDS);
                if (handed) {
                    transferred++;
                    assertEquals(4096, ledger.used());
                    try (var delivered = successor.remove()) {
                        assertEquals(7, delivered.readOnlyBytes().get());
                    }
                } else {
                    cancelled++;
                    assertEquals(4096, ledger.used());
                    body.close();
                }
                ledger.assertEmpty();
            }
        }
        assertEquals(400, transferred + cancelled);
        System.out.printf("SER-02 actual body handoff/cancel=%d/%d%n", transferred, cancelled);
    }

    @Test
    void repeatedConcurrentFaultsAndValidOperationsRecoverEveryReservation() throws Exception {
        var ledger = new Ledger(4 * 4096L);
        try (var executor = Executors.newFixedThreadPool(4)) {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int thread = 0; thread < 4; thread++) {
                tasks.add(() -> {
                    for (int i = 0; i < 100; i++) {
                        expect(IO, () -> BoundedSink.encode(writing(4096), ledger, out -> {
                            out.write(1);
                            throw new IOException("fault");
                        }));
                        try (var result = BoundedSink.encode(writing(4096), ledger, out -> out.write(7))) {
                            assertEquals(7, result.readOnlyBytes().get());
                        }
                    }
                    return null;
                });
            }
            for (var task : executor.invokeAll(tasks, 20, TimeUnit.SECONDS)) task.get();
        }
        assertEquals(800, ledger.acquired());
        assertEquals(0, ledger.rejected());
        ledger.assertEmpty();
        System.out.printf("SER-02 repeated fault/valid pairs=400, reservations=%d, peak=%d%n",
                ledger.acquired(), ledger.peak());
    }
}
