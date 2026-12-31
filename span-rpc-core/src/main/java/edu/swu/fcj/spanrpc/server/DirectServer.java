package edu.swu.fcj.spanrpc.server;

import edu.swu.fcj.spanrpc.codec.ByteCapacity;
import edu.swu.fcj.spanrpc.codec.CodecAssembly;
import edu.swu.fcj.spanrpc.config.IpEndpoint;
import edu.swu.fcj.spanrpc.config.LifecycleConfig;
import edu.swu.fcj.spanrpc.config.RegistryMode;
import edu.swu.fcj.spanrpc.config.SerializationConfig;
import edu.swu.fcj.spanrpc.config.ServerConfig;
import edu.swu.fcj.spanrpc.config.TransportConfig;
import edu.swu.fcj.spanrpc.error.Failure;
import edu.swu.fcj.spanrpc.error.FailureStage;
import edu.swu.fcj.spanrpc.error.RpcErrorCode;
import edu.swu.fcj.spanrpc.error.RpcException;
import edu.swu.fcj.spanrpc.lifecycle.CleanupReport;
import edu.swu.fcj.spanrpc.lifecycle.CloseRequest;
import edu.swu.fcj.spanrpc.lifecycle.LifecycleModel;
import edu.swu.fcj.spanrpc.lifecycle.LifecycleState;
import edu.swu.fcj.spanrpc.lifecycle.LifecycleWait;
import edu.swu.fcj.spanrpc.protocol.OutboundFrame;
import edu.swu.fcj.spanrpc.protocol.ProtocolAssembly;
import edu.swu.fcj.spanrpc.protocol.WireProtocol;
import edu.swu.fcj.spanrpc.registry.ServiceRegistrar;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;
import edu.swu.fcj.spanrpc.transport.FrameLease;
import edu.swu.fcj.spanrpc.transport.NioEndpoint;
import edu.swu.fcj.spanrpc.transport.TxMailbox;
import edu.swu.fcj.spanrpc.transport.WriteAdmission;
import io.netty.channel.Channel;
import io.netty.channel.socket.nio.NioSocketChannel;

import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** TCP 提供者，持有监听端点、有界业务执行器和固定的服务定义。 */
public final class DirectServer implements AutoCloseable {
    private static final int WORKERS = 4;
    private static final int REQUEST_TIMEOUT_MILLIS = 5000;
    private static final ThreadLocal<Boolean> BUSINESS_THREAD = new ThreadLocal<>();

    private final InetSocketAddress address;
    private final TransportConfig transport;
    private final SerializationConfig serialization;
    private final LifecycleConfig config;
    private final LifecycleModel lifecycle;
    private final ServiceDefinition[] definitions;
    private final ServiceRegistrar registrar;
    private final IpEndpoint advertised;
    private RuntimeResources resources;
    private boolean starting;
    private CloseRequest closing;

    public DirectServer(ServerConfig config, ServiceDefinition... definitions) {
        this(config, null, definitions);
    }

    public DirectServer(ServerConfig config, ServiceRegistrar registrar, ServiceDefinition... definitions) {
        this(listenAddress(config, registrar), config.transport(), config.serialization(), config.lifecycle(),
                registrar, config.advertised(), definitions);
    }

    /** 本地直连绑定，允许端口 0 由系统分配。 */
    public DirectServer(InetSocketAddress address, TransportConfig transport, SerializationConfig serialization,
                        LifecycleConfig config, ServiceDefinition... definitions) {
        this(address, transport, serialization, config, null, null, definitions);
    }

    private DirectServer(InetSocketAddress address, TransportConfig transport, SerializationConfig serialization,
                         LifecycleConfig config, ServiceRegistrar registrar, IpEndpoint advertised,
                         ServiceDefinition[] definitions) {
        this.address = Objects.requireNonNull(address);
        if (address.isUnresolved() || address.getAddress().isMulticastAddress()) {
            throw new IllegalArgumentException("Expected a resolved unicast listen address");
        }
        this.transport = Objects.requireNonNull(transport);
        this.serialization = Objects.requireNonNull(serialization);
        this.config = Objects.requireNonNull(config);
        this.definitions = definitions.clone();
        this.registrar = registrar;
        this.advertised = advertised;
        lifecycle = new LifecycleModel(NanoClock.SYSTEM, config);
    }

    private static InetSocketAddress listenAddress(ServerConfig config, ServiceRegistrar registrar) {
        if ((config.mode() == RegistryMode.NACOS) != (registrar != null)) {
            throw new IllegalArgumentException("Registry mode and registrar must match");
        }
        return new InetSocketAddress(config.listen().address(), config.listen().port());
    }

