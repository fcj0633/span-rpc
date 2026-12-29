package edu.swu.fcj.spanrpc.protocol;

import edu.swu.fcj.spanrpc.codec.*;
import edu.swu.fcj.spanrpc.config.TransportConfig;
import edu.swu.fcj.spanrpc.error.ErrorBody;
import edu.swu.fcj.spanrpc.error.ExecutionEvidence;
import edu.swu.fcj.spanrpc.error.RemoteErrorCode;
import edu.swu.fcj.spanrpc.model.MethodCatalog;
import edu.swu.fcj.spanrpc.model.ServiceMethod;
import java.nio.ByteBuffer;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;

import static edu.swu.fcj.spanrpc.protocol.ProtocolException.Reason.*;
import static edu.swu.fcj.spanrpc.protocol.WireProtocol.*;

/** 本地目录、帧及业务区装配。传输拥有者负责接纳、缓冲和响应匹配。 */
public final class ProtocolAssembly {
    private final WireProtocol wire;
    private final CodecAssembly codec;

    public ProtocolAssembly(TransportConfig config, CodecAssembly codec) {
        this.wire = new WireProtocol(config);
        this.codec = Objects.requireNonNull(codec);
    }

    public PreparedService prepare(MethodCatalog catalog) {
        var methods = codec.prepare(catalog);
        var entries = new IdentityHashMap<ServiceMethod, PlanEntry>(methods.entries());
        var lengths = new IdentityHashMap<ServiceMethod, Integer>();
        for (var entry : entries.entrySet()) {
            if (!(entry.getValue() instanceof PlanEntry.Ready)) continue;
            try {
                lengths.put(entry.getKey(), wire.routeLength(new RequestRoute(catalog.identity(), entry.getKey().signature())));
            } catch (ProtocolException invalid) {
                entry.setValue(new PlanEntry.Unsupported(PlanReason.ROUTE, "route"));
            }
        }
        if (lengths.isEmpty()) throw new ProtocolException(METHOD_UNSUPPORTED);
        return new PreparedService(this, catalog, methods, Map.copyOf(entries), Map.copyOf(lengths));
    }

    public static final class PreparedService {
        private final ProtocolAssembly owner;
        private final MethodCatalog catalog;
        private final CodecAssembly.PreparedMethods methods;
        private final Map<ServiceMethod, PlanEntry> entries;
        private final Map<ServiceMethod, Integer> lengths;

        private PreparedService(ProtocolAssembly owner, MethodCatalog catalog, CodecAssembly.PreparedMethods methods,
                                Map<ServiceMethod, PlanEntry> entries, Map<ServiceMethod, Integer> lengths) {
            this.owner = owner;
            this.catalog = catalog;
            this.methods = methods;
            this.entries = entries;
            this.lengths = lengths;
        }

        public Map<ServiceMethod, PlanEntry> entries() { return entries; }
    }

    public OutboundFrame writeArguments(PreparedService service, ServiceMethod method, long id, Object[] arguments,
                                        ByteCapacity capacity, BooleanSupplier stop) throws CodecFailure {
        ready(service, method);
        int routeLength = service.lengths.get(method);
        var route = new RequestRoute(service.catalog.identity(), method.signature());
        validateId(id);
        SealedBody body = codec.writeArguments(service.methods, method, arguments, wire.bodyLimit(routeLength), capacity, stop);
        return outbound(REQUEST, ARGUMENTS, id, routeLength, route, body);
    }

    public OutboundFrame writeValue(PreparedService service, ServiceMethod method, long id, Object value,
                                    ByteCapacity capacity, BooleanSupplier stop) throws CodecFailure {
        ready(service, method);
        validateId(id);
        SealedBody body = codec.writeValue(service.methods, method, value, wire.bodyLimit(0), capacity, stop);
        return outbound(RESPONSE, VALUE, id, 0, null, body);
    }

    public OutboundFrame writeVoid(PreparedService service, ServiceMethod method, long id) {
        if (!returnsVoid(service, method)) throw new ProtocolException(BRANCH);
        return new OutboundFrame(wire, new FrameHeader(RESPONSE, JSON, VOID, id, 0, 0), null, null);
    }

    public OutboundFrame writeError(long id, RemoteErrorCode code, ExecutionEvidence evidence,
                                    ByteCapacity capacity, BooleanSupplier stop) throws CodecFailure {
        validateId(id);
        SealedBody body = codec.writeError(code, evidence, wire.bodyLimit(0), capacity, stop);
        return outbound(RESPONSE, ERROR, id, 0, null, body);
    }

