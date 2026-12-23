package edu.swu.fcj.spanrpc.codec;

import edu.swu.fcj.spanrpc.codec.json.JsonValueCodec;
import edu.swu.fcj.spanrpc.config.*;
import edu.swu.fcj.spanrpc.error.*;
import edu.swu.fcj.spanrpc.lifecycle.*;
import edu.swu.fcj.spanrpc.model.*;
import edu.swu.fcj.spanrpc.time.Deadline;
import org.junit.jupiter.api.Test;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;

import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;
import static edu.swu.fcj.spanrpc.codec.Operation.Direction.*;
import static org.junit.jupiter.api.Assertions.*;

public class CodecAssemblyTest {
    private static final SerializationConfig CONFIG = SerializationConfig.defaults();
    private static final BooleanSupplier RUNNING = () -> false;
    private static final int B = 4096;

    public interface Api {
        int count(int n);
        String text(String text);
        List<String> list(List<String> value);
        Bean bean(Bean bean);
        void done();
        Object unsupported();
        String zero();
    }

    public static class Bean {
        private String text;
        public Bean() {}
        public String getText() { return text; }
        public void setText(String text) { this.text = text; }
    }

    public static class Child extends Bean {}

    private static class Capacity implements ByteCapacity {
        final AtomicInteger held = new AtomicInteger();
        final AtomicInteger acquired = new AtomicInteger();
        final AtomicInteger released = new AtomicInteger();
        final int maximum;
        Capacity(int maximum) { this.maximum = maximum; }
        @Override public Reservation tryAcquire(int bytes) {
            for (;;) {
                int previous = held.get();
                if (bytes > maximum - previous) return null;
                if (held.compareAndSet(previous, previous + bytes)) break;
            }
            acquired.incrementAndGet();
            var returned = new AtomicBoolean();
            return () -> {
                assertTrue(returned.compareAndSet(false, true));
                held.addAndGet(-bytes);
                released.incrementAndGet();
            };
        }
        void empty() {
            assertEquals(0, held.get());
            assertEquals(acquired.get(), released.get());
        }
    }

    private static class Substitute implements BodyCodec {
        JsonValueCodec delegate;
        final AtomicInteger initialized = new AtomicInteger();
        final AtomicInteger closed = new AtomicInteger();
        final AtomicInteger calls = new AtomicInteger();

        @Override public void initialize(StructureLimits limits) throws Exception {
            initialized.incrementAndGet();
            delegate = new JsonValueCodec(limits);
        }
        @Override public void close() throws Exception { closed.incrementAndGet(); }
        @Override public void writeArguments(MethodPlan p, Object[] v, OutputStream out, Operation op) throws CodecFailure {
            calls.incrementAndGet();
            delegate.writeArguments(p, v, out, op);
        }
        @Override public Object[] readArguments(MethodPlan p, InputStream in, Operation op) throws CodecFailure {
            calls.incrementAndGet();
            return delegate.readArguments(p, in, op);
        }
        @Override public void writeValue(MethodPlan p, Object v, OutputStream out, Operation op) throws CodecFailure {
            calls.incrementAndGet();
            delegate.writeValue(p, v, out, op);
        }
        @Override public Object readValue(MethodPlan p, InputStream in, Operation op) throws CodecFailure {
            calls.incrementAndGet();
            return delegate.readValue(p, in, op);
        }
        @Override public void writeError(ErrorBody e, OutputStream out, Operation op) throws CodecFailure {
            calls.incrementAndGet();
            delegate.writeError(e, out, op);
        }
        @Override public ErrorBody readError(InputStream in, Operation op) throws CodecFailure {
            calls.incrementAndGet();
            return delegate.readError(in, op);
        }
    }

    @FunctionalInterface
    private interface Attempt { void run() throws Exception; }
    private static CodecFailure rejected(CodecFailure.Reason reason, Attempt action) {
        CodecFailure failure = assertThrows(CodecFailure.class, action::run);
        assertEquals(reason, failure.reason());
        assertNull(failure.getCause());
        return failure;
    }

