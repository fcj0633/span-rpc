package edu.swu.fcj.spanrpc.lifecycle;

import edu.swu.fcj.spanrpc.config.LifecycleConfig;
import edu.swu.fcj.spanrpc.error.*;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static edu.swu.fcj.spanrpc.lifecycle.LifecycleState.*;
import static edu.swu.fcj.spanrpc.lifecycle.StartOutcome.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class LifecycleModelTest {
    private static final class Clock implements NanoClock {
        long now;
        int samples;
        @Override public long nanoTime() { samples++; return now; }
    }

    private static LifecycleModel model(Clock clock) {
        return new LifecycleModel(clock, new LifecycleConfig(10, 5, 7));
    }

    @Test
    void statePermissionsAndSingleSuccessfulStartup() {
        for (var state : LifecycleState.values()) {
            assertEquals(state == CREATED || state == STARTING || state == RUNNING, state.allowsReference());
            assertEquals(state == CREATED, state.allowsExposureChange());
            assertEquals(state == RUNNING, state.allowsAdmission());
        }
        var clock = new Clock();
        var model = model(clock);
        assertEquals(CREATED, model.state());
        assertTrue(model.startOutcome().isEmpty());
        var identity = model.beginStart();
        assertEquals(STARTING, model.state());
        assertEquals(1, clock.samples);
        assertEquals(RpcErrorCode.NOT_READY, assertThrows(RpcException.class, model::beginStart).code());
        assertEquals(1, clock.samples);
        assertTrue(model.finishStart(identity, null));
        assertEquals(RUNNING, model.state());
        var outcome = model.startOutcome().orElseThrow();
        assertEquals(SUCCESS, outcome.kind());
        assertNull(outcome.failure());
        assertFalse(model.finishStart(identity, null));
        assertSame(outcome, model.startOutcome().orElseThrow());
        assertEquals(RpcErrorCode.NOT_READY, assertThrows(RpcException.class, model::beginStart).code());
        assertTrue(model.failureCleanupDeadline().isEmpty());
    }

    @Test
    void startupFailureAndCutoffHaveOneIndependentCleanupDeadline() {
        var clock = new Clock();
        var failure = Failure.local(RpcErrorCode.REGISTRATION, FailureStage.REGISTRATION);
        var model = model(clock);
        var identity = model.beginStart();
        clock.now = 9_999_999;
        int before = clock.samples;
        assertFalse(model.finishStart(identity, failure));
        assertEquals(before + 1, clock.samples);
        assertEquals(START_FAILED, model.state());
        var outcome = model.startOutcome().orElseThrow();
        assertEquals(FAILED, outcome.kind());
        assertSame(failure, outcome.failure());
        var cleanup = model.failureCleanupDeadline().orElseThrow();
        assertEquals(5_000_000, cleanup.remainingNanos());
        clock.now++;
        assertFalse(model.finishStart(identity, null));
        assertSame(outcome, model.startOutcome().orElseThrow());
        assertSame(cleanup, model.failureCleanupDeadline().orElseThrow());
        assertEquals(4_999_999, cleanup.remainingNanos());
        assertEquals(RpcErrorCode.NOT_READY, assertThrows(RpcException.class, model::beginStart).code());
        var close = model.beginClose();
        assertEquals(7_000_000, close.deadline().remainingNanos());
        assertSame(cleanup, model.failureCleanupDeadline().orElseThrow());
        assertSame(outcome, model.startOutcome().orElseThrow());

        var cutoffClock = new Clock();
        var cutoff = model(cutoffClock);
        var start = cutoff.beginStart();
        cutoffClock.now = 10_000_000;
        assertFalse(cutoff.finishStart(start, null));
        assertEquals(TIMED_OUT, cutoff.startOutcome().orElseThrow().kind());
        assertEquals(RpcErrorCode.NOT_READY, cutoff.startOutcome().orElseThrow().failure().code());
        assertEquals(5_000_000, cutoff.failureCleanupDeadline().orElseThrow().remainingNanos());
    }

    @Test
    void closeDuringStartupSuppressesLatePublicationAndOwnsCleanup() {
        var clock = new Clock();
        var model = model(clock);
        var identity = model.beginStart();
        clock.now = 9_999_999;
        var close = model.beginClose();
        assertTrue(close.owner());
        assertEquals(CLOSING, model.state());
        var outcome = model.startOutcome().orElseThrow();
        assertEquals(ABORTED, outcome.kind());
        assertEquals(RpcErrorCode.CLOSING, outcome.failure().code());
        assertTrue(model.failureCleanupDeadline().isEmpty());
        assertFalse(model.finishStart(identity, null));
        assertSame(outcome, model.startOutcome().orElseThrow());
        assertEquals(RpcErrorCode.CLOSING, assertThrows(RpcException.class, model::beginStart).code());

        var cutoffClock = new Clock();
        var cutoff = model(cutoffClock);
        var start = cutoff.beginStart();
        cutoffClock.now = 10_000_000;
        cutoff.beginClose();
        assertEquals(TIMED_OUT, cutoff.startOutcome().orElseThrow().kind());
        assertTrue(cutoff.failureCleanupDeadline().isEmpty());
        assertFalse(cutoff.finishStart(start, null));
    }

    @Test
    void invalidIdentitiesAndOutcomeContradictionsDoNotAdvanceState() {
        var clock = new Clock();
        var model = model(clock);
        assertThrows(IllegalArgumentException.class, () -> model.finishStart(null, null));
        assertThrows(IllegalArgumentException.class, () -> model.finishClose(null, new CleanupReport(0, 0)));
        var start = model.beginStart();
        var other = model(clock);
        var anotherStart = other.beginStart();
        assertThrows(IllegalArgumentException.class, () -> model.finishStart(anotherStart, null));
        assertThrows(IllegalArgumentException.class, () -> model.finishStart(null, null));
        var remote = RemoteErrorCode.map(new ErrorBody("FUTURE", "")).failure();
        assertThrows(IllegalArgumentException.class, () -> model.finishStart(start, remote));
        assertEquals(STARTING, model.state());
        assertThrows(IllegalArgumentException.class, () -> new StartOutcome(SUCCESS,
                Failure.local(RpcErrorCode.NOT_READY, FailureStage.LIFECYCLE)));
        assertThrows(NullPointerException.class, () -> new StartOutcome(FAILED, null));
        assertThrows(IllegalArgumentException.class, () -> new StartOutcome(TIMED_OUT,
                Failure.local(RpcErrorCode.CLOSING, FailureStage.LIFECYCLE)));
        assertThrows(IllegalArgumentException.class, () -> new StartOutcome(FAILED, remote));
        assertThrows(IllegalArgumentException.class, () -> new CleanupReport(-1, 0));
        assertThrows(IllegalArgumentException.class, () -> new CleanupReport(0, -1));
    }

    @Test
    void distinctCloseOwnerAndFixedReportFromCreatedOrRunning() {
        var clock = new Clock();
        var fresh = model(clock);
        var freshClose = fresh.beginClose();
        assertTrue(freshClose.owner());
        assertTrue(fresh.startOutcome().isEmpty());
        assertTrue(fresh.finishClose(freshClose, new CleanupReport(0, 0)).complete());
        assertEquals(CLOSED, fresh.state());

        var running = model(clock);
        var start = running.beginStart();
        assertTrue(running.finishStart(start, null));
        var owner = running.beginClose();
        clock.now = 1_000_000;
        int samples = clock.samples;
        var follower = running.beginClose();
        assertFalse(follower.owner());
        assertSame(owner.deadline(), follower.deadline());
        assertEquals(samples, clock.samples);
        assertEquals(6_000_000, follower.deadline().remainingNanos());
        assertThrows(IllegalArgumentException.class, () -> running.finishClose(follower, new CleanupReport(0, 0)));
        assertThrows(IllegalArgumentException.class, () -> running.finishClose(new CloseRequest(owner.deadline(), true), new CleanupReport(0, 0)));
        assertThrows(NullPointerException.class, () -> running.finishClose(owner, null));
        assertEquals(CLOSING, running.state());
        var report = new CleanupReport(Long.MAX_VALUE, 1);
        assertFalse(report.complete());
        assertFalse(new CleanupReport(0, 1).complete());
        assertSame(report, running.finishClose(owner, report));
        assertSame(report, running.finishClose(owner, new CleanupReport(0, 0)));
        assertSame(report, running.closeReport().orElseThrow());
        assertEquals(CLOSED, running.state());
        assertEquals(SUCCESS, running.startOutcome().orElseThrow().kind());
        assertSame(owner.deadline(), running.beginClose().deadline());
        assertFalse(running.beginClose().owner());
        assertEquals(RpcErrorCode.CLOSING, assertThrows(RpcException.class, running::beginStart).code());
    }

    @Test
    void externalSerializedAccessAcceptsOneStartAndOneCloseOwner() throws Exception {
        var model = model(new Clock());
        var starts = new AtomicInteger();
        var go = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(4)) {
            Callable<Void> action = () -> {
                assertTrue(go.await(5, TimeUnit.SECONDS));
                synchronized (model) {
                    try { model.beginStart(); starts.incrementAndGet(); }
                    catch (RpcException expected) { assertEquals(RpcErrorCode.NOT_READY, expected.code()); }
                }
                return null;
            };
            var workers = List.of(executor.submit(action), executor.submit(action), executor.submit(action), executor.submit(action));
            go.countDown();
            for (var worker : workers) worker.get(5, TimeUnit.SECONDS);
            assertEquals(1, starts.get());
            Callable<CloseRequest> close = () -> { synchronized (model) { return model.beginClose(); } };
            var requests = executor.invokeAll(List.of(close, close, close, close));
            Deadline deadline = requests.getFirst().get().deadline();
            int owners = 0;
            for (var request : requests) {
                var result = request.get();
                assertSame(deadline, result.deadline());
                if (result.owner()) owners++;
            }
            assertEquals(1, owners);
        }
    }
}
