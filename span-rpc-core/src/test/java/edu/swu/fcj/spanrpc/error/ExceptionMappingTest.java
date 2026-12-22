package edu.swu.fcj.spanrpc.error;

import edu.swu.fcj.spanrpc.codec.*;
import edu.swu.fcj.spanrpc.codec.json.JsonValueCodec;
import edu.swu.fcj.spanrpc.model.MethodCatalog;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static edu.swu.fcj.spanrpc.error.ExecutionEvidence.*;
import static edu.swu.fcj.spanrpc.error.FailureStage.*;
import static org.junit.jupiter.api.Assertions.*;

public class ExceptionMappingTest {
    private static final String SECRET = "SIMULATED_SECRET";

    public interface Service {
        void call(int mode) throws Throwable;
        BrokenBean value();
    }
    public static final class BrokenBean {
        public BrokenBean() {}
        public String getText() { throw new IllegalArgumentException(SECRET); }
        public void setText(String ignored) {}
    }
    private static final class BusyException extends RuntimeException {
        @Override public String getMessage() { throw new AssertionError(); }
        @Override public String toString() { throw new AssertionError(); }
        @Override public synchronized Throwable getCause() { throw new AssertionError(); }
    }
    private static final class DirectThrowable extends Throwable {}
    private static final class Target implements Service {
        private int calls;
        private final Error fatal = new AssertionError(SECRET);

        @Override public void call(int mode) throws Throwable {
            calls++;
            switch (mode) {
                case 1 -> throw new IllegalArgumentException(SECRET);
                case 2 -> throw new IOException(SECRET);
                case 3 -> throw new BusyException();
                case 4 -> throw fatal;
                case 5 -> throw new InterruptedException(SECRET);
                case 6 -> throw new RpcException(Failure.local(RpcErrorCode.SERVER_BUSY, SERVER_ADMISSION));
                case 7 -> throw new DirectThrowable();
                default -> throw new AssertionError();
            }
        }

        @Override public BrokenBean value() {
            calls++;
            return new BrokenBean();
        }
    }

    @Test
    void realTargetExceptionBecomesBusinessButInvocationRejectionAndFatalErrorRemainDistinct() throws Exception {
        var target = new Target();
        var method = Service.class.getMethod("call", int.class);
        var cleanup = new AtomicInteger();
        for (int mode = 1; mode <= 7; mode++) {
            int input = mode;
            var wrapper = assertThrows(InvocationTargetException.class, () -> method.invoke(target, input));
            try {
                if (mode == 4) {
                    assertSame(target.fatal, assertThrows(Error.class, () -> RemoteErrorCode.fromTargetException(wrapper)));
                } else {
                    var remote = RemoteErrorCode.fromTargetException(wrapper);
                    assertEquals(RemoteErrorCode.BUSINESS, remote);
                    var mapped = RemoteErrorCode.map(remote.createBody(ENTERED));
                    var exception = new RpcException(mapped.failure(), ExecutionSummary.empty().append(mapped.evidence()));
                    assertEquals(RpcErrorCode.REMOTE_BUSINESS, exception.code());
                    assertEquals(ENTERED, mapped.evidence());
                    assertNull(exception.getCause());
                    assertFalse(exception.toString().contains(SECRET));
                }
            } finally {
                cleanup.incrementAndGet();
            }
        }
        assertThrows(IllegalArgumentException.class, () -> method.invoke(target, "wrong"));
        assertEquals(7, target.calls);
        assertEquals(7, cleanup.get());
        assertThrows(NullPointerException.class, () -> RemoteErrorCode.fromTargetException(new InvocationTargetException(null)));
    }