    private static ServiceMethod method(CodecAssembly.PreparedMethods methods, String name) {
        return methods.entries().keySet().stream().filter(m -> m.signature().methodName().equals(name)).findFirst().orElseThrow();
    }
    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static byte[] wire(SealedBody body) throws CodecFailure {
        try (body) {
            byte[] wire = new byte[body.length()];
            body.readOnlyBytes().get(wire);
            return wire;
        }
    }
    private static CodecAssembly.PreparedMethods prepared(CodecAssembly a) {
        return a.prepare(MethodCatalog.inspect(Api.class));
    }

    @Test
    void defaultAndSubstituteUseIdenticalSixDirectionsAndFixedRoleConfig() throws Exception {
        var config = new SerializationConfig(new StructureLimits(4, 4, 16, 64, 32));
        var clientConfig = ClientConfig.create(RegistryMode.DIRECT, null, null, null, config);
        var serverConfig = ServerConfig.create(RegistryMode.DIRECT, null, IpEndpoint.ofLiteral("127.0.0.1", 8080),
                null, config);
        var replacement = new Substitute();
        var cap = new Capacity(B * 2);
        try (var client = CodecAssembly.openDefault(clientConfig.serialization());
             var server = CodecAssembly.openOwned(serverConfig.serialization(), replacement)) {
            var ref = clientConfig.prepareReference(new ReferenceConfig(Api.class, IpEndpoint.ofLiteral("127.0.0.1", 8080), null));
            // 角色的可信目录分别准备，不能互换计划身份。
            var cm = client.prepare(ref.catalog());
            var definition = serverConfig.prepareExposure(Api.class, new Api() {
                public int count(int n) { return n; }
                public String text(String text) { return text; }
                public List<String> list(List<String> value) { return value; }
                public Bean bean(Bean bean) { return bean; }
                public void done() {}
                public Object unsupported() { return null; }
                public String zero() { return null; }
            });
            var sm = server.prepare(definition.catalog());
            var clientCount = method(cm, "count");
            var serverCount = method(sm, "count");
            byte[] request = wire(client.writeArguments(cm, clientCount, new Object[]{7}, B, cap, RUNNING));
            assertArrayEquals(new Object[]{7}, server.readArguments(sm, serverCount, request, 0, request.length, B, RUNNING));
            byte[] response = wire(server.writeValue(sm, serverCount, 8, B, cap, RUNNING));
            assertEquals(8, client.readValue(cm, clientCount, response, 0, response.length, B, RUNNING));
            byte[] remoteError = wire(server.writeError(RemoteErrorCode.SERVER_BUSY, ExecutionEvidence.NOT_EXECUTED,
                    B, cap, RUNNING));
            var receivedError = client.readError(remoteError, 0, remoteError.length, B, RUNNING);
            assertEquals(ExecutionEvidence.NOT_EXECUTED, RemoteErrorCode.map(receivedError).evidence());
            for (var pair : List.of(Map.entry(client, cm), Map.entry(server, sm))) {
                var a = pair.getKey();
                var m = pair.getValue();
                var count = method(m, "count");
                byte[] args = wire(a.writeArguments(m, count, new Object[]{7}, B, cap, RUNNING));
                assertArrayEquals(new Object[]{7}, a.readArguments(m, count, args, 0, args.length, B, RUNNING));
                byte[] result = wire(a.writeValue(m, count, 42, B, cap, RUNNING));
                assertEquals(42, a.readValue(m, count, result, 0, result.length, B, RUNNING));
                byte[] error = wire(a.writeError(RemoteErrorCode.BUSINESS, ExecutionEvidence.ENTERED, B, cap, RUNNING));
                assertEquals(RemoteErrorCode.BUSINESS.createBody(ExecutionEvidence.ENTERED),
                        a.readError(error, 0, error.length, B, RUNNING));
                var zero = method(m, "zero");
                byte[] empty = wire(a.writeArguments(m, zero, new Object[0], B, cap, RUNNING));
                assertArrayEquals(new Object[0], a.readArguments(m, zero, empty, 0, empty.length, B, RUNNING));
                byte[] nil = wire(a.writeValue(m, zero, null, B, cap, RUNNING));
                assertNull(a.readValue(m, zero, nil, 0, nil.length, B, RUNNING));
                var bean = new Bean(); bean.setText("中");
                var beanMethod = method(m, "bean");
                byte[] encoded = wire(a.writeValue(m, beanMethod, bean, B, cap, RUNNING));
                assertEquals("中", ((Bean) a.readValue(m, beanMethod, encoded, 0, encoded.length, B, RUNNING)).getText());
                var listMethod = method(m, "list");
                byte[] list = wire(a.writeValue(m, listMethod, List.of("x"), B, cap, RUNNING));
                assertEquals(List.of("x"), a.readValue(m, listMethod, list, 0, list.length, B, RUNNING));
                rejected(LIMIT, () -> a.writeValue(m, method(m, "text"), "中".repeat(65), B, cap, RUNNING));
            }
            rejected(INTERNAL, () -> server.writeValue(cm, method(cm, "count"), 1, B, cap, RUNNING));
            var foreign = method(sm, "count");
            rejected(INTERNAL, () -> client.writeValue(cm, foreign, 1, B, cap, RUNNING));
            assertTrue(replacement.calls.get() >= 14);
        }
        cap.empty();
        assertEquals(1, replacement.initialized.get());
        assertEquals(1, replacement.closed.get());
    }

