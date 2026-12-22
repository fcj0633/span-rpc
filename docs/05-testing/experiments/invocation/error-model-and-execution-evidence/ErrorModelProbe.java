package edu.swu.fcj.spanrpc.experiment.error;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.core.util.JsonRecyclerPools;
import edu.swu.fcj.spanrpc.codec.*;

import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static edu.swu.fcj.spanrpc.codec.Operation.Direction.*;
import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;

public final class ErrorModelProbe {
    private static final StructureLimits LIMITS = new StructureLimits(32, 4096, 16384, 65536, 32);
    private static final String SECRET = "SIMULATED_SECRET";
    private static final JsonFactory FACTORY = JsonFactory.builder()
            .disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES)
            .disable(JsonFactory.Feature.INTERN_FIELD_NAMES)
            .disable(StreamReadFeature.AUTO_CLOSE_SOURCE, StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
            .disable(StreamWriteFeature.AUTO_CLOSE_TARGET, StreamWriteFeature.AUTO_CLOSE_CONTENT,
                    StreamWriteFeature.FLUSH_PASSED_TO_STREAM)
            .recyclerPool(JsonRecyclerPools.nonRecyclingPool())
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32)
                    .maxStringLength(65536).maxNumberLength(32).maxNameLength(65536).build())
            .errorReportConfiguration(ErrorReportConfiguration.builder().maxErrorTokenLength(64)
                    .maxRawContentLength(0).build()).build();

    private enum Evidence { NOT_EXECUTED, ENTERED, UNKNOWN }
    private record Result(String category, Evidence evidence, String remoteCode) {}
    private static final Map<String, Result> REMOTE = Map.ofEntries(
            Map.entry("SERVER_BUSY", new Result("SERVER_BUSY", Evidence.NOT_EXECUTED, null)),
            Map.entry("SERVER_CLOSING", new Result("CLOSING", Evidence.NOT_EXECUTED, null)),
            Map.entry("BUSINESS", new Result("REMOTE_BUSINESS", Evidence.ENTERED, null)),
            Map.entry("RESPONSE_FAILURE", new Result("RESPONSE_FAILURE", Evidence.ENTERED, null)),
            Map.entry("REQUEST_PROTOCOL", new Result("PROTOCOL", Evidence.NOT_EXECUTED, null)),
            Map.entry("SERVICE_NOT_FOUND", new Result("SERVICE_NOT_FOUND", Evidence.NOT_EXECUTED, null)),
            Map.entry("METHOD_NOT_FOUND", new Result("METHOD_NOT_FOUND", Evidence.NOT_EXECUTED, null)),
            Map.entry("REQUEST_PARAMETER", new Result("PARAMETER", Evidence.NOT_EXECUTED, null)),
            Map.entry("REQUEST_CONVERSION", new Result("CONVERSION", Evidence.NOT_EXECUTED, null)),
            Map.entry("SERVER_NOT_READY", new Result("NOT_READY", Evidence.NOT_EXECUTED, null)),
            Map.entry("REMOTE_INTERNAL", new Result("INTERNAL", Evidence.UNKNOWN, null)));

    @FunctionalInterface interface Checked { void run() throws Exception; }
    private static void check(boolean valid) { if (!valid) throw new AssertionError("assertion failed"); }
    private static void rejects(Checked action) throws Exception {
        try { action.run(); throw new AssertionError("accepted invalid input"); }
        catch (IOException | IllegalArgumentException expected) {}
    }
    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static Operation op(StructureLimits limits, int b, Operation.Direction direction) {
        return new Operation(limits, b, direction, () -> {});
    }
    private static String string(JsonParser parser, Operation op, int max) throws IOException {
        op.checkpoint();
        if (parser.nextToken() != JsonToken.VALUE_STRING) throw op.failure(MALFORMED);
        op.chargeValues(1);
        int length = parser.getTextLength();
        op.checkTextLength(length);
        if (length > max) throw op.failure(LIMIT);
        return parser.getText();
    }
    // Isolated candidate: parser only validates peer text; it never selects a category from description.
    private static Result read(byte[] wire, int limit, StructureLimits limits) throws IOException {
        var operation = op(limits, limit, READ_ERROR);
        try (var bound = new BoundedInput(operation, wire, 0, wire.length);
             var reader = new PushbackReader(new InputStreamReader(bound.stream(),
                     StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                             .onUnmappableCharacter(CodingErrorAction.REPORT)), 1)) {
            int first = reader.read();
            if (first == 0xfeff) throw operation.failure(MALFORMED);
            if (first != -1) reader.unread(first);
            Result result;
            try (JsonParser parser = FACTORY.createParser(reader)) {
                if (parser.nextToken() != JsonToken.START_ARRAY) throw operation.failure(MALFORMED);
                operation.chargeValues(1);
                operation.enterContainer();
                try {
                    operation.checkItem(1);
                    operation.checkChildren(2);
                    String code = string(parser, operation, 64);
                    if (!code.matches("[A-Za-z0-9_]{1,64}")) throw operation.failure(MALFORMED);
                    string(parser, operation, 256);
                    if (parser.nextToken() != JsonToken.END_ARRAY || parser.nextToken() != null)
                        throw operation.failure(MALFORMED);
                    result = REMOTE.get(code);
                    if (result == null) result = new Result("REMOTE_FAILURE", Evidence.UNKNOWN, code);
                    else result = new Result(result.category(), result.evidence(), code);
                } finally { operation.leaveContainer(); }
            }
            operation.checkComplete();
            check(bound.remaining() == 0);
            return result;
        }
    }
    private static Result read(String wire) throws IOException {
        byte[] data = bytes(wire);
        return read(data, data.length, LIMITS);
    }

    private static void bodyProbe() throws Exception {
        check(read("[\"SERVER_BUSY\",\"fake " + SECRET + "\\n\"]").evidence() == Evidence.NOT_EXECUTED);
        check(read("[\"BUSINESS\",\"SERVER_BUSY\"]").evidence() == Evidence.ENTERED);
        check(read("[\"RESPONSE_FAILURE\",\"\"]").evidence() == Evidence.ENTERED);
        check(read("[\"SERVER_CLOSING\",\"\"]").category().equals("CLOSING"));
        var unknown = read("[\"future_42\",\""+SECRET+"\"]");
        check(unknown.evidence() == Evidence.UNKNOWN && unknown.remoteCode().equals("future_42"));
        check(!unknown.toString().contains(SECRET));
        check(read("[\"TIMEOUT\",\"\"]").category().equals("REMOTE_FAILURE"));
        for (var entry : REMOTE.entrySet()) {
            Result expected = entry.getValue();
            Result actual = read("[\"" + entry.getKey() + "\",\""+SECRET+"\"]");
            check(actual.category().equals(expected.category()) && actual.evidence() == expected.evidence()
                    && actual.remoteCode().equals(entry.getKey()) && !actual.toString().contains(SECRET));
        }
        String max = "[\"" + "A".repeat(64) + "\",\"" + "中".repeat(256) + "\"]";
        byte[] maxBytes = bytes(max);
        check(read(maxBytes, maxBytes.length, LIMITS).remoteCode().length() == 64);
        String escaped = "[\"" + "\\u0041".repeat(64) + "\",\"" + "\\u000a".repeat(256) + "\"]";
        byte[] escapedBytes = bytes(escaped);
        check(escapedBytes.length == 1927);
        check(read(escapedBytes, escapedBytes.length, LIMITS).remoteCode().length() == 64);
        rejects(() -> read(maxBytes, maxBytes.length - 1, LIMITS));
        rejects(() -> read("[\"" + "A".repeat(65) + "\",\"\"]"));
        rejects(() -> read("[\"A\",\"" + "中".repeat(257) + "\"]"));
        for (String invalid : List.of("null", "{}", "[]", "[\"A\"]", "[\"A\",null]",
                "[\"A\",\"\",0]", "[\"A\",\"\"] []", "[\"A-B\",\"\"]",
                "[\"\",\"\"]", "[\"A\",{}]", "\ufeff[\"A\",\"\"]", "[1,\"\"]")) {
            rejects(() -> read(invalid));
        }
        byte[] invalidUtf8 = {(byte)'[', (byte)'"', (byte)'A', (byte)'"', (byte)',',
                (byte)'"', (byte)0xc0, (byte)0xaf, (byte)'"', (byte)']'};
        rejects(() -> read(invalidUtf8, invalidUtf8.length, LIMITS));
        byte[] shortBody = bytes("[\"A\",\"x\"]");
        for (StructureLimits tiny : List.of(new StructureLimits(0, 2, 3, 1, 1),
                new StructureLimits(1, 1, 3, 1, 1), new StructureLimits(1, 2, 2, 1, 1),
                new StructureLimits(1, 2, 3, 0, 1))) {
            rejects(() -> read(shortBody, shortBody.length, tiny));
        }
        check(read(shortBody, shortBody.length, new StructureLimits(1, 2, 3, 1, 1))
                .remoteCode().equals("A"));
        String generated = "[\"BUSINESS\",\"Remote business failed\"]";
        int length = bytes(generated).length;
        AtomicInteger held = new AtomicInteger();
        ByteCapacity budget = n -> { held.addAndGet(n); return () -> held.addAndGet(-n); };
        for (int b : new int[]{length, length-1}) {
            var operation = op(LIMITS, b, WRITE_ERROR);
            Checked encode = () -> {
                try (var body = BoundedSink.encode(operation, budget, out -> {
                    try (JsonGenerator g = FACTORY.createGenerator(out)) {
                        operation.chargeValues(1);
                        operation.enterContainer();
                        try {
                            operation.checkItem(1);
                            operation.checkChildren(2);
                            g.writeStartArray();
                            for (String part : List.of("BUSINESS", "Remote business failed")) {
                                operation.chargeValues(1);
                                operation.checkTextLength(part.length());
                                g.writeString(part);
                            }
                            g.writeEndArray();
                        } finally { operation.leaveContainer(); }
                    }
                    operation.checkComplete();
                })) {
                    check(body.length() == length);
                    byte[] actual = new byte[body.length()];
                    body.readOnlyBytes().get(actual);
                    check(Arrays.equals(actual, bytes(generated)));
                }
            };
            if (b == length) encode.run(); else rejects(encode);
            check(held.get() == 0);
        }
        var noCapacity = op(LIMITS, length, WRITE_ERROR);
        try {
            BoundedSink.encode(noCapacity, n -> null, out -> { throw new AssertionError(); });
            throw new AssertionError();
        } catch (CodecFailure failure) { check(failure.reason() == RESOURCE); }
        System.out.printf("E1 error body: max literals=%d bytes; escaped max=1927 bytes; exact output=%d, one-less/capacity rejection release=0%n",
                maxBytes.length, length);
    }

    public interface Service { void call(int mode) throws Throwable; }
    public static final class Target implements Service {
        private final AtomicInteger calls = new AtomicInteger();
        @Override public void call(int mode) throws Throwable {
            calls.incrementAndGet();
            if (mode == 1) throw new IllegalArgumentException(SECRET);
            if (mode == 2) throw new IOException(SECRET);
            if (mode == 3) throw new BusyException();
            if (mode == 4) throw new AssertionError(SECRET);
            if (mode == 5) throw new InterruptedException(SECRET);
            if (mode == 6) throw new RpcFailure();
            if (mode == 7) throw new DirectThrowable();
        }
    }
    private static final class DirectThrowable extends Throwable {}
    private static final class BusyException extends RuntimeException {
        @Override public String getMessage() { throw new AssertionError("read raw user text"); }
    }
    private static final class RpcFailure extends RuntimeException {
        RpcFailure() { super("Remote business failed", null); }
    }
    public interface NoThrows { void call(); }
    private static RpcFailure targetFailure(InvocationTargetException wrapped) {
        Throwable cause = wrapped.getCause();
        if (cause instanceof Error error) throw error;
        check(cause != null);
        return new RpcFailure();
    }
    private static void reflectionProbe() throws Exception {
        Target target = new Target();
        Method invoke = Service.class.getMethod("call", int.class);
        for (int mode = 1; mode <= 7; mode++) {
            try { invoke.invoke(target, mode); throw new AssertionError(); }
            catch (InvocationTargetException wrapped) {
                Throwable cause = wrapped.getCause();
                if (mode == 3) check(cause instanceof BusyException);
                if (mode == 5) check(cause instanceof InterruptedException);
                if (mode == 6) check(cause instanceof RpcFailure);
                if (mode == 7) check(cause instanceof DirectThrowable);
                if (mode == 4) {
                    try { targetFailure(wrapped); throw new AssertionError(); }
                    catch (AssertionError actual) { check(actual == cause); }
                } else {
                    var safe = targetFailure(wrapped);
                    check(!safe.getMessage().contains(SECRET) && safe.getCause() == null);
                }
            }
        }
        try { invoke.invoke(target, "wrong"); throw new AssertionError(); }
        catch (IllegalArgumentException expected) {}
        check(target.calls.get() == 7);
        NoThrows checked = (NoThrows) Proxy.newProxyInstance(NoThrows.class.getClassLoader(),
                new Class<?>[]{NoThrows.class}, (p,m,a) -> { throw new InterruptedException(); });
        try { checked.call(); throw new AssertionError(); }
        catch (UndeclaredThrowableException expected) { check(expected.getCause() instanceof InterruptedException); }
        NoThrows unchecked = (NoThrows) Proxy.newProxyInstance(NoThrows.class.getClassLoader(),
                new Class<?>[]{NoThrows.class}, (p,m,a) -> { throw new RpcFailure(); });
        try { unchecked.call(); throw new AssertionError(); } catch (RpcFailure expected) {}
        CompletableFuture<Void> pending = new CompletableFuture<>();
        Thread.currentThread().interrupt();
        try { pending.get(); throw new AssertionError(); }
        catch (InterruptedException expected) {
            check(!Thread.currentThread().isInterrupted());
            Thread.currentThread().interrupt();
            check(Thread.currentThread().isInterrupted());
        } finally { Thread.interrupted(); }
        System.out.println("E2 reflection: target entries=7, direct mismatch=0 additional; checked proxy wraps, unchecked passes; Future.get clears interrupt");
    }

    private record Summary(int attempts, boolean entered, boolean unknown) {
        Summary append(Evidence value) {
            return new Summary(attempts + 1, entered || value == Evidence.ENTERED,
                    unknown || value == Evidence.UNKNOWN);
        }
    }
    // A deliberately small logical model, not the transport/lifecycle implementation.
    private static final class Attempt {
        private boolean submitted;
        private Evidence terminal;
        boolean submit() { if (terminal != null) return false; submitted = true; return true; }
        Evidence end() {
            if (terminal == null) terminal = submitted ? Evidence.UNKNOWN : Evidence.NOT_EXECUTED;
            return terminal;
        }
        Evidence remote(Evidence evidence, boolean matched) {
            if (matched && submitted && terminal == null) terminal = evidence;
            return terminal;
        }
    }
    private static void evidenceProbe() throws Exception {
        var zero = new Summary(0, false, false);
        int combinations = 0;
        for (Evidence a : Evidence.values()) for (Evidence b : Evidence.values()) for (Evidence c : Evidence.values()) {
            var summary = zero.append(a).append(b).append(c);
            var input = List.of(a,b,c);
            check(summary.attempts() == 3 && summary.entered() == input.contains(Evidence.ENTERED)
                    && summary.unknown() == input.contains(Evidence.UNKNOWN));
            combinations++;
        }
        var first = new Attempt();
        check(first.end() == Evidence.NOT_EXECUTED && !first.submit());
        var second = new Attempt();
        check(second.submit() && second.remote(Evidence.NOT_EXECUTED, false) == null);
        check(second.end() == Evidence.UNKNOWN && second.remote(Evidence.NOT_EXECUTED, true) == Evidence.UNKNOWN);
        var third = new Attempt();
        check(third.submit() && third.remote(Evidence.NOT_EXECUTED, true) == Evidence.NOT_EXECUTED);
        var fourth = new Attempt();
        check(fourth.submit() && fourth.remote(Evidence.ENTERED, true) == Evidence.ENTERED);
        // Counterexample: permission before invoke does not prove actual entry.
        var permit = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var target = new Target();
        try (var executor = Executors.newSingleThreadExecutor()) {
            var future = executor.submit(() -> {
                permit.countDown();
                check(resume.await(5, TimeUnit.SECONDS));
                Service.class.getMethod("call", int.class).invoke(target, 0);
                return null;
            });
            check(permit.await(5, TimeUnit.SECONDS));
            try { check(target.calls.get() == 0); } finally { resume.countDown(); }
            future.get(5, TimeUnit.SECONDS);
            check(target.calls.get() == 1);
        }
        System.out.printf("E3 summary: %d three-attempt combinations; late/unmatched feedback unchanged; permission/entry gap reproduced%n", combinations);
    }

    public static void main(String[] args) throws Exception {
        bodyProbe();
        reflectionProbe();
        evidenceProbe();
        System.out.println("D1-03 E1-E3 PASS (isolated candidate)");
    }
}
