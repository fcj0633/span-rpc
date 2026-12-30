package edu.swu.fcj.spanrpc.client;

import edu.swu.fcj.spanrpc.codec.ByteCapacity;
import edu.swu.fcj.spanrpc.config.IpEndpoint;
import edu.swu.fcj.spanrpc.config.TransportConfig;
import edu.swu.fcj.spanrpc.protocol.OutboundFrame;
import edu.swu.fcj.spanrpc.protocol.ProtocolException;
import edu.swu.fcj.spanrpc.protocol.WireProtocol;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;
import edu.swu.fcj.spanrpc.transport.FrameLease;
import edu.swu.fcj.spanrpc.transport.NioEndpoint;
import edu.swu.fcj.spanrpc.transport.PreparedWrite;
import edu.swu.fcj.spanrpc.transport.TxMailbox;
import edu.swu.fcj.spanrpc.transport.WriteAdmission;
import io.netty.channel.Channel;
import io.netty.channel.socket.nio.NioSocketChannel;

import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 共享连接。业务线程发起调用，EventLoop 在短锁内交接匹配帧。 */
final class DirectConnection implements AutoCloseable {
    static final int MAX_IN_FLIGHT = 4;

    static final class Attempt {
        private final long id;
        private final CompletableFuture<FrameLease> response = new CompletableFuture<>();
        private boolean submitted;

        private Attempt(long id) { this.id = id; }
        long id() { return id; }
        boolean submitted() { return submitted; }

        FrameLease receive(Deadline deadline) throws InterruptedException, ExecutionException, TimeoutException {
            return response.get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
        }
    }

    private final IpEndpoint target;
    private final TransportConfig config;
    private final int byteLimit;
    private final Semaphore bytes;
    private final WriteAdmission writes;
    private final Map<Long, Attempt> pending = new HashMap<>();
    private final CompletableFuture<TxMailbox> ready = new CompletableFuture<>();
    private NioEndpoint endpoint;
    private NioSocketChannel channel;
    private boolean connecting;
    private boolean broken;
    private long lastId;

    DirectConnection(TransportConfig config, IpEndpoint target) {
        this.target = target;
        this.config = config;
        byteLimit = NioEndpoint.CONNECTION_BYTES + (6 * MAX_IN_FLIGHT + 1) * config.maxFrameBytes();
        bytes = new Semaphore(byteLimit);
        writes = new WriteAdmission(MAX_IN_FLIGHT, this::reserve);
    }

    synchronized boolean canBind(IpEndpoint address) {
        return target.equals(address) && !broken && lastId < Long.MAX_VALUE
                && (channel == null || channel.isActive());
    }

    synchronized boolean connected() {
        return !broken && channel != null && channel.isActive() && ready.isDone() && !ready.isCompletedExceptionally();
    }

    ByteCapacity.Reservation reserve(int size) {
        return bytes.tryAcquire(size) ? () -> bytes.release(size) : null;
    }

    synchronized Attempt begin() {
        if (!canBind(target) || pending.size() >= MAX_IN_FLIGHT) {
            throw new IllegalStateException("Connection unavailable");
        }
        var attempt = new Attempt(++lastId);
        pending.put(attempt.id, attempt);
        return attempt;
    }

    private boolean accept(Channel incoming, FrameLease frame) {
        var header = frame.header();
        synchronized (this) {
            if (header.kind() != WireProtocol.RESPONSE) {
                failConnection(new ProtocolException(ProtocolException.Reason.BRANCH));
                return false;
            }
            var attempt = pending.get(header.requestId());
            if (incoming == channel && attempt != null && attempt.submitted && attempt.response.complete(frame)) {
                return true;
            }
        }
        frame.close();
        return true;
    }

    TxMailbox connect(int connectTimeout, Deadline deadline)
            throws InterruptedException, ExecutionException, TimeoutException {
        boolean start;
        synchronized (this) {
            start = !connecting && !broken;
            if (start) connecting = true;
        }
        if (start) startConnect(connectTimeout);
        return ready.get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
    }

    private void startConnect(int connectTimeout) {
        try {
            var created = NioEndpoint.open(config, false, 1, 1, MAX_IN_FLIGHT + 1, this::reserve, this::accept);
            boolean stopped;
            synchronized (this) {
                endpoint = created;
                stopped = broken;
            }
            if (stopped) {
                created.close();
                return;
            }
            var connect = created.connect(new InetSocketAddress(target.address(), target.port()), connectTimeout);
            connect.addListener(done -> {
                if (done.isSuccess()) installMailbox((NioSocketChannel) connect.channel());
                else failConnection(done.cause());
            });
        } catch (RuntimeException | Error failure) {
            failConnection(failure);
            throw failure;
        }
    }

    private void installMailbox(NioSocketChannel connected) {
        connected.closeFuture().addListener(unused -> failConnection(new EOFException("Connection closed")));
        try {
            var install = connected.eventLoop().submit(() -> TxMailbox.attach(connected, MAX_IN_FLIGHT, writes));
            install.addListener(attached -> {
                if (attached.isSuccess()) publish(connected, install.getNow());
                else failConnection(attached.cause());
            });
        } catch (RuntimeException | Error failure) {
            failConnection(failure);
            connected.close();
            throw failure;
        }
    }

    private synchronized void publish(NioSocketChannel connected, TxMailbox mailbox) {
        if (!broken && connected.isActive()) {
            channel = connected;
            ready.complete(mailbox);
        } else {
            failConnection(new EOFException("Connection closed"));
        }
    }

    private synchronized void failConnection(Throwable failure) {
        broken = true;
        ready.completeExceptionally(failure);
        for (var attempt : pending.values()) attempt.response.completeExceptionally(failure);
    }

    void send(TxMailbox mailbox, Attempt attempt, OutboundFrame frame, Deadline deadline)
            throws IOException, InterruptedException {
        try (PreparedWrite write = mailbox.prepare(frame, deadline::expired)) {
            if (write == null) throw new IOException("Write preparation refused");
            synchronized (this) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                if (broken || pending.get(attempt.id) != attempt) throw new IOException("Connection unavailable");
                var admission = mailbox.tryAdmit(write, deadline);
                if (admission != TxMailbox.Admission.ACCEPTED) throw new IOException("Write refused");
                attempt.submitted = true;
            }
            mailbox.requestDrain();
        }
    }

    void finish(Attempt attempt) {
        synchronized (this) {
            if (!pending.remove(attempt.id, attempt)) throw new IllegalStateException("Unexpected active attempt");
        }
        // 摘除后接收线程无法再交付该编号，已交接的帧由调用方统一归还。
        var response = attempt.response;
        if (response.isDone() && !response.isCompletedExceptionally()) response.join().close();
    }

    synchronized void stopAdmission() {
        failConnection(new EOFException("Client is closing"));
    }

    void shutdownTransport() {
        NioEndpoint opened;
        synchronized (this) { opened = endpoint; }
        if (opened != null) opened.close();
    }

    boolean awaitReleased(Deadline deadline) {
        NioEndpoint opened;
        synchronized (this) { opened = endpoint; }
        if (opened != null) {
            var termination = opened.terminationFuture();
            termination.awaitUninterruptibly(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
            if (!termination.isSuccess()) return false;
        }
        return writes.outstanding() == 0 && bytes.availablePermits() == byteLimit;
    }

    @Override public void close() throws IOException {
        stopAdmission();
        shutdownTransport();
        if (!awaitReleased(Deadline.afterMillis(NanoClock.SYSTEM, 5000))) {
            throw new IOException("Client transport cleanup incomplete");
        }
    }
}