    @Test
    void independentlyCheckArgumentsRootsVoidAndErrorEvidenceBeforeComponent() throws Exception {
        var replacement = new Substitute();
        var capacity = new Capacity(B);
        try (var a = CodecAssembly.openOwned(CONFIG, replacement)) {
            var m = prepared(a);
            var count = method(m, "count");
            rejected(SHAPE, () -> a.writeArguments(m, count, new Object[0], B, capacity, RUNNING));
            rejected(SHAPE, () -> a.writeArguments(m, count, null, B, capacity, RUNNING));
            rejected(TYPE, () -> a.writeArguments(m, count, new Object[]{1L}, B, capacity, RUNNING));
            rejected(TYPE, () -> a.writeValue(m, count, null, B, capacity, RUNNING));
            rejected(TYPE, () -> a.writeValue(m, method(m, "bean"), new Child(), B, capacity, RUNNING));
            rejected(SHAPE, () -> a.writeValue(m, method(m, "done"), null, B, capacity, RUNNING));
            rejected(SHAPE, () -> a.readValue(m, method(m, "done"), bytes("null"), 0, 4, B, RUNNING));
            rejected(TYPE, () -> a.writeValue(m, method(m, "unsupported"), "x", B, capacity, RUNNING));
            rejected(INTERNAL, () -> a.writeError(RemoteErrorCode.BUSINESS, ExecutionEvidence.NOT_EXECUTED, B, capacity, RUNNING));
            assertEquals(0, replacement.calls.get());
            assertEquals(0, capacity.acquired.get());
        }
    }

    @Test
    void faultyReplacementReadRootsAndUnreadBytesCannotBeDelivered() throws Exception {
        var replacement = new Substitute() {
            int fault;
            @Override public Object readValue(MethodPlan p, InputStream in, Operation op) throws CodecFailure {
                calls.incrementAndGet();
                return switch (fault++) {
                    case 0 -> { delegate.readValue(p, in, op); yield "wrong type"; }
                    case 1 -> { delegate.readValue(p, in, op); yield null; }
                    case 2 -> { op.chargeValues(1); yield 1; }
                    case 3 -> { delegate.readValue(p, in, op); yield List.of("x"); }
                    default -> delegate.readValue(p, in, op);
                };
            }
            @Override public Object[] readArguments(MethodPlan p, InputStream in, Operation op) throws CodecFailure {
                delegate.readArguments(p, in, op);
                return new Object[]{1, 2};
            }
            @Override public ErrorBody readError(InputStream in, Operation op) throws CodecFailure {
                delegate.readError(in, op);
                return null;
            }
        };
        try (var a = CodecAssembly.openOwned(CONFIG, replacement)) {
            var m = prepared(a); var count = method(m, "count"); byte[] one = bytes("1");
            rejected(INTERNAL, () -> a.readValue(m, count, one, 0, 1, B, RUNNING));
            rejected(INTERNAL, () -> a.readValue(m, count, one, 0, 1, B, RUNNING));
            rejected(MALFORMED, () -> a.readValue(m, count, one, 0, 1, B, RUNNING));
            byte[] list = bytes("[\"x\"]");
            rejected(INTERNAL, () -> a.readValue(m, method(m, "list"), list, 0, list.length, B, RUNNING));
            assertEquals(1, a.readValue(m, count, one, 0, 1, B, RUNNING));
            byte[] args = bytes("[1]");
            rejected(INTERNAL, () -> a.readArguments(m, count, args, 0, args.length, B, RUNNING));
            byte[] error = bytes("[\"BUSINESS\",\"x\"]");
            rejected(INTERNAL, () -> a.readError(error, 0, error.length, B, RUNNING));
            rejected(MALFORMED, () -> a.readValue(m, count, new byte[0], 0, 0, B, RUNNING));
            rejected(LIMIT, () -> a.readValue(m, count, one, 0, 1, 0, RUNNING));
        }
    }

