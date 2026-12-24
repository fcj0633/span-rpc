package edu.swu.fcj.spanrpc.protocol;

import edu.swu.fcj.spanrpc.codec.*;
import edu.swu.fcj.spanrpc.config.*;
import edu.swu.fcj.spanrpc.error.*;
import edu.swu.fcj.spanrpc.model.*;
import org.junit.jupiter.api.Test;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import static edu.swu.fcj.spanrpc.protocol.ProtocolException.Reason.*;
import static edu.swu.fcj.spanrpc.protocol.WireProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

public class ProtocolTest {
    public interface Api {
        String echo(String value);
        void done();
        String deliberatelyLongMethodNameThatDoesNotFitTheSmallConfiguredMessageLimit(String value);
        int count();
    }

    public interface TooLong {
        String deliberatelyLongMethodNameThatDoesNotFitTheSmallConfiguredMessageLimit(String value);
    }

    private static final BooleanSupplier RUNNING = () -> false;
    private final WireProtocol wire = new WireProtocol(TransportConfig.defaults());

    @Test
    void goldenHeadersAreBigEndianAndFourBranchesAreDistinct() {
        var fixtures = List.of(
                new FrameHeader(REQUEST, JSON, ARGUMENTS, 0x0102030405060708L, 14, 2),
                new FrameHeader(RESPONSE, JSON, VALUE, Long.MAX_VALUE, 0, 4),
                new FrameHeader(RESPONSE, JSON, VOID, 1, 0, 0),
                new FrameHeader(RESPONSE, JSON, ERROR, 2, 0, 17));
        var hex = List.of("535052430101010001020304050607080000000e00000002",
                "53505243010201017fffffffffffffff0000000000000004",
                "535052430102010200000000000000010000000000000000",
                "535052430102010300000000000000020000000000000011");
        for (int i = 0; i < fixtures.size(); i++) {
            var buffer = ByteBuffer.allocate(26).order(ByteOrder.LITTLE_ENDIAN);
            buffer.position(1);
            wire.writeHeader(fixtures.get(i), buffer);
            assertEquals(hex.get(i), HexFormat.of().formatHex(buffer.array(), 1, 25));
            buffer.position(1);
            assertEquals(fixtures.get(i), wire.readHeader(buffer));
            assertEquals(25, buffer.position());
            assertEquals(ByteOrder.LITTLE_ENDIAN, buffer.order());
        }
        for (var invalid : List.of(new FrameHeader(RESPONSE, 3, VALUE, 1, 0, 4),
                new FrameHeader(RESPONSE, JSON, 255, 1, 0, 4),
                new FrameHeader(RESPONSE, JSON, VOID, 1, 0, 4),
                new FrameHeader(RESPONSE, JSON, VALUE, 1, 1, 4),
                new FrameHeader(REQUEST, JSON, ARGUMENTS, 1, 14, 0))) {
            var read = wire.readHeader(raw(invalid.kind(), invalid.encoding(), invalid.status(), invalid.requestId(),
                    invalid.routeLength(), invalid.bodyLength()));
            assertEquals(invalid, read);
            reject(BRANCH, () -> wire.checkBranch(read));
            var target = ByteBuffer.allocate(24);
            reject(BRANCH, () -> wire.writeHeader(read, target));
            assertEquals(0, target.position());
        }
    }

