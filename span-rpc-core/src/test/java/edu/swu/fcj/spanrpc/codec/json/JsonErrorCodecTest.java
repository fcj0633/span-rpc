package edu.swu.fcj.spanrpc.codec.json;

import edu.swu.fcj.spanrpc.codec.*;
import edu.swu.fcj.spanrpc.error.*;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;
import static edu.swu.fcj.spanrpc.codec.Operation.Direction.*;
import static org.junit.jupiter.api.Assertions.*;

class JsonErrorCodecTest {
    private static final StructureLimits DEFAULTS = StructureLimits.defaults();
    private static final StopCheck RUNNING = () -> {};

    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    private ErrorBody read(byte[] bytes, StructureLimits limits, int bodyLimit) throws Exception {
        var op = new Operation(limits, bodyLimit, READ_ERROR, RUNNING);
        try (var input = new BoundedInput(op, bytes, 0, bytes.length)) {
            var result = new JsonValueCodec(limits).readError(input.stream(), op);
            assertEquals(limits.maxValues() - 3, op.remainingValues());
            assertEquals(0, input.remaining());
            return result;
        }
    }

    @Test
    void allFixedTemplatesAtMinimumStructureAndExactBodyLimit() throws Exception {
        var limits = new StructureLimits(1, 2, 3, 64, 32);
        var codec = new JsonValueCodec(limits);
        var held = new AtomicInteger();
        ByteCapacity capacity = size -> { held.addAndGet(size); return () -> held.addAndGet(-size); };
        for (RemoteErrorCode code : RemoteErrorCode.values()) {
            ErrorBody error = code.createBody(code.evidence());
            byte[] expected = bytes("[\"" + error.categoryId() + "\",\"" + error.description() + "\"]");
            var op = new Operation(limits, expected.length, WRITE_ERROR, RUNNING);
            try (var body = BoundedSink.encode(op, capacity, out -> codec.writeError(error, out, op))) {
                assertEquals(0, op.remainingValues());
                assertEquals(expected.length, body.length());
                byte[] actual = new byte[body.length()];
                body.readOnlyBytes().get(actual);
                assertArrayEquals(expected, actual);
                assertEquals(error, read(actual, limits, actual.length));
                var mapped = RemoteErrorCode.map(read(actual, limits, actual.length));
                assertEquals(code.code(), mapped.failure().code());
                assertEquals(code.evidence(), mapped.evidence());
            }
            assertEquals(0, held.get());
            var shortOp = new Operation(limits, expected.length - 1, WRITE_ERROR, RUNNING);
            assertEquals(LIMIT, assertThrows(CodecFailure.class, () -> BoundedSink.encode(shortOp, capacity,
                    out -> codec.writeError(error, out, shortOp))).reason());
            assertEquals(0, held.get());
        }
        var forged = new Operation(limits, 128, WRITE_ERROR, RUNNING);
        assertEquals(INTERNAL, assertThrows(CodecFailure.class, () -> BoundedSink.encode(forged, capacity,
                out -> codec.writeError(new ErrorBody("BUSINESS", "secret user message"), out, forged))).reason());
        assertEquals(0, held.get());
    }

    @Test
    void unknownCategoriesAndMaxLiteralOrEscapedFieldsAreBounded() throws Exception {
        String code = "U".repeat(64);
        String description = "中".repeat(256);
        byte[] literal = bytes("[\"" + code + "\",\"" + description + "\"]");
        assertEquals(839, literal.length);
        assertEquals(new ErrorBody(code, description), read(literal, DEFAULTS, literal.length));
        byte[] escaped = bytes("[\"" + "\\u0055".repeat(64) + "\",\"" + "\\uD800".repeat(256) + "\"]");
        assertEquals(1927, escaped.length);
        ErrorBody decoded = read(escaped, DEFAULTS, escaped.length);
        assertEquals(code, decoded.categoryId());
        assertEquals("\uD800".repeat(256), decoded.description());
        var mapped = RemoteErrorCode.map(decoded);
        assertEquals(RpcErrorCode.REMOTE_FAILURE, mapped.failure().code());
        assertEquals(ExecutionEvidence.UNKNOWN, mapped.evidence());
        assertEquals(code, mapped.failure().remoteCategoryId());
        assertEquals("", read(bytes("[\"Unknown_1\",\"\"]"), DEFAULTS, 128).description());
        assertEquals(ExecutionEvidence.UNKNOWN, RemoteErrorCode.map(
                read(bytes("[\"TIMEOUT\",\"NOT_EXECUTED\"]"), DEFAULTS, 128)).evidence());
    }

    @Test
    void rejectsInvalidStringsSlotsEncodingAndTrailingRoots() {
        for (String wire : List.of("[]", "[\"BUSINESS\"]", "[\"BUSINESS\",null]", "[null,\"x\"]",
                "[\"BUSINESS\",1]", "[\"BUSINESS\",\"x\",\"extra\"]", "null", "{}",
                "[\"BUSINESS\",\"x\"] []", "[\"\",\"x\"]", "[\"BAD-ID\",\"x\"]", "[\"中\",\"x\"]",
                "\uFEFF[\"BUSINESS\",\"x\"]", "[\"BUSINESS\",\"\\u00ZZ\"]")) {
            assertThrows(CodecFailure.class, () -> read(bytes(wire), DEFAULTS, 4096), wire);
        }
        assertThrows(CodecFailure.class, () -> read(new byte[]{(byte) 0xc0, (byte) 0xaf}, DEFAULTS, 128));
        assertThrows(CodecFailure.class, () -> read("[\"BUSINESS\",\"x\"]".getBytes(StandardCharsets.UTF_16LE),
                DEFAULTS, 128));
        for (String wire : List.of("[\"" + "A".repeat(65) + "\",\"x\"]",
                "[\"BUSINESS\",\"" + "x".repeat(257) + "\"]")) {
            assertEquals(LIMIT, assertThrows(CodecFailure.class, () -> read(bytes(wire), DEFAULTS, 4096)).reason());
        }
        assertEquals("x", assertDoesNotThrow(() -> read(bytes(" \n[\"BUSINESS\",\"x\"]\t"), DEFAULTS, 128)).description());
    }

    @Test
    void errorRootSharesEveryStructureAndPhysicalLimit() {
        byte[] wire = bytes("[\"BUSINESS\",\"x\"]");
        for (var limits : List.of(new StructureLimits(0, 2, 3, 64, 32),
                new StructureLimits(1, 1, 3, 64, 32), new StructureLimits(1, 2, 2, 64, 32),
                new StructureLimits(1, 2, 3, 7, 32))) {
            assertEquals(LIMIT, assertThrows(CodecFailure.class, () -> read(wire, limits, wire.length)).reason());
        }
        assertEquals(LIMIT, assertThrows(CodecFailure.class, () -> read(wire, DEFAULTS, wire.length - 1)).reason());
    }
}