    @Test
    void faultyWriterEmptyOversizeExceptionDirectionAndNoFallback() throws Exception {
        var replacement = new Substitute() {
            int fault;
            @Override public void writeValue(MethodPlan p, Object v, OutputStream out, Operation op) throws CodecFailure {
                calls.incrementAndGet();
                switch (fault++) {
                    case 0 -> op.chargeValues(1);
                    case 1 -> {
                        op.chargeValues(1);
                        try { out.write(new byte[B + 1]); }
                        catch (CodecFailure e) { throw e; }
                        catch (IOException e) { throw op.failure(IO); }
                    }
                    case 2 -> throw new IllegalStateException("secret");
                    case 3 -> throw new CodecFailure(TYPE, READ_VALUE);
                    case 4 -> { op.enterContainer(); op.chargeValues(1); }
                    default -> delegate.writeValue(p, v, out, op);
                }
            }
            @Override public void writeError(ErrorBody e, OutputStream out, Operation op) throws CodecFailure {
                calls.incrementAndGet();
                throw op.failure(IO);
            }
        };
        var cap = new Capacity(B * 2);
        try (var a = CodecAssembly.openOwned(CONFIG, replacement)) {
            var m = prepared(a); var count = method(m, "count");
            for (var reason : List.of(INTERNAL, LIMIT, INTERNAL, INTERNAL, INTERNAL)) {
                CodecFailure error = rejected(reason, () -> a.writeValue(m, count, 1, B, cap, RUNNING));
                assertFalse(error.getMessage().contains("secret"));
                cap.empty();
            }
            assertArrayEquals(bytes("1"), wire(a.writeValue(m, count, 1, B, cap, RUNNING)));
            int before = replacement.calls.get();
            rejected(IO, () -> a.writeError(RemoteErrorCode.BUSINESS, ExecutionEvidence.ENTERED, B, cap, RUNNING));
            assertEquals(before + 1, replacement.calls.get());
            cap.empty();
            rejected(RESOURCE, () -> a.writeValue(m, count, 1, B, new Capacity(0), RUNNING));
            assertEquals(before + 1, replacement.calls.get());
        }
    }

    @Test
    void physicalEofCannotProveLogicalRootForAComponentViolatingContract() throws Exception {
        var dishonest = new Substitute() {
            @Override public Object readValue(MethodPlan p, InputStream in, Operation op) throws CodecFailure {
                op.chargeValues(1);
                try { while (in.read() != -1) {} } catch (IOException e) { throw op.failure(IO); }
                return 1;
            }
        };
        byte[] bad = bytes("1 2");
        try (var good = CodecAssembly.openDefault(CONFIG); var badComponent = CodecAssembly.openOwned(CONFIG, dishonest)) {
            var gm = prepared(good); var bm = prepared(badComponent);
            rejected(MALFORMED, () -> good.readValue(gm, method(gm, "count"), bad, 0, bad.length, B, RUNNING));
            assertEquals(1, badComponent.readValue(bm, method(bm, "count"), bad, 0, bad.length, B, RUNNING));
        }
    }

