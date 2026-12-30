package edu.swu.fcj.spanrpc.client;

import edu.swu.fcj.spanrpc.codec.CodecAssembly;
import edu.swu.fcj.spanrpc.codec.CodecFailure;
import edu.swu.fcj.spanrpc.codec.PlanEntry;
import edu.swu.fcj.spanrpc.config.CallOverrides;
import edu.swu.fcj.spanrpc.config.ClientConfig;
import edu.swu.fcj.spanrpc.config.IpEndpoint;
import edu.swu.fcj.spanrpc.config.PreparedReference;
import edu.swu.fcj.spanrpc.config.ReferenceConfig;
import edu.swu.fcj.spanrpc.config.RegistryMode;
import edu.swu.fcj.spanrpc.error.ExecutionEvidence;
import edu.swu.fcj.spanrpc.error.ExecutionSummary;
import edu.swu.fcj.spanrpc.error.Failure;
import edu.swu.fcj.spanrpc.error.FailureStage;
import edu.swu.fcj.spanrpc.error.RemoteErrorCode;
import edu.swu.fcj.spanrpc.error.RpcErrorCode;
import edu.swu.fcj.spanrpc.error.RpcException;
import edu.swu.fcj.spanrpc.model.ServiceMethod;
import edu.swu.fcj.spanrpc.protocol.ProtocolAssembly;
import edu.swu.fcj.spanrpc.protocol.ProtocolException;
import edu.swu.fcj.spanrpc.protocol.WireProtocol;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;
import edu.swu.fcj.spanrpc.transport.FrameLease;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;

/** 固定地址的同步客户端，连续调用可共用一条连接。 */
public final class DirectClient implements AutoCloseable {
    private static final Object[] NO_ARGUMENTS = {};

    private final ClientConfig config;
    private final CodecAssembly codec;
    private final ProtocolAssembly protocol;
    private boolean calling;
    private boolean closed;
    // 仅接纳后的调用或空闲时的 close 可访问。
    private DirectConnection connection;

    public DirectClient(ClientConfig config) {
        this.config = Objects.requireNonNull(config);
        if (config.mode() != RegistryMode.DIRECT) throw new IllegalArgumentException("Expected DIRECT configuration");
        codec = CodecAssembly.openDefault(config.serialization());
        protocol = new ProtocolAssembly(config.transport(), codec);
    }

    public <T> T refer(Class<T> service, IpEndpoint target) {
        return refer(service, target, null);
    }

    public <T> T refer(Class<T> service, IpEndpoint target, CallOverrides overrides) {
        checkOpen();
        var reference = config.prepareReference(new ReferenceConfig(service, target, overrides));
        var plan = protocol.prepare(reference.catalog());
        return service.cast(Proxy.newProxyInstance(service.getClassLoader(), new Class<?>[]{service},
                (proxy, method, arguments) -> invoke(proxy, method, arguments, reference, plan)));
    }

    private Object invoke(Object proxy, Method method, Object[] arguments, PreparedReference reference,
                          ProtocolAssembly.PreparedService plan) {
        if (method.getDeclaringClass() == Object.class) {
            return switch (method.getName()) {
                case "equals" -> proxy == arguments[0];
                case "hashCode" -> System.identityHashCode(proxy);
                case "toString" -> "SpanRPC proxy[" + reference.identity().interfaceName()
                        + ", " + reference.directTarget() + "]";
                default -> throw new AssertionError(method);
            };
        }
        var deadline = Deadline.afterMillis(NanoClock.SYSTEM, reference.policy().timeoutMillis());
        var targetMethod = reference.catalog().resolveLocal(method).orElse(null);
        if (targetMethod == null || !(plan.entries().get(targetMethod) instanceof PlanEntry.Ready)) {
            throw local(RpcErrorCode.METHOD_NOT_FOUND, FailureStage.REFERENCE, ExecutionSummary.empty());
        }
        var call = beginCall();
        try (call) {
            return exchange(call, reference.directTarget(), plan, targetMethod, arguments, deadline);
        } catch (IOException failure) {
            throw local(RpcErrorCode.INTERNAL, FailureStage.LIFECYCLE, call.evidence());
        }
    }

