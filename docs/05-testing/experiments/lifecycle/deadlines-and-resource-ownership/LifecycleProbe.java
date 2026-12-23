package edu.swu.fcj.spanrpc.experiment.lifecycle;

import edu.swu.fcj.spanrpc.codec.*;
import edu.swu.fcj.spanrpc.error.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;
import static edu.swu.fcj.spanrpc.codec.Operation.Direction.*;

public final class LifecycleProbe {
    private static void check(boolean value) {
        if (!value) throw new AssertionError("probe assertion failed");
    }

    @FunctionalInterface interface Checked { void run() throws Exception; }
    private static <T extends Throwable> T reject(Class<T> expected, Checked action) throws Exception {
        try { action.run(); }
        catch (Throwable failure) {
            if (expected.isInstance(failure)) return expected.cast(failure);
            throw failure;
        }
        throw new AssertionError("expected rejection");
    }

    @FunctionalInterface interface Clock { long now(); }

    private static final class ManualClock implements Clock {
        long now;
        int samples;
        ManualClock(long now) { this.now = now; }
        @Override public long now() { samples++; return now; }
        void advance(long delta) { now += delta; }
    }

    // Candidate pure time value, not a timer or a terminal coordinator.
    private record Deadline(Clock clock, long start, long duration) {
        static Deadline afterMillis(Clock clock, int millis) {
            if (millis <= 0) throw new IllegalArgumentException("timeoutMillis");
            return new Deadline(clock, clock.now(), Math.multiplyExact((long) millis, 1_000_000L));
        }

        long remainingAt(long now) {
            long elapsed = now - start;
            if (elapsed < 0 || elapsed >= duration) return 0;
            return duration - elapsed;
        }

        long remaining() { return remainingAt(clock.now()); }
        boolean expired() { return remaining() == 0; }
        long minimumRemaining(Deadline other) {
            if (clock != other.clock) throw new IllegalArgumentException("clock");
            long now = clock.now();
            return Math.min(remainingAt(now), other.remainingAt(now));
        }

        long ceilMillis() {
            long nanos = remaining();
            return nanos == 0 ? 0 : 1 + (nanos - 1) / 1_000_000L;
        }
    }

    private static void time() throws Exception {
        var clock = new ManualClock(Long.MAX_VALUE - 500_000L);
        var boundary = Deadline.afterMillis(clock, 1);
        long raw = boundary.start() + boundary.duration();
        check(clock.now > raw); // incorrect direct absolute comparison would expire immediately
        clock.advance(999_999);
        check(boundary.remaining() == 1 && boundary.ceilMillis() == 1);
        clock.advance(1);
        check(boundary.expired() && boundary.ceilMillis() == 0);
        clock.advance(1);
        check(boundary.expired());

        var random = new Random(42);
        for (int i = 0; i < 1000; i++) {
            var c = new ManualClock(random.nextLong());
            var d = Deadline.afterMillis(c, 100);
            long elapsed = random.nextInt(110_000_000);
            c.advance(elapsed);
            check(d.remaining() == Math.max(0, 100_000_000L - elapsed));
        }
        var c = new ManualClock(-9_000_000_000L);
        var connection = Deadline.afterMillis(c, 3000);
        c.advance(1_000_000_000L);
        var call1 = Deadline.afterMillis(c, 500);
        var call2 = Deadline.afterMillis(c, 5000);
        int before = c.samples;
        check(connection.minimumRemaining(call1) == 500_000_000L);
        check(c.samples == before + 1);
        check(connection.minimumRemaining(call2) == 2_000_000_000L);
        c.advance(500_000_000L);
        check(call1.expired() && connection.remaining() == 1_500_000_000L);
        check(call2.remaining() == 4_500_000_000L);
        reject(IllegalArgumentException.class, () -> connection.minimumRemaining(Deadline.afterMillis(new ManualClock(0), 1)));
        check(Deadline.afterMillis(c, Integer.MAX_VALUE).duration() == 2_147_483_647_000_000L);
        reject(IllegalArgumentException.class, () -> Deadline.afterMillis(c, 0));
        reject(IllegalArgumentException.class, () -> Deadline.afterMillis(c, -1));
        var backward = Deadline.afterMillis(c, 1);
        c.advance(-1);
        check(backward.expired());
        long real = System.nanoTime();
        check(System.nanoTime() - real >= 0);
        System.out.println("T1: signed wrap, 1000 random origins, exact cutoff, shared wait minimum, max millis, cross-clock rejection");
    }

