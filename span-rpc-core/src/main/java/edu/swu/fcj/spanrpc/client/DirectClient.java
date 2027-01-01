package edu.swu.fcj.spanrpc.client;

import edu.swu.fcj.spanrpc.codec.CodecAssembly;
import edu.swu.fcj.spanrpc.codec.CodecFailure;
import edu.swu.fcj.spanrpc.codec.PlanEntry;
import edu.swu.fcj.spanrpc.config.CallOverrides;
import edu.swu.fcj.spanrpc.config.ClientConfig;
import edu.swu.fcj.spanrpc.config.IpEndpoint;
import edu.swu.fcj.spanrpc.config.LoadBalanceMode;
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
import edu.swu.fcj.spanrpc.lifecycle.CleanupReport;
import edu.swu.fcj.spanrpc.lifecycle.CloseRequest;
import edu.swu.fcj.spanrpc.lifecycle.LifecycleModel;
import edu.swu.fcj.spanrpc.lifecycle.LifecycleState;
import edu.swu.fcj.spanrpc.lifecycle.LifecycleWait;
import edu.swu.fcj.spanrpc.model.ServiceMethod;
import edu.swu.fcj.spanrpc.protocol.ProtocolAssembly;
import edu.swu.fcj.spanrpc.protocol.ProtocolException;
import edu.swu.fcj.spanrpc.protocol.WireProtocol;
import edu.swu.fcj.spanrpc.registry.ServiceDiscovery;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;
import edu.swu.fcj.spanrpc.transport.FrameLease;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/** 同步 TCP 客户端，一条连接可承载多个在途调用。 */
public final class DirectClient implements AutoCloseable {
    private static final Object[] NO_ARGUMENTS = {};

    private final ClientConfig config;
    private final CodecAssembly codec;
    private final ProtocolAssembly protocol;
    private final LifecycleModel lifecycle;
    private final ServiceDiscovery discovery;
    private final NanoClock clock;
    private int active;
    private int discovering;
    private Long closedAtNanos;
    private boolean retiring;
    private DirectConnection connection;
    private DirectConnection residual;

    public DirectClient(ClientConfig config) {
        this(config, null);
    }

    public DirectClient(ClientConfig config, ServiceDiscovery discovery) {
        this(config, discovery, NanoClock.SYSTEM);
    }

    DirectClient(ClientConfig config, ServiceDiscovery discovery, NanoClock clock) {
        this.config = Objects.requireNonNull(config);
        if ((config.mode() == RegistryMode.NACOS) != (discovery != null)) {
            throw new IllegalArgumentException("Registry mode and discovery must match");
        }
        this.discovery = discovery;
        this.clock = Objects.requireNonNull(clock);
        lifecycle = new LifecycleModel(clock, config.lifecycle());
        codec = CodecAssembly.openDefault(config.serialization());
        protocol = new ProtocolAssembly(config.transport(), codec);
    }

    public synchronized void start() {
        checkOpen();
        var deadline = lifecycle.beginStart();
        if (!lifecycle.finishStart(deadline, null)) {
            codec.close();
            throw new RpcException(lifecycle.startOutcome().orElseThrow().failure());
        }
    }

    public synchronized LifecycleState state() { return lifecycle.state(); }

    public <T> T refer(Class<T> service) {
        return refer(service, null, null);
    }

    public <T> T refer(Class<T> service, IpEndpoint target) {
        return refer(service, target, null);
    }

    public <T> T refer(Class<T> service, IpEndpoint target, CallOverrides overrides) {
        checkOpen();
        var reference = config.prepareReference(new ReferenceConfig(service, target, overrides));
        var plan = protocol.prepare(reference.catalog());
        var cursor = new AtomicInteger();
        checkOpen();
        return service.cast(Proxy.newProxyInstance(service.getClassLoader(), new Class<?>[]{service},
                (proxy, method, arguments) -> invoke(proxy, method, arguments, reference, plan, cursor)));
    }

