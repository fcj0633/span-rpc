package edu.swu.fcj.spanrpc.client;

import edu.swu.fcj.spanrpc.codec.ByteCapacity;
import edu.swu.fcj.spanrpc.config.IpEndpoint;
import edu.swu.fcj.spanrpc.config.TransportConfig;
import edu.swu.fcj.spanrpc.protocol.OutboundFrame;
import edu.swu.fcj.spanrpc.protocol.ProtocolException;
import edu.swu.fcj.spanrpc.protocol.WireProtocol;
import edu.swu.fcj.spanrpc.time.Deadline;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 独占的连接端点。业务线程发起调用，EventLoop 在短锁内交接匹配帧。 */
final class DirectConnection implements AutoCloseable {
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
    private final int byteLimit;
    private final Semaphore bytes;
    private final WriteAdmission writes;
    private final NioEndpoint endpoint;
    private NioSocketChannel channel;
    private TxMailbox mailbox;
    private Attempt pending;
    private long lastId;

    DirectConnection(TransportConfig config, IpEndpoint target) {
        this.target = target;
        byteLimit = NioEndpoint.CONNECTION_BYTES + 6 * config.maxFrameBytes();
        bytes = new Semaphore(byteLimit);
        writes = new WriteAdmission(1, this::reserve);
        endpoint = NioEndpoint.open(config, false, 1, 1, 1, this::reserve, this::accept);
    }

    boolean reusableFor(IpEndpoint address) {
        return target.equals(address) && channel != null && channel.isActive() && lastId < Long.MAX_VALUE;
    }

    ByteCapacity.Reservation reserve(int size) {
        return bytes.tryAcquire(size) ? () -> bytes.release(size) : null;
    }

    synchronized Attempt begin() {
        if (pending != null || lastId == Long.MAX_VALUE) throw new IllegalStateException("Connection unavailable");
        pending = new Attempt(++lastId);
        return pending;
    }

    private boolean accept(Channel incoming, FrameLease frame) {
        var header = frame.header();
        synchronized (this) {
            if (header.kind() != WireProtocol.RESPONSE) {
                if (pending != null) pending.response.completeExceptionally(
                        new ProtocolException(ProtocolException.Reason.BRANCH));
                return false;
            }
            if (incoming == channel && pending != null && pending.submitted
                    && header.requestId() == pending.id && pending.response.complete(frame)) {
                return true;
            }
        }
        frame.close();
        return true;
    }

    void connect(int connectTimeout, Deadline deadline) throws InterruptedException, ExecutionException, TimeoutException {
        if (channel != null) return;
        var connect = endpoint.connect(new InetSocketAddress(target.address(), target.port()), connectTimeout);
        connect.get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
        var connected = (NioSocketChannel) connect.channel();
        synchronized (this) { channel = connected; }
        connected.closeFuture().addListener(done -> connectionClosed());
        mailbox = connected.eventLoop().submit(() -> TxMailbox.attach(connected, 1, writes))
                .get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
    }

    private synchronized void connectionClosed() {
        if (pending != null) pending.response.completeExceptionally(new EOFException("Connection closed before the response"));
    }

    void send(Attempt attempt, OutboundFrame frame, Deadline deadline) throws IOException {
        try (PreparedWrite write = mailbox.prepare(frame, deadline::expired)) {
            if (write == null) throw new IOException("Write preparation refused");
            synchronized (this) {
                var admission = mailbox.tryAdmit(write, deadline);
                if (admission != TxMailbox.Admission.ACCEPTED) throw new IOException("Write refused");
                attempt.submitted = true;
            }
            mailbox.requestDrain();
        }
    }

    void finish(Attempt attempt) {
        synchronized (this) {
            if (pending != attempt) throw new IllegalStateException("Unexpected active attempt");
            pending = null;
        }
        // 摘除后接收线程无法再交付该编号，已交接的帧由调用方统一归还。
        var response = attempt.response;
        if (response.isDone() && !response.isCompletedExceptionally()) response.join().close();
    }

    @Override public void close() throws IOException {
        endpoint.close();
        var termination = endpoint.terminationFuture();
        if (!termination.awaitUninterruptibly(5, TimeUnit.SECONDS) || !termination.isSuccess()
                || writes.outstanding() != 0 || bytes.availablePermits() != byteLimit) {
            throw new IOException("Client transport cleanup incomplete");
        }
    }
}
