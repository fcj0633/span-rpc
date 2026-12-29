package edu.swu.fcj.spanrpc.server;

import edu.swu.fcj.spanrpc.codec.ByteCapacity;
import edu.swu.fcj.spanrpc.codec.CodecAssembly;
import edu.swu.fcj.spanrpc.config.SerializationConfig;
import edu.swu.fcj.spanrpc.config.TransportConfig;
import edu.swu.fcj.spanrpc.error.RemoteErrorCode;
import edu.swu.fcj.spanrpc.model.MethodSignature;
import edu.swu.fcj.spanrpc.model.ServiceIdentity;
import edu.swu.fcj.spanrpc.protocol.FrameHeader;
import edu.swu.fcj.spanrpc.protocol.ProtocolAssembly;
import edu.swu.fcj.spanrpc.protocol.RequestRoute;
import edu.swu.fcj.spanrpc.protocol.WireProtocol;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;
import edu.swu.fcj.spanrpc.transport.FrameAdmission;
import edu.swu.fcj.spanrpc.transport.FrameLease;
import edu.swu.fcj.spanrpc.transport.FrameReceiver;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static edu.swu.fcj.spanrpc.protocol.WireProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

class ServiceDispatcherTest {
    interface Parent { String name(String value); }
    interface First extends Parent {
        String name(Integer value);
        void clear();
        String large();
        default void local() { fail("default method entered"); }
    }
    interface Second { String name(String value); }

    static class Target implements First {
        int entered;
        @Override public String name(String value) { entered++; return value; }
        @Override public String name(Integer value) { entered++; return "integer"; }
        @Override public void clear() { entered++; }
        @Override public String large() { entered++; return "x".repeat(2048); }
        public void extra() { fail("implementation-only method entered"); }
    }

    private static final TransportConfig CONFIG = new TransportConfig(1024, 5000);
    private static final WireProtocol WIRE = new WireProtocol(CONFIG);
    private static final MethodSignature STRING_NAME = new MethodSignature("name", List.of("java.lang.String"));
    private final CodecAssembly codec = CodecAssembly.openDefault(SerializationConfig.defaults());
    private final ProtocolAssembly protocol = new ProtocolAssembly(CONFIG, codec);
    private final Target target = new Target();
    private final ServiceDefinition first = ServiceDefinition.prepare(First.class, target);
    private final ServiceDefinition second = ServiceDefinition.prepare(Second.class, (Second) value -> "second");
    private final ServiceDispatcher dispatcher = new ServiceDispatcher(protocol, first, second);
    private int held;
    private final ByteCapacity capacity = size -> {
        held += size;
        return () -> held -= size;
    };

    @AfterEach void close() {
        codec.close();
        assertEquals(0, held);
    }

    @Test void usesTheFullServiceAndDeclaredOverloadEvenForNull() throws Exception {
        var integer = new MethodSignature("name", List.of("java.lang.Integer"));
        assertEquals("null", body(call(first.identity(), STRING_NAME, "[null]"), VALUE));
        assertEquals("\"integer\"", body(call(first.identity(), integer, "[null]"), VALUE));
        assertEquals("\"second\"", body(call(second.identity(), STRING_NAME, "[null]"), VALUE));
        assertEquals(2, target.entered);
    }

    @Test void rejectsDuplicateServicesAndUnknownRoutesBeforeDecodingOrInvoking() throws Exception {
        var duplicate = ServiceDefinition.prepare(First.class, new Target());
        assertThrows(IllegalArgumentException.class, () -> new ServiceDispatcher(protocol, first, duplicate));
        var wrongGroup = new ServiceIdentity(First.class.getName(), "other", first.identity().version());
        assertError(RemoteErrorCode.SERVICE_NOT_FOUND, call(wrongGroup, STRING_NAME, "bad"));
        for (String name : List.of("extra", "local", "toString")) {
            assertError(RemoteErrorCode.METHOD_NOT_FOUND, call(first.identity(), new MethodSignature(name, List.of()), "bad"));
        }
        assertError(RemoteErrorCode.REQUEST_CONVERSION, call(first.identity(), STRING_NAME, "bad"));
        assertEquals(0, target.entered);
    }