    @Test
    void actualResponseConversionFailureAfterTargetEntryMapsToPostBusinessError() throws Exception {
        var target = new Target();
        var result = Service.class.getMethod("value").invoke(target);
        assertEquals(1, target.calls);
        var catalog = MethodCatalog.inspect(Service.class);
        var limits = StructureLimits.defaults();
        var prepared = new PlanPreparer().prepare(catalog, PrepareLimits.defaults(), limits);
        var method = catalog.entries().values().stream()
                .filter(value -> value.signature().methodName().equals("value")).findFirst().orElseThrow();
        var plan = assertInstanceOf(PlanEntry.Ready.class, prepared.get(method)).plan();
        var codec = new JsonValueCodec(limits);
        var operation = new Operation(limits, 4096, Operation.Direction.WRITE_VALUE, () -> {});
        var held = new AtomicInteger();
        ByteCapacity capacity = size -> {
            held.addAndGet(size);
            return () -> held.addAndGet(-size);
        };
        var failure = assertThrows(CodecFailure.class, () -> BoundedSink.encode(operation, capacity,
                output -> codec.writeValue(plan, result, output, operation)));
        assertEquals(CodecFailure.Reason.ACCESS, failure.reason());
        assertEquals(0, held.get());
        assertEquals(1, target.calls);
        // 模拟提供者已知真实业务进入及响应编码阶段的权威映射。
        var mapped = RemoteErrorCode.map(RemoteErrorCode.RESPONSE_FAILURE.createBody(ENTERED));
        assertEquals(RpcErrorCode.RESPONSE_FAILURE, mapped.failure().code());
        assertEquals(ENTERED, mapped.evidence());
        assertThrows(IllegalArgumentException.class, () -> RemoteErrorCode.RESPONSE_FAILURE.createBody(NOT_EXECUTED));
        assertFalse(new RpcException(mapped.failure(), ExecutionSummary.empty().append(ENTERED)).getMessage().contains(SECRET));
    }

    @Test
    void actualRequestDecodeErrorsBeforeTargetEntryUsePreBusinessCodes() throws Exception {
        var target = new Target();
        var catalog = MethodCatalog.inspect(Service.class);
        var limits = StructureLimits.defaults();
        var prepared = new PlanPreparer().prepare(catalog, PrepareLimits.defaults(), limits);
        var method = catalog.entries().values().stream()
                .filter(value -> value.signature().methodName().equals("call")).findFirst().orElseThrow();
        var plan = assertInstanceOf(PlanEntry.Ready.class, prepared.get(method)).plan();
        var codec = new JsonValueCodec(limits);

        var invalidParameter = "[\"wrong\"]".getBytes(StandardCharsets.UTF_8);
        var parameterOperation = new Operation(limits, 4096, Operation.Direction.READ_ARGUMENTS, () -> {});
        try (var input = new BoundedInput(parameterOperation, invalidParameter, 0, invalidParameter.length)) {
            var failure = assertThrows(CodecFailure.class, () -> {
                Object[] args = codec.readArguments(plan, input.stream(), parameterOperation);
                Service.class.getMethod("call", int.class).invoke(target, args);
            });
            assertEquals(CodecFailure.Reason.NUMBER, failure.reason());
        }
        var parameter = RemoteErrorCode.map(RemoteErrorCode.REQUEST_PARAMETER.createBody(NOT_EXECUTED));
        assertEquals(RpcErrorCode.PARAMETER, parameter.failure().code());
        assertEquals(NOT_EXECUTED, parameter.evidence());

        var malformed = "[".getBytes(StandardCharsets.UTF_8);
        var formatOperation = new Operation(limits, 4096, Operation.Direction.READ_ARGUMENTS, () -> {});
        try (var input = new BoundedInput(formatOperation, malformed, 0, malformed.length)) {
            var failure = assertThrows(CodecFailure.class, () -> {
                Object[] args = codec.readArguments(plan, input.stream(), formatOperation);
                Service.class.getMethod("call", int.class).invoke(target, args);
            });
            assertEquals(CodecFailure.Reason.MALFORMED, failure.reason());
        }
        var conversion = RemoteErrorCode.map(RemoteErrorCode.REQUEST_CONVERSION.createBody(NOT_EXECUTED));
        assertEquals(RpcErrorCode.CONVERSION, conversion.failure().code());
        assertEquals(NOT_EXECUTED, conversion.evidence());
        assertEquals(0, target.calls);
    }