    @Test
    void initializationRollbackAndFailurePreventRolePublication() {
        var clock = new AtomicLong();
        var role = new LifecycleModel(clock::get, LifecycleConfig.defaults());
        var start = role.beginStart();
        var broken = new Substitute() {
            @Override public void initialize(StructureLimits limits) throws Exception {
                super.initialize(limits);
                throw new IOException("secret init");
            }
        };
        var failure = assertThrows(CodecAssembly.InitializationFailure.class, () -> CodecAssembly.openOwned(CONFIG, broken));
        assertEquals(1, broken.closed.get());
        assertTrue(failure.cleanupReport().complete());
        assertEquals(RpcErrorCode.INTERNAL, failure.failure().code());
        assertNull(failure.getCause());
        assertFalse(role.finishStart(start, failure.failure()));
        assertEquals(LifecycleState.START_FAILED, role.state());
        var brokenCleanup = new Substitute() {
            @Override public void initialize(StructureLimits limits) throws Exception { throw new IOException("secret"); }
            @Override public void close() throws Exception { super.close(); throw new IOException("cleanup secret"); }
        };
        var residual = assertThrows(CodecAssembly.InitializationFailure.class,
                () -> CodecAssembly.openOwned(CONFIG, brokenCleanup));
        assertEquals(1, residual.cleanupReport().remainingLocalResponsibilities());
        assertEquals(1, brokenCleanup.closed.get());
        assertFalse(residual.getMessage().contains("secret"));
    }

    @Test
    void externalSharedRelationshipAndFailedCloseHaveDistinctOwnership() throws Exception {
        var external = new Substitute();
        external.initialize(CONFIG.structureLimits());
        var a = CodecAssembly.attachShared(CONFIG, external);
        var b = CodecAssembly.attachShared(CONFIG, external);
        a.close();
        a.close();
        assertTrue(a.cleanupSnapshot().complete());
        assertEquals(0, external.closed.get());
        var m = prepared(b); var cap = new Capacity(B);
        assertArrayEquals(bytes("2"), wire(b.writeValue(m, method(m, "count"), 2, B, cap, RUNNING)));
        b.close();
        assertEquals(0, external.closed.get());
        external.close();
        assertEquals(1, external.closed.get());
        assertEquals(1, external.initialized.get());
        var broken = new Substitute() {
            @Override public void close() throws Exception { super.close(); throw new IOException("close secret"); }
        };
        var owned = CodecAssembly.openOwned(CONFIG, broken);
        owned.close();
        owned.close();
        assertEquals(1, broken.closed.get());
        assertEquals(1, owned.cleanupSnapshot().remainingLocalResponsibilities());
        assertEquals(RpcErrorCode.INTERNAL, owned.closeFailure().orElseThrow().code());
        cap.empty();
    }