    @Test void distinguishesVoidAndResponseFailureAfterEntry() throws Exception {
        assertEquals("", body(call(first.identity(), new MethodSignature("clear", List.of()), "[]"), VOID));
        assertError(RemoteErrorCode.RESPONSE_FAILURE,
                call(first.identity(), new MethodSignature("large", List.of()), "[]"));
        assertEquals(2, target.entered);
    }

    @Test void classifiesTargetExceptionsOnlyAtTheInvocationBoundaryAndPropagatesErrors() throws Exception {
        Second business = value -> { throw new IllegalArgumentException("private detail"); };
        var service = new ServiceDispatcher(protocol, ServiceDefinition.prepare(Second.class, business));
        assertError(RemoteErrorCode.BUSINESS, exchange(service, second.identity(), STRING_NAME, "[null]", deadline()));
        Second fatal = value -> { throw new AssertionError("fatal"); };
        var failing = new ServiceDispatcher(protocol, ServiceDefinition.prepare(Second.class, fatal));
        var failure = assertThrows(AssertionError.class,
                () -> exchange(failing, second.identity(), STRING_NAME, "[null]", deadline()));
        assertEquals("fatal", failure.getMessage());
    }

    @Test void expiredRequestsDoNotEnterBusiness() {
        var expired = Deadline.fromStart(() -> 1_000_000L, 0, 1);
        assertThrows(TimeoutException.class, () -> exchange(dispatcher, first.identity(), STRING_NAME, "[null]", expired));
        assertEquals(0, target.entered);
    }

    private static Deadline deadline() { return Deadline.afterMillis(NanoClock.SYSTEM, 5000); }

    private byte[] call(ServiceIdentity identity, MethodSignature method, String json) throws Exception {
        return exchange(dispatcher, identity, method, json, deadline());
    }

    // 用真实帧接收器取得租约。直接组织路由，覆盖正常客户端不会发送的非法请求。
    private byte[] exchange(ServiceDispatcher server, ServiceIdentity identity, MethodSignature method,
                            String json, Deadline deadline) throws Exception {
        var route = new RequestRoute(identity, method);
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        var header = new FrameHeader(REQUEST, JSON, ARGUMENTS, 73, WIRE.routeLength(route), body.length);
        var bytes = ByteBuffer.allocate(header.frameLength());
        WIRE.writeHeader(header, bytes);
        WIRE.writeRoute(route, bytes);
        bytes.put(body);
        var received = new AtomicReference<FrameLease>();
        var channel = new EmbeddedChannel(new FrameReceiver(CONFIG, new FrameAdmission(1, capacity),
                NanoClock.SYSTEM, (ch, frame) -> received.compareAndSet(null, frame)));
        try {
            channel.writeInbound(Unpooled.wrappedBuffer(bytes.array()));
            try (var frame = received.get(); var reply = server.dispatch(frame, capacity, deadline)) {
                assertEquals(73, reply.header().requestId());
                assertEquals(RESPONSE, reply.header().kind());
                var result = ByteBuffer.allocate(reply.header().frameLength());
                reply.writeTo(result);
                return result.array();
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    private static String body(byte[] bytes, int status) {
        assertEquals(status, WIRE.readHeader(ByteBuffer.wrap(bytes)).status());
        return new String(bytes, HEADER_BYTES, bytes.length - HEADER_BYTES, StandardCharsets.UTF_8);
    }

    private void assertError(RemoteErrorCode code, byte[] bytes) throws Exception {
        var error = protocol.readError(bytes, 0, bytes.length, () -> false);
        assertEquals(code.createBody(code.evidence()), error);
    }
}