    @Test
    void checksLengthsFromHeaderAloneAtAllConfiguredBoundaries() {
        for (int limit : List.of(128, 1024 * 1024, 16 * 1024 * 1024)) {
            var check = new WireProtocol(new TransportConfig(limit, 1));
            for (int delta : List.of(-1, 0)) {
                assertEquals(limit + delta, check.readHeader(raw(RESPONSE, JSON, VALUE, 1, 0,
                        limit - HEADER_BYTES + delta)).frameLength());
            }
            for (var bad : List.of(raw(RESPONSE, JSON, VALUE, 1, 0, limit - HEADER_BYTES + 1),
                    raw(RESPONSE, JSON, VALUE, 1, 0, -1), raw(REQUEST, JSON, ARGUMENTS, 1, -1, 1),
                    raw(REQUEST, JSON, ARGUMENTS, 1, Integer.MAX_VALUE, Integer.MAX_VALUE),
                    raw(REQUEST, JSON, ARGUMENTS, 1, MAX_ROUTE_BYTES, Integer.MAX_VALUE))) {
                reject(LENGTH, () -> check.readHeader(bad));
                assertEquals(0, bad.position());
            }
        }
        for (int length : List.of(MAX_ROUTE_BYTES - 1, MAX_ROUTE_BYTES)) {
            assertEquals(length, wire.readHeader(raw(REQUEST, JSON, ARGUMENTS, 1, length, 2)).routeLength());
        }
        reject(LENGTH, () -> wire.readHeader(raw(REQUEST, JSON, ARGUMENTS, 1, MAX_ROUTE_BYTES + 1, 2)));
        reject(HEADER, () -> wire.readHeader(ByteBuffer.allocate(23)));
        reject(HEADER, () -> wire.readHeader(raw(0, JSON, 0, 1, 0, 0)));
        reject(HEADER, () -> wire.readHeader(raw(RESPONSE, JSON, VOID, 0, 0, 0)));
        reject(HEADER, () -> wire.readHeader(raw(RESPONSE, JSON, VOID, -1, 0, 0)));
        reject(HEADER, () -> wire.readHeader(raw(RESPONSE, JSON, VOID, 1, 0, 0).put(4, (byte) 2)));
        reject(HEADER, () -> wire.readHeader(raw(RESPONSE, JSON, VOID, 1, 0, 0).put(0, (byte) 0)));
    }

    @Test
    void routesRoundTripUnicodePrimitiveArraysAndRepeatedTypesInOrder() {
        var service = new ServiceIdentity("包.服务$𐐀", "default", "1.0.0");
        for (var types : List.of(List.<String>of(), List.of("int", "[I", "[Ljava.lang.String;", "int"),
                Collections.nCopies(255, "long"))) {
            var route = new RequestRoute(service, new MethodSignature("调用", types));
            var target = ByteBuffer.allocate(wire.routeLength(route) + 6).order(ByteOrder.LITTLE_ENDIAN);
            target.position(3);
            wire.writeRoute(route, target);
            assertEquals(target.capacity() - 3, target.position());
            assertEquals(route, wire.readRoute(target.array(), 3, target.position() - 3));
        }
        var small = new RequestRoute(new ServiceIdentity("a", "g", "v"), new MethodSignature("m", List.of()));
        byte[] minimal = encodeRoute(small);
        assertEquals(14, minimal.length);
        reject(ROUTE, () -> wire.readRoute(minimal, 0, minimal.length - 1));
        reject(ROUTE, () -> wire.readRoute(Arrays.copyOf(minimal, minimal.length + 1), 0, minimal.length + 1));
        for (byte invalid : new byte[]{' ', (byte) 0xff}) {
            byte[] corrupt = minimal.clone();
            corrupt[2] = invalid;
            reject(ROUTE, () -> wire.readRoute(corrupt, 0, corrupt.length));
        }
        byte[] count = minimal.clone();
        count[count.length - 2] = 1;
        reject(ROUTE, () -> wire.readRoute(count, 0, count.length));
        reject(ROUTE, () -> wire.routeLength(new RequestRoute(service, new MethodSignature("m", Collections.nCopies(256, "int")))));
        reject(ROUTE, () -> wire.routeLength(new RequestRoute(service, new MethodSignature("x\ud800", List.of()))));
        for (int length : List.of(MAX_ROUTE_BYTES - 1, MAX_ROUTE_BYTES)) {
            var route = new RequestRoute(small.service(), new MethodSignature("x".repeat(length - 13), List.of()));
            assertEquals(length, wire.routeLength(route));
            assertEquals(route, wire.readRoute(encodeRoute(route), 0, length));
        }
        reject(ROUTE, () -> wire.routeLength(new RequestRoute(small.service(),
                new MethodSignature("x".repeat(MAX_ROUTE_BYTES - 12), List.of()))));
    }