    private Object invoke(Object proxy, Method method, Object[] arguments, PreparedReference reference,
                          ProtocolAssembly.PreparedService plan, AtomicInteger cursor) {
        if (method.getDeclaringClass() == Object.class) {
            return switch (method.getName()) {
                case "equals" -> proxy == arguments[0];
                case "hashCode" -> System.identityHashCode(proxy);
                case "toString" -> "SpanRPC proxy[" + reference.identity().interfaceName()
                        + ", " + (discovery == null ? reference.directTarget() : config.mode()) + "]";
                default -> throw new AssertionError(method);
            };
        }
        var deadline = Deadline.afterMillis(clock, reference.policy().timeoutMillis());
        var targetMethod = reference.catalog().resolveLocal(method).orElse(null);
        if (targetMethod == null || !(plan.entries().get(targetMethod) instanceof PlanEntry.Ready)) {
            throw local(RpcErrorCode.METHOD_NOT_FOUND, FailureStage.REFERENCE, ExecutionSummary.empty());
        }
        var call = discovery == null ? beginCall(reference.directTarget())
                : discoverAndBegin(reference, deadline, cursor);
        try (call) {
            return exchange(call, plan, targetMethod, arguments, deadline);
        } catch (IOException failure) {
            throw local(RpcErrorCode.INTERNAL, FailureStage.LIFECYCLE, call.evidence());
        }
    }

    private Call discoverAndBegin(PreparedReference reference, Deadline deadline, AtomicInteger cursor) {
        synchronized (this) {
            checkAdmission();
            discovering++;
        }
        boolean resolving = true;
        try {
            var targets = discovery.discover(reference.identity(), deadline);
            synchronized (this) {
                discovering--;
                resolving = false;
                notifyAll();
                checkOpen();
                if (deadline.expired()) {
                    throw local(RpcErrorCode.TIMEOUT, FailureStage.DISCOVERY, ExecutionSummary.empty());
                }
                if (targets.isEmpty()) {
                    throw local(RpcErrorCode.NO_AVAILABLE_INSTANCE, FailureStage.DISCOVERY, ExecutionSummary.empty());
                }
                int index = reference.policy().balance() == LoadBalanceMode.RANDOM
                        ? ThreadLocalRandom.current().nextInt(targets.size())
                        : Math.floorMod(cursor.getAndIncrement(), targets.size());
                return beginCall(targets.get(index));
            }
        } finally {
            if (resolving) {
                synchronized (this) {
                    discovering--;
                    notifyAll();
                }
            }
        }
    }

    private Object exchange(Call call, ProtocolAssembly.PreparedService plan,
                            ServiceMethod targetMethod, Object[] arguments, Deadline deadline) {
        FailureStage stage = FailureStage.REQUEST_ENCODE;
        try {
            checkProgress(deadline, call);
            call.open(deadline);
            var current = call.current;
            try (var request = protocol.writeArguments(plan, targetMethod, call.attempt.id(),
                    arguments == null ? NO_ARGUMENTS : arguments, current::reserve, deadline::expired)) {
                checkProgress(deadline, call);
                stage = FailureStage.CONNECT;
                call.attempted = true;
                var mailbox = current.connect(config.connectTimeoutMillis(), deadline);
                checkProgress(deadline, call);
                stage = FailureStage.SEND;
                current.send(mailbox, call.attempt, request, deadline);
            }
            stage = FailureStage.RESPONSE_DECODE;
            var response = call.attempt.receive(deadline);
            checkProgress(deadline, call);
            Object value = decode(plan, targetMethod, response, deadline, call);
            checkProgress(deadline, call);
            return value;
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            checkTerminal(deadline, call);
            throw local(RpcErrorCode.INTERRUPTED, FailureStage.CALL_CONTROL, call.evidence());
        } catch (TimeoutException failure) {
            checkTerminal(deadline, call);
            throw timeout(call);
        } catch (CodecFailure failure) {
            checkTerminal(deadline, call);
            var code = switch (failure.reason()) {
                case RESOURCE -> RpcErrorCode.CLIENT_RESOURCE;
                case INTERNAL -> RpcErrorCode.INTERNAL;
                default -> RpcErrorCode.CONVERSION;
            };
            throw local(code, stage, call.evidence());
        } catch (ProtocolException failure) {
            checkTerminal(deadline, call);
            throw local(RpcErrorCode.PROTOCOL, stage, call.evidence());
        } catch (ExecutionException failure) {
            checkTerminal(deadline, call);
            var code = failure.getCause() instanceof ProtocolException ? RpcErrorCode.PROTOCOL : transportCode(stage);
            throw local(code, stage, call.evidence());
        } catch (IOException | IllegalStateException | RejectedExecutionException failure) {
            checkTerminal(deadline, call);
            throw local(transportCode(stage), stage, call.evidence());
        }
    }