    private static StopCheck stop(BooleanSupplier requested, Operation.Direction direction) {
        return () -> {
            if (requested.getAsBoolean()) throw new CodecFailure(STOPPED, direction);
        };
    }

    // An isolated terminal-choice example; no production terminal state or transport ownership.
    private static RpcErrorCode candidate(RpcErrorCode existing, Deadline deadline, RpcErrorCode event) {
        if (existing != null) return existing;
        return deadline.expired() ? RpcErrorCode.TIMEOUT : event;
    }

    private static void stopAndCutoff() throws Exception {
        var clock = new ManualClock(0);
        var deadline = Deadline.afterMillis(clock, 2);
        var revoked = new AtomicBoolean();
        var op = new Operation(StructureLimits.defaults(), 4096, WRITE_VALUE,
                stop(() -> deadline.expired() || revoked.get(), WRITE_VALUE));
        var held = new AtomicInteger();
        ByteCapacity capacity = size -> { held.addAndGet(size); return () -> held.addAndGet(-size); };
        var failure = reject(CodecFailure.class, () -> BoundedSink.encode(op, capacity, out -> {
            out.write(1);
            check(held.get() > 0);
            clock.advance(2_000_000L);
            out.write(2);
        }));
        check(failure.reason() == STOPPED && held.get() == 0);
        check(reject(CodecFailure.class, op::checkpoint).reason() == STOPPED);

        var read = new Operation(StructureLimits.defaults(), 1, READ_VALUE,
                stop(revoked::get, READ_VALUE));
        try (var input = new BoundedInput(read, new byte[]{1}, 0, 1)) {
            revoked.set(true);
            check(reject(CodecFailure.class, () -> input.stream().read()).reason() == STOPPED);
            revoked.set(false);
            check(reject(CodecFailure.class, read::checkpoint).reason() == STOPPED);
        }
        var broken = new Operation(StructureLimits.defaults(), 1, READ_VALUE,
                stop(() -> { throw new IllegalStateException(); }, READ_VALUE));
        check(reject(CodecFailure.class, broken::checkpoint).reason() == INTERNAL);

        var timerClock = new ManualClock(0);
        var caller = Deadline.afterMillis(timerClock, 1);
        var timerEntered = new CountDownLatch(1);
        var releaseTimer = new CountDownLatch(1);
        var timerRan = new AtomicBoolean();
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            scheduler.submit(() -> {
                timerEntered.countDown();
                if (!releaseTimer.await(5, TimeUnit.SECONDS)) throw new AssertionError();
                return null;
            });
            check(timerEntered.await(5, TimeUnit.SECONDS));
            var scheduled = scheduler.schedule(() -> timerRan.set(true), 1, TimeUnit.MILLISECONDS);
            timerClock.advance(999_999);
            check(candidate(null, caller, RpcErrorCode.CLOSING) == RpcErrorCode.CLOSING);
            timerClock.advance(1);
            check(!timerRan.get());
            check(candidate(null, caller, RpcErrorCode.CLOSING) == RpcErrorCode.TIMEOUT);
            check(candidate(RpcErrorCode.CLOSING, caller, RpcErrorCode.TIMEOUT) == RpcErrorCode.CLOSING);
            releaseTimer.countDown();
            scheduled.get(5, TimeUnit.SECONDS);
            check(timerRan.get());
        } finally {
            releaseTimer.countDown();
            scheduler.shutdownNow();
            check(scheduler.awaitTermination(5, TimeUnit.SECONDS));
        }
        System.out.println("T2: actual bounded output/input STOPPED, failure latched, held=0, bad checker INTERNAL; delayed timer boundary reproduced");
    }

    private enum State { CREATED, STARTING, RUNNING, START_FAILED, CLOSING, CLOSED }
    private enum StartResult { SUCCESS, FAILED, TIMED_OUT, ABORTED }
    private record CleanupReport(long localRemaining, long uncertainRemote) {
        CleanupReport {
            if (localRemaining < 0 || uncertainRemote < 0) throw new IllegalArgumentException();
        }
        boolean complete() { return localRemaining == 0 && uncertainRemote == 0; }
    }

    private record CloseRequest(Deadline deadline, boolean owner) {}

    // Caller-coordinated pure state fixture. The local monitor in the concurrent experiment
    // demonstrates serialized state access, not lifecycle/admission synchronization.
    private static final class Lifecycle {
        final Clock clock;
        State state = State.CREATED;
        Deadline start;
        Deadline rollback;
        CloseRequest close;
        StartResult startupResult;
        CleanupReport closeReport;
        Lifecycle(Clock clock) { this.clock = clock; }

        boolean referenceAllowed() { return state == State.CREATED || state == State.STARTING || state == State.RUNNING; }
        boolean exposureAllowed() { return state == State.CREATED; }
        boolean admitAllowed() { return state == State.RUNNING; }

        Deadline beginStart() {
            if (state != State.CREATED) throw new IllegalStateException("start");
            start = Deadline.afterMillis(clock, 10_000);
            state = State.STARTING;
            return start;
        }

        boolean finishStart(Deadline identity, boolean successful) {
            if (start == null || identity != start) throw new IllegalArgumentException("start identity");
            if (state != State.STARTING) return false;
            long now = clock.now();
            if (start.remainingAt(now) == 0) startupResult = StartResult.TIMED_OUT;
            else startupResult = successful ? StartResult.SUCCESS : StartResult.FAILED;
            if (startupResult == StartResult.SUCCESS) state = State.RUNNING;
            else {
                state = State.START_FAILED;
                rollback = new Deadline(clock, now, 5_000_000_000L);
            }
            return startupResult == StartResult.SUCCESS;
        }

        CloseRequest beginClose() {
            if (close != null) return new CloseRequest(close.deadline(), false);
            long now = clock.now();
            close = new CloseRequest(new Deadline(clock, now, 5_000_000_000L), true);
            if (state == State.STARTING) {
                startupResult = start.remainingAt(now) == 0 ? StartResult.TIMED_OUT : StartResult.ABORTED;
            }
            state = State.CLOSING;
            return close;
        }

        CleanupReport finishClose(CloseRequest identity, CleanupReport report) {
            if (close == null || identity != close) throw new IllegalArgumentException("close identity");
            if (state == State.CLOSED) return closeReport;
            if (state != State.CLOSING) throw new IllegalStateException("close");
            closeReport = Objects.requireNonNull(report);
            state = State.CLOSED;
            return closeReport;
        }
    }

    private static void lifecycle() throws Exception {
        var clock = new ManualClock(0);
        var fresh = new Lifecycle(clock);
        check(fresh.referenceAllowed() && fresh.exposureAllowed() && !fresh.admitAllowed());
        var freshClose = fresh.beginClose();
        check(!fresh.referenceAllowed() && !fresh.exposureAllowed() && !fresh.admitAllowed());
        check(fresh.finishClose(freshClose, new CleanupReport(0,0)).complete());
        check(freshClose.owner() && !fresh.beginClose().owner() && fresh.beginClose().deadline() == freshClose.deadline());
        reject(IllegalStateException.class, fresh::beginStart);

        var running = new Lifecycle(clock);
        var start = running.beginStart();
        check(running.referenceAllowed() && !running.exposureAllowed() && !running.admitAllowed());
        check(running.finishStart(start, true) && running.admitAllowed());
        reject(IllegalStateException.class, running::beginStart);
        var closure = running.beginClose();
        clock.advance(1_000_000L);
        check(!running.beginClose().owner() && running.beginClose().deadline() == closure.deadline() && closure.deadline().remaining() == 4_999_000_000L);
        reject(IllegalArgumentException.class, () -> running.finishClose(running.beginClose(), new CleanupReport(0,0)));
        var residual = new CleanupReport(1,1);
        check(running.finishClose(closure, residual) == residual);
        check(running.finishClose(closure, new CleanupReport(0,0)) == residual);
        check(running.startupResult == StartResult.SUCCESS && !residual.complete());

        var failure = new Lifecycle(clock);
        var failed = failure.beginStart();
        check(!failure.finishStart(failed, false) && failure.state == State.START_FAILED);
        var rollback = failure.rollback;
        clock.advance(1_000_000L);
        check(!failure.finishStart(failed, true) && failure.rollback == rollback);
        var failedClose = failure.beginClose();
        check(rollback != failedClose.deadline() && failure.startupResult == StartResult.FAILED);

        var late = new Lifecycle(clock);
        var lateStart = late.beginStart();
        clock.advance(10_000_000_000L);
        check(!late.finishStart(lateStart, true) && late.startupResult == StartResult.TIMED_OUT);
        check(late.rollback.remaining() == 5_000_000_000L);

        var aborted = new Lifecycle(clock);
        var abortedStart = aborted.beginStart();
        var abortClose = aborted.beginClose();
        check(!aborted.finishStart(abortedStart, true) && aborted.startupResult == StartResult.ABORTED);
        check(aborted.rollback == null);
        reject(IllegalArgumentException.class, () -> aborted.finishStart(lateStart, true));
        check(!aborted.beginClose().owner() && aborted.beginClose().deadline() == abortClose.deadline());

        var cutoff = new Lifecycle(clock);
        var cutoffStart = cutoff.beginStart();
        clock.advance(10_000_000_000L);
        cutoff.beginClose();
        check(cutoff.startupResult == StartResult.TIMED_OUT && cutoff.rollback == null);
        check(!cutoff.finishStart(cutoffStart, true));

        var oneStart = new Lifecycle(clock);
        var go = new CountDownLatch(1);
        var accepted = new AtomicInteger();
        try (var executor = Executors.newFixedThreadPool(4)) {
            Callable<Void> begin = () -> {
                check(go.await(5, TimeUnit.SECONDS));
                synchronized (oneStart) {
                    try { oneStart.beginStart(); accepted.incrementAndGet(); }
                    catch (IllegalStateException expected) {}
                }
                return null;
            };
            var workers = List.of(executor.submit(begin), executor.submit(begin), executor.submit(begin), executor.submit(begin));
            go.countDown();
            for (var result : workers) result.get(5, TimeUnit.SECONDS);
            check(accepted.get() == 1);
            Callable<CloseRequest> close = () -> { synchronized (oneStart) { return oneStart.beginClose(); } };
            var results = executor.invokeAll(List.of(close, close, close, close));
            var identity = results.getFirst().get().deadline();
            int owners = 0;
            for (var result : results) {
                var request = result.get();
                check(request.deadline() == identity);
                if (request.owner()) owners++;
            }
            check(owners == 1);
        }
        System.out.println("T3: six-state paths, start timeout/abort, fixed close/report, 4 start candidates one accepted, 4 close callers share deadline, one owner (external lock)");
    }

    private static void releaseOwnership() throws Exception {
        var order = new ArrayList<String>();
        var held = new AtomicInteger(2);
        // rollback fixture: reverse dependency order, continue independent cleanup on failure
        Runnable first = () -> { order.add("first"); held.decrementAndGet(); };
        Runnable second = () -> { order.add("second"); throw new IllegalStateException("release failed"); };
        for (var cleanup : List.of(second, first)) {
            try { cleanup.run(); } catch (IllegalStateException expected) {}
        }
        check(order.equals(List.of("second", "first")) && held.get() == 1);
        var externalClosed = new AtomicInteger();
        var relationshipReleased = new AtomicInteger();
        Runnable external = externalClosed::incrementAndGet;
        Runnable relationship = relationshipReleased::incrementAndGet;
        relationship.run();
        check(externalClosed.get() == 0 && relationshipReleased.get() == 1);

        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var actual = new AtomicInteger();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var work = executor.submit(() -> {
                actual.incrementAndGet();
                entered.countDown();
                try {
                    for (;;) {
                        try {
                            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError();
                            break;
                        } catch (InterruptedException ignored) {
                            // Deliberately non-cooperative task to verify remaining resource responsibility.
                        }
                    }
                } finally { actual.decrementAndGet(); }
            });
            check(entered.await(5, TimeUnit.SECONDS));
            check(work.cancel(true) && work.isDone());
            executor.shutdownNow();
            check(!executor.awaitTermination(20, TimeUnit.MILLISECONDS));
            check(actual.get() == 1);
            var report = new CleanupReport(actual.get(), 0);
            check(!report.complete());
            release.countDown();
            check(executor.awaitTermination(5, TimeUnit.SECONDS));
            check(actual.get() == 0 && report.localRemaining() == 1);
        } finally {
            release.countDown();
            executor.shutdownNow();
            check(executor.awaitTermination(5, TimeUnit.SECONDS));
        }

        var late = new Lifecycle(new ManualClock(0));
        var start = late.beginStart();
        var close = late.beginClose();
        var initialReport = new CleanupReport(1, 0);
        late.finishClose(close, initialReport);
        var lateReleased = new AtomicInteger();
        var acquired = new AtomicBoolean(true);
        if (!late.finishStart(start, true) && acquired.compareAndSet(true, false)) {
            lateReleased.incrementAndGet();
        }
        check(lateReleased.get() == 1 && late.state == State.CLOSED && late.closeReport == initialReport);
        System.out.println("T4: reverse rollback continues after release error; shared relationship only; cancelled future still held=1, eventual actual=0; late acquisition released");
        external.run(); // external test owner releases its own object after verification
    }

    public static void main(String[] args) throws Exception {
        time();
        stopAndCutoff();
        lifecycle();
        releaseOwnership();
        System.out.println("D1-05 T1-T4 PASS (isolated candidate)");
    }
}
