package edu.swu.fcj.spanrpc.lifecycle;

import edu.swu.fcj.spanrpc.config.LifecycleConfig;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class ResourceResponsibilityTest {
    @Test
    void actualCancelledTaskRemainsOwnedUntilRealExitAndReportIsFixed() throws Exception {
        var clock = new AtomicLong();
        var model = new LifecycleModel(clock::get, new LifecycleConfig(10, 5, 7));
        assertTrue(model.finishStart(model.beginStart(), null));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var actual = new AtomicInteger();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var future = executor.submit(() -> {
                actual.incrementAndGet();
                entered.countDown();
                try {
                    for (;;) {
                        try {
                            assertTrue(release.await(5, TimeUnit.SECONDS));
                            break;
                        } catch (InterruptedException ignored) {
                            // Fixture intentionally delays actual exit.
                        }
                    }
                } finally { actual.decrementAndGet(); }
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var close = model.beginClose();
            assertTrue(future.cancel(true));
            assertTrue(future.isDone());
            executor.shutdownNow();
            assertFalse(executor.awaitTermination(20, TimeUnit.MILLISECONDS));
            assertEquals(1, actual.get());
            clock.set(7_000_000);
            assertTrue(close.deadline().expired());
            var report = model.finishClose(close, new CleanupReport(actual.get(), 0));
            assertFalse(report.complete());
            release.countDown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(0, actual.get());
            assertSame(report, model.closeReport().orElseThrow());
            assertEquals(1, report.remainingLocalResponsibilities());
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void localRollbackFixtureKeepsFailedResponsibilityAndReleasesLateAcquisitionOnce() {
        var order = new ArrayList<String>();
        var remaining = new AtomicInteger(2);
        Runnable first = () -> { order.add("first"); remaining.decrementAndGet(); };
        Runnable failing = () -> { order.add("second"); throw new IllegalStateException(); };
        for (var cleanup : List.of(failing, first)) {
            try { cleanup.run(); } catch (IllegalStateException expected) {}
        }
        assertEquals(List.of("second", "first"), order);
        assertEquals(1, remaining.get());

        var externalClosed = new AtomicInteger();
        var relationshipReleased = new AtomicInteger();
        Runnable externalOwner = externalClosed::incrementAndGet;
        Runnable instanceRelationship = relationshipReleased::incrementAndGet;
        instanceRelationship.run();
        assertEquals(0, externalClosed.get());
        assertEquals(1, relationshipReleased.get());
        externalOwner.run();

        var model = new LifecycleModel(() -> 0, LifecycleConfig.defaults());
        var start = model.beginStart();
        var close = model.beginClose();
        var report = model.finishClose(close, new CleanupReport(1, 0));
        var acquired = new AtomicBoolean(true);
        var lateReleased = new AtomicInteger();
        for (int i = 0; i < 2; i++) {
            if (!model.finishStart(start, null) && acquired.compareAndSet(true, false)) {
                lateReleased.incrementAndGet();
            }
        }
        assertEquals(1, lateReleased.get());
        assertSame(report, model.closeReport().orElseThrow());
        assertEquals(LifecycleState.CLOSED, model.state());
    }
}