    @Test
    void realCodecRoundTripChecksOffsetsVoidErrorsExactBudgetAndOwnership() throws Exception {
        var catalog = MethodCatalog.inspect(Api.class);
        try (var codec = CodecAssembly.openDefault(SerializationConfig.defaults())) {
            var protocol = new ProtocolAssembly(new TransportConfig(256, 1), codec);
            var service = protocol.prepare(catalog);
            var echo = catalog.find(new MethodSignature("echo", List.of("java.lang.String"))).orElseThrow();
            var done = catalog.find(new MethodSignature("done", List.of())).orElseThrow();
            var held = new AtomicInteger();
            ByteCapacity capacity = count -> { held.addAndGet(count); return () -> held.addAndGet(-count); };

            int budget = 256 - HEADER_BYTES - wire.routeLength(new RequestRoute(catalog.identity(), echo.signature()));
            String exact = "x".repeat(budget - 4);
            var request = protocol.writeArguments(service, echo, 1, new Object[]{exact}, capacity, RUNNING);
            assertEquals(256, request.header().frameLength());
            var shortTarget = ByteBuffer.allocate(255);
            reject(LENGTH, () -> request.writeTo(shortTarget));
            assertEquals(0, shortTarget.position());
            byte[] bytes = encodeFrame(request);
            var decoded = protocol.readArguments(service, bytes, 3, bytes.length - 3, RUNNING);
            assertEquals(1, decoded.header().requestId());
            assertSame(echo, decoded.method());
            assertArrayEquals(new Object[]{exact}, decoded.arguments());
            assertThrows(CodecFailure.class, () -> protocol.writeArguments(service, echo, 1,
                    new Object[]{exact + "x"}, capacity, RUNNING));
            reject(LENGTH, () -> protocol.readArguments(service, bytes, 3, bytes.length - 4, RUNNING));
            reject(BRANCH, () -> protocol.readValue(service, echo, bytes, 3, bytes.length - 3, RUNNING));
            assertThrows(IllegalStateException.class, () -> request.writeTo(ByteBuffer.allocate(256)));

            var result = protocol.writeValue(service, echo, 1, null, capacity, RUNNING);
            byte[] resultBytes = encodeFrame(result);
            assertNull(protocol.readValue(service, echo, resultBytes, 3, resultBytes.length - 3, RUNNING));
            byte[] empty = encodeFrame(protocol.writeVoid(service, done, 1));
            protocol.readVoid(service, done, empty, 3, empty.length - 3);
            reject(BRANCH, () -> protocol.readVoid(service, echo, empty, 3, empty.length - 3));
            byte[] error = encodeFrame(protocol.writeError(1, RemoteErrorCode.SERVER_BUSY,
                    ExecutionEvidence.NOT_EXECUTED, capacity, RUNNING));
            assertEquals(ExecutionEvidence.NOT_EXECUTED,
                    RemoteErrorCode.map(protocol.readError(error, 3, error.length - 3, RUNNING)).evidence());
            byte[] unknown = "[\"UNKNOWN_WIRE_CODE\",\"message\"]".getBytes(StandardCharsets.UTF_8);
            var unknownFrame = ByteBuffer.allocate(HEADER_BYTES + unknown.length);
            wire.writeHeader(new FrameHeader(RESPONSE, JSON, ERROR, 1, 0, unknown.length), unknownFrame);
            unknownFrame.put(unknown);
            assertEquals(ExecutionEvidence.UNKNOWN,
                    RemoteErrorCode.map(protocol.readError(unknownFrame.array(), 0, unknownFrame.position(), RUNNING)).evidence());
            assertEquals(0, held.get());
        }
    }

