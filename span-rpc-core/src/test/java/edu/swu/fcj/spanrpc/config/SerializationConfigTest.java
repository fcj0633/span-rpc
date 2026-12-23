package edu.swu.fcj.spanrpc.config;

import edu.swu.fcj.spanrpc.codec.*;
import edu.swu.fcj.spanrpc.codec.json.JsonValueCodec;
import edu.swu.fcj.spanrpc.error.ErrorBody;
import edu.swu.fcj.spanrpc.error.RemoteErrorCode;
import edu.swu.fcj.spanrpc.model.MethodSignature;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;
import static edu.swu.fcj.spanrpc.codec.Operation.Direction.*;
import static edu.swu.fcj.spanrpc.config.ConfigValidationTest.endpoint;
import static edu.swu.fcj.spanrpc.config.RegistryMode.DIRECT;
import static org.junit.jupiter.api.Assertions.*;

public class SerializationConfigTest {
    public interface Api {
        String echo(String value);
        String echo(int value);
    }

    @Test
    void publicLimitsAreValidatedWithoutChangingInternalZeroLimitContracts() {
        assertEquals(StructureLimits.defaults(), SerializationConfig.defaults().structureLimits());
        assertEquals(PrepareLimits.defaults(), SerializationConfig.defaults().prepareLimits());
        assertEquals(new StructureLimits(1, 2, 3, 64, 32),
                new SerializationConfig(new StructureLimits(1, 2, 3, 64, 32)).structureLimits());
        assertEquals(64, new SerializationConfig(new StructureLimits(64, 4096, 16384, 65536, 32))
                .structureLimits().maxDepth());
        for (var invalid : List.of(
                new StructureLimits(0, 2, 3, 64, 32), new StructureLimits(65, 2, 3, 64, 32),
                new StructureLimits(1, 1, 3, 64, 32), new StructureLimits(1, 4097, 3, 64, 32),
                new StructureLimits(1, 2, 2, 64, 32), new StructureLimits(1, 2, 16385, 64, 32),
                new StructureLimits(1, 2, 3, 63, 32), new StructureLimits(1, 2, 3, 65537, 32),
                new StructureLimits(1, 2, 3, 64, 31), new StructureLimits(1, 2, 3, 64, 33))) {
            assertThrows(IllegalArgumentException.class, () -> new SerializationConfig(invalid));
        }
        assertThrows(NullPointerException.class, () -> new SerializationConfig(null));
        assertEquals(0, new StructureLimits(0, 0, 0, 0, 0).maxDepth());
    }

    @Test
    void actualInstanceLimitsDrivePreparationAndConversionWithCapacityRecovery() throws Exception {
        var limits = new StructureLimits(1, 2, 3, 64, 32);
        var config = new SerializationConfig(limits);
        var client = ClientConfig.create(DIRECT, null, null, null, config);
        var server = ServerConfig.create(DIRECT, null, endpoint("0.0.0.0", 8080), null, config);
        assertSame(config, client.serialization());
        assertSame(config, server.serialization());
        assertEquals(SerializationConfig.defaults(), ClientConfig.create(DIRECT, null, null, null, null).serialization());
        assertEquals(SerializationConfig.defaults(), ServerConfig.create(DIRECT, null, endpoint("0.0.0.0", 8080), null, null).serialization());
        var reference = client.prepareReference(new ReferenceConfig(Api.class, endpoint("127.0.0.1", 8080), null));
        var catalog = reference.catalog();
        var entries = new PlanPreparer().prepare(catalog, client.serialization().prepareLimits(),
                client.serialization().structureLimits());
        var method = catalog.find(new MethodSignature("echo", List.of("java.lang.String"))).orElseThrow();
        var plan = assertInstanceOf(PlanEntry.Ready.class, entries.get(method)).plan();
        var codec = new JsonValueCodec(client.serialization().structureLimits());
        var held = new AtomicInteger();
        ByteCapacity capacity = size -> { held.addAndGet(size); return () -> held.addAndGet(-size); };
        String text = "中".repeat(64);
        var write = new Operation(client.serialization().structureLimits(), 4096, WRITE_ARGUMENTS, () -> {});
        byte[] wire;
        try (var body = BoundedSink.encode(write, capacity, out -> codec.writeArguments(plan, new Object[]{text}, out, write))) {
            wire = new byte[body.length()];
            body.readOnlyBytes().get(wire);
        }
        assertEquals(196, wire.length);
        assertEquals(0, held.get());
        var read = new Operation(server.serialization().structureLimits(), wire.length, READ_ARGUMENTS, () -> {});
        try (var input = new BoundedInput(read, wire, 0, wire.length)) {
            assertArrayEquals(new Object[]{text}, codec.readArguments(plan, input.stream(), read));
            assertEquals(0, input.remaining());
        }

        var excessive = new Operation(limits, 4096, WRITE_ARGUMENTS, () -> {});
        assertEquals(LIMIT, assertThrows(CodecFailure.class, () -> BoundedSink.encode(excessive, capacity,
                out -> codec.writeArguments(plan, new Object[]{"中".repeat(65)}, out, excessive))).reason());
        assertEquals(0, held.get());
        byte[] longWire = ("[\"" + "中".repeat(65) + "\"]").getBytes(StandardCharsets.UTF_8);
        var overRead = new Operation(limits, longWire.length, READ_ARGUMENTS, () -> {});
        try (var input = new BoundedInput(overRead, longWire, 0, longWire.length)) {
            assertEquals(LIMIT, assertThrows(CodecFailure.class, () -> codec.readArguments(plan, input.stream(), overRead)).reason());
        }
        var mismatched = new Operation(StructureLimits.defaults(), 4096, WRITE_ARGUMENTS, () -> {});
        assertEquals(INTERNAL, assertThrows(CodecFailure.class, () -> BoundedSink.encode(mismatched, capacity,
                out -> codec.writeArguments(plan, new Object[]{text}, out, mismatched))).reason());
        assertEquals(0, held.get());
        var refused = new Operation(limits, 4096, WRITE_ARGUMENTS, () -> {});
        assertEquals(RESOURCE, assertThrows(CodecFailure.class, () -> BoundedSink.encode(refused, size -> null,
                out -> codec.writeArguments(plan, new Object[]{text}, out, refused))).reason());
        assertEquals(0, held.get());
    }

    @Test
    void minimumPublicStructureSupportsAllFixedErrorBodyFields() throws Exception {
        var limits = new SerializationConfig(new StructureLimits(1, 2, 3, 64, 32)).structureLimits();
        assertEquals(ErrorBody.MAX_CATEGORY_LENGTH, limits.maxChars());
        for (var code : RemoteErrorCode.values()) {
            var body = code.createBody(code.evidence());
            var operation = new Operation(limits, 4096, WRITE_ERROR, () -> {});
            operation.chargeValues(1);
            operation.enterContainer();
            try {
                operation.checkItem(1);
                operation.checkChildren(2);
                operation.chargeValues(2);
                operation.checkTextLength(body.categoryId().length());
                operation.checkTextLength(body.description().length());
            } finally {
                operation.leaveContainer();
            }
            operation.checkComplete();
            assertEquals(0, operation.remainingValues());
        }
    }
}