    private OutboundFrame outbound(int kind, int status, long id, int routeLength, RequestRoute route,
                                   SealedBody body) throws CodecFailure {
        try {
            var header = new FrameHeader(kind, JSON, status, id, routeLength, body.length());
            wire.checkBranch(header);
            return new OutboundFrame(wire, header, route, body);
        } catch (RuntimeException | Error failure) {
            try { body.close(); } catch (CodecFailure cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    public record DecodedRequest(FrameHeader header, ServiceMethod method, Object[] arguments) {}

    public DecodedRequest readArguments(PreparedService service, byte[] bytes, int offset, int length,
                                        BooleanSupplier stop) throws CodecFailure {
        own(service);
        return openRequest(bytes, offset, length).readArguments(service, stop);
    }

    /** 先读取有界路由，选择本地服务后才能按其声明恢复参数。 */
    public InboundRequest openRequest(byte[] bytes, int offset, int length) {
        var header = complete(bytes, offset, length, REQUEST, ARGUMENTS);
        var route = wire.readRoute(bytes, offset + HEADER_BYTES, header.routeLength());
        return new InboundRequest(header, route, bytes, offset + HEADER_BYTES + header.routeLength());
    }

    /** 只在本次完整帧借用期间有效。调用方不能在解析后修改或归还底层字节。 */
    public final class InboundRequest {
        private final FrameHeader header;
        private final RequestRoute route;
        private final byte[] bytes;
        private final int bodyOffset;

        private InboundRequest(FrameHeader header, RequestRoute route, byte[] bytes, int bodyOffset) {
            this.header = header;
            this.route = route;
            this.bytes = bytes;
            this.bodyOffset = bodyOffset;
        }

        public RequestRoute route() { return route; }

        public DecodedRequest readArguments(PreparedService service, BooleanSupplier stop) throws CodecFailure {
            own(service);
            if (!service.catalog.identity().equals(route.service())) throw new ProtocolException(SERVICE_NOT_FOUND);
            var method = service.catalog.find(route.method()).orElseThrow(() -> new ProtocolException(METHOD_NOT_FOUND));
            ready(service, method);
            var arguments = codec.readArguments(service.methods, method, bytes, bodyOffset,
                    header.bodyLength(), header.bodyLength(), stop);
            return new DecodedRequest(header, method, arguments);
        }
    }

    /** 调用方须先核对本地连接/尝试匹配，再恢复对应方法声明。 */
    public Object readValue(PreparedService service, ServiceMethod method, byte[] bytes, int offset, int length,
                            BooleanSupplier stop) throws CodecFailure {
        if (returnsVoid(service, method)) throw new ProtocolException(BRANCH);
        var header = complete(bytes, offset, length, RESPONSE, VALUE);
        return codec.readValue(service.methods, method, bytes, offset + HEADER_BYTES,
                header.bodyLength(), header.bodyLength(), stop);
    }

    public void readVoid(PreparedService service, ServiceMethod method, byte[] bytes, int offset, int length) {
        if (!returnsVoid(service, method)) throw new ProtocolException(BRANCH);
        complete(bytes, offset, length, RESPONSE, VOID);
    }

    public ErrorBody readError(byte[] bytes, int offset, int length, BooleanSupplier stop) throws CodecFailure {
        var header = complete(bytes, offset, length, RESPONSE, ERROR);
        return codec.readError(bytes, offset + HEADER_BYTES, header.bodyLength(), header.bodyLength(), stop);
    }

    private FrameHeader complete(byte[] bytes, int offset, int length, int kind, int status) {
        Objects.checkFromIndexSize(offset, length, bytes.length);
        var header = wire.readHeader(ByteBuffer.wrap(bytes, offset, length));
        if (header.frameLength() != length) throw new ProtocolException(LENGTH);
        wire.checkBranch(header);
        if (header.kind() != kind || header.status() != status) throw new ProtocolException(BRANCH);
        return header;
    }

    private void own(PreparedService service) {
        if (service == null || service.owner != this) throw new ProtocolException(METHOD_UNSUPPORTED);
    }

    private MethodPlan ready(PreparedService service, ServiceMethod method) {
        own(service);
        if (method == null || !(service.entries.get(method) instanceof PlanEntry.Ready ready)) {
            throw new ProtocolException(METHOD_UNSUPPORTED);
        }
        return ready.plan();
    }

    private boolean returnsVoid(PreparedService service, ServiceMethod method) {
        return ValueTypes.erasure(ready(service, method).result()) == void.class;
    }

    private static void validateId(long id) {
        if (id <= 0) throw new ProtocolException(HEADER);
    }
}