    @Test
    void concurrentCloseWaitsForActualComponentUseAndCapacityIsReturned() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var replacement = new Substitute() {
            @Override public void writeValue(MethodPlan p, Object v, OutputStream out, Operation op) throws CodecFailure {
                calls.incrementAndGet();
                entered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw op.failure(STOPPED); }
                delegate.writeValue(p, v, out, op);
            }
        };
        var cap = new Capacity(B);
        var a = CodecAssembly.openOwned(CONFIG, replacement);
        var m = prepared(a); var count = method(m, "count");
        var clock = new AtomicLong();
        var role = new LifecycleModel(clock::get, new LifecycleConfig(10, 5, 7));
        assertTrue(role.finishStart(role.beginStart(), null));
        var executor = Executors.newFixedThreadPool(2);
        try {
            Future<CodecFailure> work = executor.submit(() -> rejected(STOPPED,
                    () -> a.writeValue(m, count, 1, B, cap, RUNNING)));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertEquals(B, cap.held.get());
            rejected(RESOURCE, () -> a.writeValue(m, count, 2, B, cap, RUNNING));
            var closing = role.beginClose();
            a.close();
            a.close();
            assertEquals(0, replacement.closed.get());
            assertEquals(2, a.cleanupSnapshot().remainingLocalResponsibilities());
            clock.set(7_000_000);
            assertTrue(closing.deadline().expired());
            var report = role.finishClose(closing, a.cleanupSnapshot());
            rejected(STOPPED, () -> a.writeValue(m, count, 1, B, cap, RUNNING));
            release.countDown();
            assertEquals(STOPPED, work.get(5, TimeUnit.SECONDS).reason());
            assertEquals(1, replacement.closed.get());
            assertTrue(a.cleanupSnapshot().complete());
            assertSame(report, role.closeReport().orElseThrow());
            assertEquals(2, report.remainingLocalResponsibilities());
            cap.empty();
        } finally {
            release.countDown();
            a.close();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void fatalComponentErrorsPropagateAndBorrowedStreamsDoNotOwnCapacity() throws Exception {
        var fatal = new AssertionError("fatal");
        var replacement = new Substitute() {
            OutputStream borrowed;
            @Override public void writeValue(MethodPlan p, Object v, OutputStream out, Operation op) throws CodecFailure {
                borrowed = out;
                if (Objects.equals(v, 1)) {
                    try { out.write(1); out.close(); }
                    catch (IOException failure) { throw op.failure(IO); }
                    throw fatal;
                }
                delegate.writeValue(p, v, out, op);
                try { out.close(); } catch (IOException failure) { throw op.failure(IO); }
            }
        };
        var cap = new Capacity(B);
        try (var a = CodecAssembly.openOwned(CONFIG, replacement)) {
            var m = prepared(a); var count = method(m, "count");
            assertSame(fatal, assertThrows(AssertionError.class, () -> a.writeValue(m, count, 1, B, cap, RUNNING)));
            cap.empty();
            try (var body = a.writeValue(m, count, 2, B, cap, RUNNING)) {
                assertEquals(B, cap.held.get());
                assertEquals(1, body.length());
            }
            cap.empty();
            assertThrows(CodecFailure.class, () -> replacement.borrowed.write(3));
        }
        var broken = new Substitute() {
            @Override public void initialize(StructureLimits limits) { throw fatal; }
        };
        assertSame(fatal, assertThrows(AssertionError.class, () -> CodecAssembly.openOwned(CONFIG, broken)));
        assertEquals(1, broken.closed.get());
    }

    @Test
    void deadlineInsideComponentAndFourWorkersRepeatedFaultAndValidPairs() throws Exception {
        var clock = new AtomicLong();
        var deadline = Deadline.afterMillis(clock::get, 1);
        var replacement = new Substitute() {
            @Override public void writeValue(MethodPlan p, Object v, OutputStream out, Operation op) throws CodecFailure {
                if (Objects.equals(v, -1)) clock.set(1_000_000);
                super.writeValue(p, v, out, op);
            }
        };
        var cap = new Capacity(4 * B);
        try (var a = CodecAssembly.openOwned(CONFIG, replacement)) {
            var m = prepared(a); var count = method(m, "count");
            rejected(STOPPED, () -> a.writeValue(m, count, -1, B, cap, deadline::expired));
            cap.empty();
            var workers = Executors.newFixedThreadPool(4);
            try {
                var futures = new ArrayList<Future<?>>();
                for (int worker = 0; worker < 4; worker++) {
                    futures.add(workers.submit(() -> {
                        for (int i = 0; i < 100; i++) {
                            int value = i;
                            rejected(STOPPED, () -> a.writeValue(m, count, value, B, cap, () -> true));
                            try {
                                byte[] wire = wire(a.writeValue(m, count, value, B, cap, RUNNING));
                                assertEquals(value, a.readValue(m, count, wire, 0, wire.length, B, RUNNING));
                            } catch (CodecFailure failure) {
                                throw new AssertionError(failure);
                            }
                        }
                    }));
                }
                for (var f : futures) f.get(10, TimeUnit.SECONDS);
            } finally {
                workers.shutdownNow();
                assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
        cap.empty();
        assertEquals(1, replacement.closed.get());
    }
}