    @Test
    void publicExceptionHasOnlySafeFieldsAndCannotAttachCauseOrSuppressedText() {
        var local = new RpcException(Failure.local(RpcErrorCode.CONFIGURATION, CONFIGURATION));
        assertTrue(local.executionSummary().isEmpty());
        var zero = new RpcException(Failure.local(RpcErrorCode.PARAMETER, REFERENCE), ExecutionSummary.empty());
        assertEquals(0, zero.executionSummary().orElseThrow().attempts());
        var unknown = RemoteErrorCode.map(new ErrorBody("FUTURE_01", SECRET + "\n"));
        var summary = ExecutionSummary.empty().append(ENTERED).append(UNKNOWN);
        var remote = new RpcException(unknown.failure(), summary);
        assertEquals("Remote RPC failed [FUTURE_01]", remote.getMessage());
        assertEquals("FUTURE_01", remote.remoteCategoryId().orElseThrow());
        assertSame(summary, remote.executionSummary().orElseThrow());
        assertNull(remote.getCause());
        assertThrows(IllegalStateException.class, () -> remote.initCause(new IOException(SECRET)));
        remote.addSuppressed(new IOException(SECRET));
        assertEquals(0, remote.getSuppressed().length);
        assertThrows(NullPointerException.class, () -> new RpcException(unknown.failure()));
        assertThrows(IllegalArgumentException.class, () -> new RpcException(unknown.failure(), ExecutionSummary.empty()));
        assertThrows(IllegalArgumentException.class, () -> new RpcException(unknown.failure(), ExecutionSummary.empty().append(NOT_EXECUTED)));
        var busy = RemoteErrorCode.map(RemoteErrorCode.SERVER_BUSY.createBody(NOT_EXECUTED)).failure();
        assertThrows(IllegalArgumentException.class, () -> new RpcException(busy, summary));
        assertDoesNotThrow(() -> new RpcException(busy, summary.append(NOT_EXECUTED)));
        var business = RemoteErrorCode.map(RemoteErrorCode.BUSINESS.createBody(ENTERED)).failure();
        assertThrows(IllegalArgumentException.class, () -> new RpcException(business, ExecutionSummary.empty().append(UNKNOWN)));
    }

    public interface NoThrows { void call(); }

    @Test
    void uncheckedExceptionPassesProxyAndInterruptFlagRestoredByWaitingOwner() throws Exception {
        var failure = Failure.local(RpcErrorCode.INTERRUPTED, CALL_CONTROL);
        var exception = new RpcException(failure, ExecutionSummary.empty().append(UNKNOWN));
        NoThrows proxy = (NoThrows) Proxy.newProxyInstance(NoThrows.class.getClassLoader(),
                new Class<?>[]{NoThrows.class}, (p, m, a) -> { throw exception; });
        assertSame(exception, assertThrows(RpcException.class, proxy::call));
        var waiting = new CompletableFuture<Void>();
        Thread.currentThread().interrupt();
        try {
            assertThrows(InterruptedException.class, waiting::get);
            assertFalse(Thread.currentThread().isInterrupted());
            Thread.currentThread().interrupt();
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        // 终态判断的纯语义示例；真实时钟与终态协调由 G1 实施。
        var alreadyCompleted = Failure.local(RpcErrorCode.COMMUNICATION, SEND);
        assertSame(alreadyCompleted, candidateTerminal(alreadyCompleted, true));
        assertEquals(RpcErrorCode.TIMEOUT, candidateTerminal(null, true).code());
        assertEquals(RpcErrorCode.INTERRUPTED, candidateTerminal(null, false).code());
    }

    private static Failure candidateTerminal(Failure existing, boolean atDeadline) {
        if (existing != null) return existing;
        return Failure.local(atDeadline ? RpcErrorCode.TIMEOUT : RpcErrorCode.INTERRUPTED, CALL_CONTROL);
    }
}
