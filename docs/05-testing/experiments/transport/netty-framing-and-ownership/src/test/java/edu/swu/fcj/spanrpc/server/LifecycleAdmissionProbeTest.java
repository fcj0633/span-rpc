package edu.swu.fcj.spanrpc.server;

import edu.swu.fcj.spanrpc.config.LifecycleConfig;
import edu.swu.fcj.spanrpc.lifecycle.CleanupReport;
import edu.swu.fcj.spanrpc.lifecycle.CloseRequest;
import edu.swu.fcj.spanrpc.lifecycle.LifecycleModel;
import edu.swu.fcj.spanrpc.lifecycle.LifecycleState;
import edu.swu.fcj.spanrpc.lifecycle.StartOutcome;
import edu.swu.fcj.spanrpc.model.MethodSignature;
import edu.swu.fcj.spanrpc.time.Deadline;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
public class LifecycleAdmissionProbeTest {
    public interface Service {
        void invoke();
    }

    @Test void admissionAndPublicationHaveOneOrderWithClose() throws Exception {
        var role = new Role();
        role.start();
        var checked = new CountDownLatch(1);
        var publish = new CountDownLatch(1);
        var closing = new CountDownLatch(1);
        try (var tasks = Executors.newFixedThreadPool(2)) {
            try {
                var accepted = tasks.submit(() -> role.accept(7, () -> {
                    checked.countDown();
                    await(publish);
                }));
                await(checked);
                var close = tasks.submit(() -> {
                    closing.countDown();
                    return role.beginClose();
                });
                await(closing);
                assertFalse(close.isDone());
                publish.countDown();
                assertTrue(accepted.get(5, TimeUnit.SECONDS));
                assertEquals(Set.of(7L), close.get(5, TimeUnit.SECONDS).admitted());
                assertFalse(role.accept(8, () -> fail("Admission after closing")));
            } finally { publish.countDown(); }
        }
    }

    @Test void lateStartupCompletesItsResourceWithoutPublishingRunning() {
        var role = new Role();
        var starting = role.lifecycle.beginStart();
        var closing = role.beginClose();
        assertEquals(StartOutcome.Kind.ABORTED, role.lifecycle.startOutcome().orElseThrow().kind());
        var late = new TestResource();
        if (!role.lifecycle.finishStart(starting, null)) late.close();
        assertTrue(late.closed);
        assertEquals(LifecycleState.CLOSING, role.lifecycle.state());
        assertFalse(role.accept(1, () -> fail("Late startup reopened role")));
        assertTrue(role.finish(closing).complete());
        assertEquals(LifecycleState.CLOSED, role.lifecycle.state());
    }

    @Test void closeBeforePermitKeepsQueuedMethodFromEntering() throws Exception {
        var role = new Role();
        role.start();
        assertTrue(role.accept(1, () -> {}));
        var entered = new CountDownLatch(1);
        var target = bind(entered::countDown);
        var closing = role.beginClose();
        assertEquals(Set.of(1L), closing.admitted());
        if (role.mayInvoke(1)) invoke(target);
        assertEquals(1, entered.getCount());
        role.release(1);
        assertTrue(role.finish(closing).complete());
    }

    @Test void closingCanPrecedeActualEntryAfterLastPermitCheck() throws Exception {
        var role = new Role();
        role.start();
        assertTrue(role.accept(1, () -> {}));
        var lastCheck = new CountDownLatch(1);
        var invokeNow = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var target = bind(entered::countDown);
        try (var threads = Executors.newSingleThreadExecutor()) {
            try {
                var dispatch = threads.submit(() -> {
                    assertTrue(role.mayInvoke(1));
                    lastCheck.countDown();
                    await(invokeNow);
                    invoke(target);
                    role.release(1);
                    return null;
                });
                await(lastCheck);
                var closing = role.beginClose();
                assertEquals(1, entered.getCount());
                assertFalse(role.mayInvoke(1));
                invokeNow.countDown();
                await(entered);
                dispatch.get(5, TimeUnit.SECONDS);
                assertTrue(role.finish(closing).complete());
                System.out.println("G2 counterexample: CLOSING preceded entry after last permission check");
            } finally { invokeNow.countDown(); }
        }
    }