    private Object decode(ProtocolAssembly.PreparedService plan, ServiceMethod method,
                          FrameLease response, Deadline deadline, Call call)
            throws CodecFailure, TimeoutException, InterruptedException {
        byte[] bytes = response.borrowBytes();
        if (response.header().status() == WireProtocol.ERROR) {
            var error = protocol.readError(bytes, 0, bytes.length, deadline::expired);
            checkProgress(deadline, call);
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
        if (closedAtNanos != null) {
            throw local(RpcErrorCode.CLOSING, FailureStage.LIFECYCLE, ExecutionSummary.empty());
        }
        if (lifecycle.state() == LifecycleState.START_FAILED) {
            throw local(RpcErrorCode.NOT_READY, FailureStage.LIFECYCLE, ExecutionSummary.empty());
        }
    }

    private void checkAdmission() {
        checkOpen();
        if (lifecycle.state() != LifecycleState.RUNNING) {
            throw local(RpcErrorCode.NOT_READY, FailureStage.LIFECYCLE, ExecutionSummary.empty());
        }
        if (retiring || active + discovering >= DirectConnection.MAX_IN_FLIGHT) {
            throw local(RpcErrorCode.CLIENT_RESOURCE, FailureStage.CLIENT_ADMISSION, ExecutionSummary.empty());
        }
    }

    private synchronized Call beginCall(IpEndpoint target) {
        checkAdmission();
        boolean replace = connection == null || !connection.canBind(target);
        if (replace && active != 0) {
            throw local(RpcErrorCode.CLIENT_RESOURCE, FailureStage.CLIENT_ADMISSION, ExecutionSummary.empty());
        }
        DirectConnection previous = null;
        if (replace) {
            previous = connection;
            connection = new DirectConnection(config.transport(), target);
            retiring = previous != null;
        }
        active++;
        return new Call(connection, previous);
    }

    private void endCall() {
        DirectConnection previous;
        synchronized (this) {
            active--;
            notifyAll();
            if (closedAtNanos != null || active != 0 || connection.connected()) return;
            previous = detachConnection();
        }
        releaseIdle(previous);
    }

    /** 调用方持有客户端锁，阻止清理完成前的新建连。 */
    private DirectConnection detachConnection() {
        var previous = connection;
        connection = null;
        retiring = true;
        return previous;
    }

    private void releaseIdle(DirectConnection previous) {
        boolean released = false;
        try {
            previous.close();
            released = true;
        } catch (IOException incomplete) {
            // 调用结果已确定。尚未释放的连接责任留给关闭报告。
        } finally {
            boolean release;
            synchronized (this) {
                if (!released) {
                    stopAccepting();
                    residual = previous;
                }
                retiring = false;
                release = closedAtNanos != null;
                notifyAll();
            }
            if (release) codec.close();
        }
    }

    /** 调用方持有客户端锁，保留首次停止接纳在单调时钟上的时刻。 */
    private void stopAccepting() {
        if (closedAtNanos == null) closedAtNanos = clock.nanoTime();
    }

    public CleanupReport shutdown() {
        CloseRequest request;
        DirectConnection current;
        synchronized (this) {
            current = connection;
            // 与发送接管共用连接门闩。客户端锁始终先于连接锁。
            synchronized (current == null ? this : current) {
                request = lifecycle.beginClose();
                if (request.owner()) {
                    stopAccepting();
                    if (current != null) current.stopAdmission();
                }
            }
            if (!request.owner()) {
                LifecycleWait.until(this, request.deadline(), () -> lifecycle.closeReport().isPresent());
                return lifecycle.closeReport().orElseThrow(
                        () -> local(RpcErrorCode.CLOSING, FailureStage.LIFECYCLE, ExecutionSummary.empty()));
            }
        }
        if (current != null) current.shutdownTransport();
        codec.close();
        var registryReport = discovery == null ? new CleanupReport(0, 0) : discovery.shutdown(request.deadline());
        long remaining;
        DirectConnection prior;
        synchronized (this) {
            LifecycleWait.until(this, request.deadline(), () -> active == 0 && discovering == 0 && !retiring);
            remaining = active + discovering + (retiring ? 1 : 0);
            prior = residual;
            connection = null;
        }
        if (current != null && !current.awaitReleased(request.deadline())) remaining++;
        if (prior != null && !prior.awaitReleased(request.deadline())) remaining++;
        remaining += codec.cleanupSnapshot().remainingLocalResponsibilities();
        synchronized (this) {
            var report = lifecycle.finishClose(request, new CleanupReport(
                    remaining + registryReport.remainingLocalResponsibilities(),
                    registryReport.uncertainRemoteResponsibilities()));
            notifyAll();
            return report;
        }
    }

    @Override public void close() { shutdown(); }

    private synchronized void checkTerminal(Deadline deadline, Call call) {
        // 关闭与截止按事件发生时刻排序，调用线程恢复调度的时刻不改写结果。
        long terminalCheck = closedAtNanos == null ? clock.nanoTime() : closedAtNanos;
        if (deadline.remainingNanosAt(terminalCheck) == 0) throw timeout(call);
        if (closedAtNanos != null) throw local(RpcErrorCode.CLOSING, FailureStage.LIFECYCLE, call.evidence());
    }

    private void checkProgress(Deadline deadline, Call call) throws InterruptedException {
        checkTerminal(deadline, call);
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
        private final DirectConnection current;
        private DirectConnection previous;
        private DirectConnection.Attempt attempt;
        private boolean attempted;

        Call(DirectConnection current, DirectConnection previous) {
            this.current = current;
            this.previous = previous;
        }

        private void releasePrevious() throws IOException {
            var retiringConnection = previous;
            if (retiringConnection == null) return;
            previous = null;
            try {
                retiringConnection.close();
            } catch (IOException | RuntimeException | Error failure) {
                synchronized (DirectClient.this) { stopAccepting(); residual = retiringConnection; }
                throw failure;
            } finally {
                synchronized (DirectClient.this) {
                    retiring = false;
                    DirectClient.this.notifyAll();
                }
            }
        }

        void open(Deadline deadline) throws IOException, TimeoutException, InterruptedException {
            if (previous != null) {
                releasePrevious();
                checkProgress(deadline, this);
            }
            attempt = current.begin();
        }

        ExecutionSummary evidence() {
            var summary = ExecutionSummary.empty();
            if (!attempted) return summary;
            return summary.append(attempt.submitted() ? ExecutionEvidence.UNKNOWN : ExecutionEvidence.NOT_EXECUTED);
        }

        @Override public void close() throws IOException {
            try {
                releasePrevious();
                if (attempt != null) current.finish(attempt);
            } finally {
                endCall();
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