    @Test
    void lowFrameLimitRetainsReadyMethodsAndRejectsUnroutableOrForeignMethods() {
        var catalog = MethodCatalog.inspect(Api.class);
        try (var codec = CodecAssembly.openDefault(SerializationConfig.defaults())) {
            var config = new TransportConfig(128, 42);
            var protocol = new ProtocolAssembly(config, codec);
            var service = protocol.prepare(catalog);
            var ready = catalog.find(new MethodSignature("done", List.of())).orElseThrow();
            var unsupported = catalog.entries().entrySet().stream()
                    .filter(e -> e.getKey().methodName().startsWith("deliberately")).findFirst().orElseThrow().getValue();
            assertInstanceOf(PlanEntry.Ready.class, service.entries().get(ready));
            assertEquals(PlanReason.ROUTE, assertInstanceOf(PlanEntry.Unsupported.class, service.entries().get(unsupported)).reason());
            reject(METHOD_UNSUPPORTED, () -> protocol.writeArguments(service, unsupported, 1, new Object[]{"x"}, n -> fail(), RUNNING));
            reject(METHOD_UNSUPPORTED, () -> protocol.prepare(MethodCatalog.inspect(TooLong.class)));
            reject(METHOD_UNSUPPORTED, () -> new ProtocolAssembly(config, codec).writeVoid(service, ready, 1));
            var client = ClientConfig.create(RegistryMode.DIRECT, null, null, null, null, null, config);
            var server = ServerConfig.create(RegistryMode.DIRECT, null, IpEndpoint.ofLiteral("127.0.0.1", 8080), null, null, null, config);
            assertSame(config, client.transport());
            assertSame(config, server.transport());
            assertEquals(TransportConfig.defaults(), ClientConfig.create(RegistryMode.DIRECT, null, null, null, null).transport());
            assertThrows(IllegalArgumentException.class, () -> new TransportConfig(127, 1));
            assertThrows(IllegalArgumentException.class, () -> new TransportConfig(16 * 1024 * 1024 + 1, 1));
            assertThrows(IllegalArgumentException.class, () -> new TransportConfig(128, 0));
        }
    }

    @Test
    void incomingRoutesOnlySelectTheMatchingTrustedSignature() throws Exception {
        var catalog = MethodCatalog.inspect(Api.class);
        try (var codec = CodecAssembly.openDefault(SerializationConfig.defaults())) {
            var protocol = new ProtocolAssembly(TransportConfig.defaults(), codec);
            var service = protocol.prepare(catalog);
            var route = new RequestRoute(catalog.identity(), new MethodSignature("count", List.of("int")));
            byte[] missing = requestWith(route);
            reject(METHOD_NOT_FOUND, () -> protocol.readArguments(service, missing, 0, missing.length, RUNNING));
            byte[] foreign = requestWith(new RequestRoute(
                    new ServiceIdentity(catalog.identity().interfaceName(), "other", "1.0.0"), route.method()));
            reject(SERVICE_NOT_FOUND, () -> protocol.readArguments(service, foreign, 0, foreign.length, RUNNING));
            missing[HEADER_BYTES + 2] = (byte) 0xff;
            reject(ROUTE, () -> protocol.readArguments(service, missing, 0, missing.length, RUNNING));
        }
    }

    private byte[] requestWith(RequestRoute route) {
        byte[] encoded = encodeRoute(route);
        var frame = ByteBuffer.allocate(HEADER_BYTES + encoded.length + 2);
        wire.writeHeader(new FrameHeader(REQUEST, JSON, ARGUMENTS, 1, encoded.length, 2), frame);
        return frame.put(encoded).put((byte) '[').put((byte) ']').array();
    }

    private byte[] encodeRoute(RequestRoute route) {
        var buffer = ByteBuffer.allocate(wire.routeLength(route));
        wire.writeRoute(route, buffer);
        return buffer.array();
    }

    private static ByteBuffer raw(int kind, int codec, int status, long id, int route, int body) {
        return ByteBuffer.allocate(HEADER_BYTES).putInt(MAGIC).put((byte) VERSION).put((byte) kind)
                .put((byte) codec).put((byte) status).putLong(id).putInt(route).putInt(body).flip();
    }

    private static byte[] encodeFrame(OutboundFrame frame) throws CodecFailure {
        try (frame) {
            var buffer = ByteBuffer.allocate(frame.header().frameLength() + 3);
            buffer.position(3);
            frame.writeTo(buffer);
            return buffer.array();
        }
    }

    private static void reject(ProtocolException.Reason reason, org.junit.jupiter.api.function.Executable action) {
        assertEquals(reason, assertThrows(ProtocolException.class, action).reason());
    }
}