    @Test void holdingGateThroughInvocationPreventsCloseFromObtainingIt() throws Exception {
        var role = new Role();
        role.start();
        var entered = new CountDownLatch(1);
        var leave = new CountDownLatch(1);
        var target = bind(() -> { entered.countDown(); await(leave); });
        try (var threads = Executors.newSingleThreadExecutor()) {
            try {
                var dispatch = threads.submit(() -> {
                    role.gate.lock();
                    try { invoke(target); } finally { role.gate.unlock(); }
                    return null;
                });
                await(entered);
                assertFalse(role.gate.tryLock(), "Close needs a gate held by application code");
                role.now.set(TimeUnit.SECONDS.toNanos(1));
                assertFalse(role.gate.tryLock());
                leave.countDown();
                dispatch.get(5, TimeUnit.SECONDS);
                assertTrue(role.finish(role.beginClose()).complete());
            } finally { leave.countDown(); }
        }
    }

    @Test void closeReportsOutstandingEnteredWorkAtDeadlineAndLateReturnClearsActualCount() throws Exception {
        var role = new Role();
        role.start();
        assertTrue(role.accept(1, () -> {}));
        var entered = new CountDownLatch(1);
        var leave = new CountDownLatch(1);
        var target = bind(() -> { entered.countDown(); await(leave); });
        try (var threads = Executors.newSingleThreadExecutor()) {
            try {
                var dispatch = threads.submit(() -> {
                    assertTrue(role.mayInvoke(1));
                    try { invoke(target); } finally { role.release(1); }
                    return null;
                });
                await(entered);
                var closing = role.beginClose();
                assertFalse(closing.request().deadline().expired());
                role.now.set(TimeUnit.MILLISECONDS.toNanos(1));
                assertTrue(closing.request().deadline().expired());
                var report = role.finish(closing);
                assertEquals(1, report.remainingLocalResponsibilities());
                assertFalse(dispatch.isDone());
                leave.countDown();
                dispatch.get(5, TimeUnit.SECONDS);
                assertEquals(0, role.retained());
                assertSame(report, role.finish(closing));
            } finally { leave.countDown(); }
        }
    }

    private static BoundMethod bind(Service service) {
        return ServiceDefinition.prepare(Service.class, service)
                .findBound(new MethodSignature("invoke", List.of())).orElseThrow();
    }

    private static void invoke(BoundMethod target) throws ReflectiveOperationException {
        target.method().invoke(target.target());
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError(ex);
        }
    }

    private static final class TestResource implements AutoCloseable {
        private boolean closed;
        @Override public void close() { closed = true; }
    }

    private record Closing(CloseRequest request, Set<Long> admitted) {}

    private static final class Role {
        final AtomicLong now = new AtomicLong();
        final ReentrantLock gate = new ReentrantLock();
        final LifecycleModel lifecycle = new LifecycleModel(now::get, new LifecycleConfig(100, 10, 1));
        final Set<Long> live = new HashSet<>();

        void start() {
            Deadline startup = lifecycle.beginStart();
            assertTrue(lifecycle.finishStart(startup, null));
        }

        boolean accept(long id, Runnable beforePublish) {
            gate.lock();
            try {
                if (lifecycle.state() != LifecycleState.RUNNING) return false;
                beforePublish.run();
                return live.add(id);
            } finally { gate.unlock(); }
        }

        boolean mayInvoke(long id) {
            gate.lock();
            try {
                return lifecycle.state() == LifecycleState.RUNNING && live.contains(id);
            } finally { gate.unlock(); }
        }

        Closing beginClose() {
            gate.lock();
            try {
                return new Closing(lifecycle.beginClose(), Set.copyOf(live));
            } finally { gate.unlock(); }
        }

        void release(long id) {
            gate.lock();
            try {
                assertTrue(live.remove(id));
            } finally { gate.unlock(); }
        }

        int retained() {
            gate.lock();
            try {
                return live.size();
            } finally { gate.unlock(); }
        }

        CleanupReport finish(Closing closing) {
            gate.lock();
            try {
                return lifecycle.finishClose(closing.request(), new CleanupReport(live.size(), 0));
            } finally { gate.unlock(); }
        }
    }
}