    private Object exchange(Call call, IpEndpoint target, ProtocolAssembly.PreparedService plan,
                            ServiceMethod targetMethod, Object[] arguments, Deadline deadline) {
        FailureStage stage = FailureStage.REQUEST_ENCODE;
        try {
            checkProgress(deadline);
            call.open(target, deadline);
            try (var request = protocol.writeArguments(plan, targetMethod, call.attempt.id(),
                    arguments == null ? NO_ARGUMENTS : arguments, connection::reserve, deadline::expired)) {
                checkProgress(deadline);
                stage = FailureStage.CONNECT;
                call.attempted = true;
                connection.connect(config.connectTimeoutMillis(), deadline);
                checkProgress(deadline);
                stage = FailureStage.SEND;
                connection.send(call.attempt, request, deadline);
            }
            stage = FailureStage.RESPONSE_DECODE;
            var response = call.attempt.receive(deadline);
            checkProgress(deadline);
            Object value;
            try {
                value = decode(plan, targetMethod, response, deadline);
            } catch (RpcException remoteError) {
                call.reusable = true;
                throw remoteError;
            }
            checkProgress(deadline);
            call.reusable = true;
            return value;
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw local(RpcErrorCode.INTERRUPTED, FailureStage.CALL_CONTROL, call.evidence());
        } catch (TimeoutException failure) {
            throw timeout(call);
        } catch (CodecFailure failure) {
            if (deadline.expired()) throw timeout(call);
            var code = switch (failure.reason()) {
                case RESOURCE -> RpcErrorCode.CLIENT_RESOURCE;
                case INTERNAL -> RpcErrorCode.INTERNAL;
                default -> RpcErrorCode.CONVERSION;
            };
            throw local(code, stage, call.evidence());
        } catch (ProtocolException failure) {
            if (deadline.expired()) throw timeout(call);
            throw local(RpcErrorCode.PROTOCOL, stage, call.evidence());
        } catch (ExecutionException failure) {
            if (deadline.expired()) throw timeout(call);
            var code = failure.getCause() instanceof ProtocolException ? RpcErrorCode.PROTOCOL : transportCode(stage);
            throw local(code, stage, call.evidence());
        } catch (IOException | IllegalStateException | RejectedExecutionException failure) {
            if (deadline.expired()) throw timeout(call);
            throw local(transportCode(stage), stage, call.evidence());
        }
    }

    private Object decode(ProtocolAssembly.PreparedService plan, ServiceMethod method,
                          FrameLease response, Deadline deadline)
            throws CodecFailure, TimeoutException, InterruptedException {
        byte[] bytes = response.borrowBytes();
        if (response.header().status() == WireProtocol.ERROR) {
            var error = protocol.readError(bytes, 0, bytes.length, deadline::expired);
            checkProgress(deadline);
            var mapped = RemoteErrorCode.map(error);
            throw new RpcException(mapped.failure(), ExecutionSummary.empty().append(mapped.evidence()));
        }
        if (method.canonicalView().descriptor().returnType() == void.class) {
            protocol.readVoid(plan, method, bytes, 0, bytes.length);
            return null;
        }
        return protocol.readValue(plan, method, bytes, 0, bytes.length, deadline::expired);
    }

    private synchronized void checkOpen() {
        if (closed) throw local(RpcErrorCode.CLOSING, FailureStage.LIFECYCLE, ExecutionSummary.empty());
    }

    private synchronized Call beginCall() {
        checkOpen();
        if (calling) throw local(RpcErrorCode.CLIENT_RESOURCE, FailureStage.CLIENT_ADMISSION, ExecutionSummary.empty());
        calling = true;
        return new Call();
    }

    private void endCall(boolean reusable) throws IOException {
        synchronized (this) {
            if (reusable && !closed) {
                calling = false;
                return;
            }
        }
        try {
            retireConnection();
        } finally {
            boolean release;
            synchronized (this) {
                calling = false;
                release = closed;
            }
            if (release) codec.close();
        }
    }

    private void retireConnection() throws IOException {
        var retiring = connection;
        connection = null;
        if (retiring == null) return;
        try {
            retiring.close();
        } catch (IOException | RuntimeException | Error failure) {
            synchronized (this) { closed = true; }
            throw failure;
        }
    }

    @Override public void close() {
        boolean release;
        synchronized (this) {
            if (closed) return;
            closed = true;
            release = !calling;
        }
        if (release) {
            try {
                retireConnection();
            } catch (IOException failure) {
                throw local(RpcErrorCode.INTERNAL, FailureStage.LIFECYCLE, ExecutionSummary.empty());
            } finally {
                codec.close();
            }
        }
    }

    private static void checkProgress(Deadline deadline) throws TimeoutException, InterruptedException {
        if (deadline.expired()) throw new TimeoutException();
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }

    private static RpcErrorCode transportCode(FailureStage stage) {
        return switch (stage) {
            case CONNECT -> RpcErrorCode.CONNECTION;
            case SEND -> RpcErrorCode.SEND;
            case RESPONSE_DECODE -> RpcErrorCode.COMMUNICATION;
            default -> RpcErrorCode.INTERNAL;
        };
    }

    private final class Call implements AutoCloseable {
        private DirectConnection.Attempt attempt;
        private boolean attempted;
        private boolean reusable;

        void open(IpEndpoint target, Deadline deadline) throws IOException, TimeoutException, InterruptedException {
            if (connection == null || !connection.reusableFor(target)) {
                retireConnection();
                checkProgress(deadline);
                connection = new DirectConnection(config.transport(), target);
            }
            attempt = connection.begin();
        }

        ExecutionSummary evidence() {
            var summary = ExecutionSummary.empty();
            if (!attempted) return summary;
            return summary.append(attempt.submitted() ? ExecutionEvidence.UNKNOWN : ExecutionEvidence.NOT_EXECUTED);
        }

        @Override public void close() throws IOException {
            boolean finished = false;
            try {
                if (attempt != null) connection.finish(attempt);
                finished = true;
            } finally {
                endCall(finished && reusable);
            }
        }
    }

    private static RpcException timeout(Call call) {
        return local(RpcErrorCode.TIMEOUT, FailureStage.CALL_CONTROL, call.evidence());
    }

    private static RpcException local(RpcErrorCode code, FailureStage stage, ExecutionSummary summary) {
        return new RpcException(Failure.local(code, stage), summary);
    }
}