    public InetSocketAddress start() {
        requireControlThread();
        Deadline budget;
        synchronized (this) {
            budget = lifecycle.beginStart();
            starting = true;
        }
        RuntimeResources opened = null;
        boolean started = false;
        boolean interrupted = false;
        Failure startFailure = Failure.local(RpcErrorCode.NOT_READY, FailureStage.LIFECYCLE);
        try {
            opened = new RuntimeResources();
            synchronized (this) {
                resources = opened;
                if (lifecycle.state() != LifecycleState.STARTING || budget.expired()) throw unavailable();
            }
            var bind = opened.endpoint.listen(address);
            bind.get(budget.remainingNanos(), TimeUnit.NANOSECONDS);
            if (registrar != null) {
                synchronized (this) {
                    if (lifecycle.state() != LifecycleState.STARTING || budget.expired()) throw unavailable();
                }
                registrar.register(Arrays.stream(definitions).map(ServiceDefinition::identity).toList(),
                        advertised, budget);
            }
            synchronized (this) {
                started = lifecycle.finishStart(budget, null);
                if (!started) throw unavailable();
                return (InetSocketAddress) bind.channel().localAddress();
            }
        } catch (InterruptedException failure) {
            interrupted = true;
            throw unavailable();
        } catch (RpcException failure) {
            startFailure = Failure.local(failure.code(), failure.stage());
            throw failure;
        } catch (Exception failure) {
            throw unavailable();
        } finally {
            try {
                if (!started) {
                    Deadline cleanup;
                    synchronized (this) {
                        lifecycle.finishStart(budget, startFailure);
                        cleanup = closing == null ? lifecycle.failureCleanupDeadline().orElseThrow() : closing.deadline();
                    }
                    if (opened != null) opened.stop();
                    if (registrar != null) registrar.shutdown(cleanup);
                    if (opened != null) opened.await(cleanup);
                }
            } finally {
                synchronized (this) {
                    starting = false;
                    notifyAll();
                }
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    public synchronized LifecycleState state() { return lifecycle.state(); }

    public record Snapshot(long responsesSubmitted, long connectionsUsed, boolean connectionOpen) {}

    public synchronized Snapshot snapshot() {
        if (resources == null) return new Snapshot(0, 0, false);
        Channel channel = resources.channel;
        return new Snapshot(resources.responses.get(), resources.connectionsUsed, channel != null && channel.isOpen());
    }

    /** 读取当前 TCP 与业务执行责任，可用于超期关闭后确认迟到释放。 */
    public synchronized CleanupReport cleanupSnapshot() {
        long remaining = (starting ? 1 : 0) + (resources == null ? 0 : resources.remaining());
        return new CleanupReport(remaining, 0);
    }

    public CleanupReport shutdown() {
        requireControlThread();
        RuntimeResources owned;
        CloseRequest request;
        synchronized (this) {
            request = lifecycle.beginClose();
            if (!request.owner()) {
                LifecycleWait.until(this, request.deadline(), () -> lifecycle.closeReport().isPresent());
                return lifecycle.closeReport().orElseThrow(this::unavailable);
            }
            closing = request;
            owned = resources;
        }
        CleanupReport registryReport = new CleanupReport(0, 0);
        CleanupReport report;
        try {
            if (owned != null) owned.stop();
            if (registrar != null) registryReport = registrar.shutdown(request.deadline());
            if (owned != null) owned.await(request.deadline());
        } finally {
            synchronized (this) {
                LifecycleWait.until(this, request.deadline(), () -> !starting);
                report = lifecycle.finishClose(request, new CleanupReport(
                        cleanupSnapshot().remainingLocalResponsibilities()
                                + registryReport.remainingLocalResponsibilities(),
                        registryReport.uncertainRemoteResponsibilities()));
                notifyAll();
            }
        }
        return report;
    }

    @Override public void close() { shutdown(); }

    private static void requireControlThread() {
        if (Boolean.TRUE.equals(BUSINESS_THREAD.get())) {
            throw new RpcException(Failure.local(RpcErrorCode.PARAMETER, FailureStage.LIFECYCLE));
        }
    }

    private synchronized RpcException unavailable() {
        var state = lifecycle.state();
        var code = state == LifecycleState.CLOSING || state == LifecycleState.CLOSED
                ? RpcErrorCode.CLOSING : RpcErrorCode.NOT_READY;
        return new RpcException(Failure.local(code, FailureStage.LIFECYCLE));
    }

    private synchronized boolean running() { return lifecycle.state() == LifecycleState.RUNNING; }

    private final class RuntimeResources {
        private final int byteLimit = NioEndpoint.CONNECTION_BYTES + 6 * WORKERS * transport.maxFrameBytes();
        private final Semaphore bytes = new Semaphore(byteLimit);
        private final ByteCapacity capacity = size -> bytes.tryAcquire(size) ? () -> bytes.release(size) : null;
        private final WriteAdmission writes = new WriteAdmission(WORKERS, capacity);
        private final Semaphore jobs = new Semaphore(WORKERS);
        private final AtomicBoolean stopping = new AtomicBoolean();
        private final AtomicLong responses = new AtomicLong();
        private final CodecAssembly codec = CodecAssembly.openDefault(serialization);
        private final ThreadPoolExecutor workers;
        private final ServiceDispatcher dispatcher;
        private final NioEndpoint endpoint;
        // 由 DirectServer 门闩保护，任务持有自己的 Channel 和邮箱。
        private Channel channel;
        private TxMailbox mailbox;
        private long connectionsUsed;

        RuntimeResources() {
            try {
                dispatcher = new ServiceDispatcher(new ProtocolAssembly(transport, codec), definitions);
                workers = new ThreadPoolExecutor(WORKERS, WORKERS, 0, TimeUnit.MILLISECONDS,
                        new ArrayBlockingQueue<>(WORKERS));
                endpoint = NioEndpoint.open(transport, true, 1, 1, WORKERS, capacity, this::accept);
            } catch (RuntimeException | Error failure) {
                codec.close();
                throw failure;
            }
        }

        boolean accept(Channel incoming, FrameLease frame) {
            synchronized (DirectServer.this) {
                var header = frame.header();
                if (!running() || header.kind() != WireProtocol.REQUEST || header.encoding() != WireProtocol.JSON) {
                    return false;
                }
                if (!jobs.tryAcquire()) return false;
                boolean submitted = false;
                try {
                    if (channel != incoming) {
                        mailbox = TxMailbox.attach((NioSocketChannel) incoming, WORKERS, writes);
                        channel = incoming;
                        connectionsUsed++;
                    }
                    workers.execute(new RequestTask(incoming, mailbox, frame));
                    submitted = true;
                    return true;
                } catch (RejectedExecutionException rejected) {
                    return false;
                } finally {
                    if (!submitted) jobs.release();
                }
            }
        }

        void stop() {
            if (!stopping.compareAndSet(false, true)) return;
            try {
                endpoint.close();
            } finally {
                try {
                    for (var task : workers.shutdownNow()) ((RequestTask) task).discard();
                } finally {
                    codec.close();
                }
            }
        }

        void await(Deadline deadline) {
            endpoint.terminationFuture().awaitUninterruptibly(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
            boolean interrupted = false;
            try {
                while (!workers.isTerminated() && !deadline.expired()) {
                    try {
                        workers.awaitTermination(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
                    } catch (InterruptedException signal) {
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }

        long remaining() {
            return (endpoint.terminatedSuccessfully() ? 0 : 1)
                    + (workers.isTerminated() ? 0 : 1)
                    + WORKERS - jobs.availablePermits() + writes.outstanding()
                    + (bytes.availablePermits() == byteLimit ? 0 : 1)
                    + codec.cleanupSnapshot().remainingLocalResponsibilities();
        }

        private final class RequestTask implements Runnable {
            private final Channel owner;
            private final TxMailbox sender;
            private final FrameLease frame;
            private final Deadline deadline = Deadline.afterMillis(NanoClock.SYSTEM, REQUEST_TIMEOUT_MILLIS);

            RequestTask(Channel owner, TxMailbox sender, FrameLease frame) {
                this.owner = owner;
                this.sender = sender;
                this.frame = frame;
            }

            @Override public void run() {
                BUSINESS_THREAD.set(true);
                try {
                    OutboundFrame response;
                    try (frame) {
                        if (!running()) return;
                        response = dispatcher.dispatch(frame, capacity, deadline, DirectServer.this::running);
                    }
                    try (response; var write = sender.prepare(response, () -> deadline.expired() || !running())) {
                        if (write == null) {
                            owner.close();
                            return;
                        }
                        boolean submitted;
                        synchronized (DirectServer.this) {
                            submitted = running() && sender.tryAdmit(write, deadline) == TxMailbox.Admission.ACCEPTED;
                        }
                        if (submitted) {
                            sender.requestDrain();
                            responses.incrementAndGet();
                        } else {
                            owner.close();
                        }
                    }
                } catch (Exception failure) {
                    owner.close();
                } catch (Error fatal) {
                    owner.close();
                    throw fatal;
                } finally {
                    jobs.release();
                    BUSINESS_THREAD.remove();
                }
            }

            void discard() {
                try { frame.close(); }
                finally { jobs.release(); }
            }
        }
    }
}
