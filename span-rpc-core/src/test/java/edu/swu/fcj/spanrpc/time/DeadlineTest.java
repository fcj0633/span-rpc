package edu.swu.fcj.spanrpc.time;

import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class DeadlineTest {
    private static final class Clock implements NanoClock {
        long now;
        int samples;
        Clock(long now) { this.now = now; }
        @Override public long nanoTime() { samples++; return now; }
        void advance(long delta) { now += delta; }
    }

    @Test
    void signedWrapAndExactNanosecondCutoff() {
        var clock = new Clock(Long.MAX_VALUE - 500_000);
        var deadline = Deadline.afterMillis(clock, 1);
        assertEquals(1_000_000, deadline.remainingNanos());
        clock.advance(999_999);
        assertEquals(1, deadline.remainingNanos());
        assertEquals(1, deadline.remainingMillisCeil());
        clock.advance(1);
        assertTrue(deadline.expired());
        assertEquals(0, deadline.remainingMillisCeil());
        clock.advance(1);
        assertEquals(0, deadline.remainingNanos());
        assertTrue(clock.now < 0);
    }

    @Test
    void randomOriginsAndDurationBoundary() {
        var random = new Random(42);
        for (int i = 0; i < 1000; i++) {
            var clock = new Clock(random.nextLong());
            var deadline = Deadline.afterMillis(clock, 100);
            long elapsed = random.nextInt(110_000_000);
            clock.advance(elapsed);
            assertEquals(Math.max(0L, 100_000_000L - elapsed), deadline.remainingNanos());
        }
        var clock = new Clock(-9_000_000_000L);
        var maximum = Deadline.afterMillis(clock, Integer.MAX_VALUE);
        assertEquals(2_147_483_647_000_000L, maximum.remainingNanos());
        assertEquals(Integer.MAX_VALUE, maximum.remainingMillisCeil());
        clock.advance(-1);
        assertTrue(maximum.expired());
        assertThrows(IllegalArgumentException.class, () -> Deadline.afterMillis(clock, 0));
        assertThrows(IllegalArgumentException.class, () -> Deadline.afterMillis(clock, -1));
        assertThrows(IllegalArgumentException.class, () -> Deadline.fromStart(clock, 0, Integer.MIN_VALUE));
        assertThrows(NullPointerException.class, () -> Deadline.afterMillis(null, 1));
        long before = NanoClock.SYSTEM.nanoTime();
        assertTrue(NanoClock.SYSTEM.nanoTime() - before >= 0);
    }

    @Test
    void capturedStartAndSharedConnectionUseOneClockSampleWithoutRefreshing() {
        var clock = new Clock(-1_000_000);
        long captured = clock.nanoTime();
        clock.advance(200_000);
        int samples = clock.samples;
        var capturedDeadline = Deadline.fromStart(clock, captured, 1);
        assertEquals(samples, clock.samples);
        assertEquals(800_000, capturedDeadline.remainingNanos());
        assertEquals(0, capturedDeadline.remainingNanosAt(captured - 1));

        var connection = Deadline.afterMillis(clock, 3000);
        clock.advance(1_000_000_000);
        var shortCall = Deadline.afterMillis(clock, 500);
        var longCall = Deadline.afterMillis(clock, 5000);
        samples = clock.samples;
        assertEquals(500_000_000, connection.minimumRemainingNanos(shortCall));
        assertEquals(samples + 1, clock.samples);
        assertEquals(2_000_000_000, connection.minimumRemainingNanos(longCall));
        clock.advance(500_000_000);
        assertEquals(0, connection.minimumRemainingNanos(shortCall));
        assertEquals(1_500_000_000, connection.remainingNanos());
        assertEquals(4_500_000_000L, longCall.remainingNanos());
        assertThrows(IllegalArgumentException.class, () ->
                connection.minimumRemainingNanos(Deadline.afterMillis(new Clock(clock.now), 1)));
        assertThrows(NullPointerException.class, () -> connection.minimumRemainingNanos(null));
    }

    @Test
    void scheduledWakeupCanBeDelayedBeyondActualCutoff() throws Exception {
        var clock = new Clock(0);
        var deadline = Deadline.afterMillis(clock, 1);
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var timerRan = new AtomicBoolean();
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            var stalled = scheduler.submit(() -> {
                entered.countDown();
                assertTrue(resume.await(5, TimeUnit.SECONDS));
                return null;
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var timer = scheduler.schedule(() -> timerRan.set(true), 1, TimeUnit.MILLISECONDS);
            clock.advance(999_999);
            assertFalse(deadline.expired());
            clock.advance(1);
            assertFalse(timerRan.get());
            assertTrue(deadline.expired());
            resume.countDown();
            stalled.get(5, TimeUnit.SECONDS);
            timer.get(5, TimeUnit.SECONDS);
            assertTrue(timerRan.get());
        } finally {
            resume.countDown();
            scheduler.shutdownNow();
            assertTrue(scheduler.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
