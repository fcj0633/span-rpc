package edu.swu.fcj.spanrpc.server;

import edu.swu.fcj.spanrpc.codec.ByteCapacity;
import edu.swu.fcj.spanrpc.codec.CodecFailure;
import edu.swu.fcj.spanrpc.error.RemoteErrorCode;
import edu.swu.fcj.spanrpc.model.ServiceIdentity;
import edu.swu.fcj.spanrpc.protocol.OutboundFrame;
import edu.swu.fcj.spanrpc.protocol.ProtocolAssembly;
import edu.swu.fcj.spanrpc.protocol.ProtocolException;
import edu.swu.fcj.spanrpc.protocol.WireProtocol;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.transport.FrameLease;

import java.lang.reflect.InvocationTargetException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

import static edu.swu.fcj.spanrpc.error.RemoteErrorCode.*;

/** 同步分派一个请求。调用者在业务线程执行，并负责输入帧、响应发送和角色生命周期。 */
public final class ServiceDispatcher {
    private record Service(ServiceDefinition definition, ProtocolAssembly.PreparedService plan) {}

    private final ProtocolAssembly protocol;
    private final Map<ServiceIdentity, Service> services;

    public ServiceDispatcher(ProtocolAssembly protocol, ServiceDefinition... definitions) {
        this.protocol = Objects.requireNonNull(protocol);
        if (definitions == null || definitions.length == 0) {
            throw new IllegalArgumentException("At least one service is required");
        }
        var prepared = new HashMap<ServiceIdentity, Service>();
        for (var definition : definitions) {
            if (definition == null || prepared.containsKey(definition.identity())) {
                throw new IllegalArgumentException("Null or duplicate service definition");
            }
            var plan = protocol.prepare(definition.catalog());
            prepared.put(definition.identity(), new Service(definition, plan));
        }
        services = Map.copyOf(prepared);
    }

    /** 借用调用方持有的完整帧。成功返回的出站帧由调用方发送或关闭。 */
    public OutboundFrame dispatch(FrameLease frame, ByteCapacity capacity, Deadline deadline)
            throws CodecFailure, TimeoutException {
        return dispatch(frame, capacity, deadline, () -> true);
    }

    OutboundFrame dispatch(FrameLease frame, ByteCapacity capacity, Deadline deadline, BooleanSupplier running)
            throws CodecFailure, TimeoutException {
        Objects.requireNonNull(capacity);
        var header = frame.header();
        if (header.kind() != WireProtocol.REQUEST || header.encoding() != WireProtocol.JSON) {
            throw new ProtocolException(ProtocolException.Reason.BRANCH);
        }
        long id = header.requestId();
        checkDeadline(deadline);
        Service service;
        BoundMethod bound;
        ProtocolAssembly.DecodedRequest request;
        try {
            byte[] bytes = frame.borrowBytes();
            var input = protocol.openRequest(bytes, 0, bytes.length);
            service = services.get(input.route().service());
            if (service == null) throw new ProtocolException(ProtocolException.Reason.SERVICE_NOT_FOUND);
            bound = service.definition().findBound(input.route().method())
                    .orElseThrow(() -> new ProtocolException(ProtocolException.Reason.METHOD_NOT_FOUND));
            request = input.readArguments(service.plan(), () -> deadline.expired() || !running.getAsBoolean());
        } catch (ProtocolException invalid) {
            var code = switch (invalid.reason()) {
                case SERVICE_NOT_FOUND -> SERVICE_NOT_FOUND;
                case METHOD_NOT_FOUND, METHOD_UNSUPPORTED -> METHOD_NOT_FOUND;
                default -> REQUEST_PROTOCOL;
            };
            return error(id, code, capacity, deadline);
        } catch (CodecFailure failure) {
            var code = switch (failure.reason()) {
                case RESOURCE -> SERVER_BUSY;
                case INTERNAL -> REMOTE_INTERNAL;
                case STOPPED -> throw failure;
                default -> REQUEST_CONVERSION;
            };
            return error(id, code, capacity, deadline);
        }

        if (bound.serviceMethod() != request.method()) return error(id, REMOTE_INTERNAL, capacity, deadline);
        checkDeadline(deadline);
        if (!running.getAsBoolean()) throw new TimeoutException("Server stopped before invocation");
        Object result;
        try {
            result = bound.method().invoke(bound.target(), request.arguments());
        } catch (InvocationTargetException target) {
            return error(id, RemoteErrorCode.fromTargetException(target), capacity, deadline);
        } catch (IllegalArgumentException invalid) {
            return error(id, REQUEST_PARAMETER, capacity, deadline);
        } catch (IllegalAccessException inaccessible) {
            return error(id, REMOTE_INTERNAL, capacity, deadline);
        }

        checkDeadline(deadline);
        if (bound.method().getReturnType() == void.class) {
            return protocol.writeVoid(service.plan(), request.method(), id);
        }
        try {
            return protocol.writeValue(service.plan(), request.method(), id, result, capacity,
                    () -> deadline.expired() || !running.getAsBoolean());
        } catch (CodecFailure failure) {
            if (failure.reason() == CodecFailure.Reason.STOPPED) throw failure;
            return error(id, RESPONSE_FAILURE, capacity, deadline);
        }
    }

    private OutboundFrame error(long id, RemoteErrorCode code, ByteCapacity capacity, Deadline deadline)
            throws CodecFailure, TimeoutException {
        checkDeadline(deadline);
        return protocol.writeError(id, code, code.evidence(), capacity, deadline::expired);
    }

    private static void checkDeadline(Deadline deadline) throws TimeoutException {
        if (deadline.expired()) throw new TimeoutException("Request deadline exceeded");
    }
}
