package edu.swu.fcj.spanrpc.client;

import edu.swu.fcj.spanrpc.codec.ByteCapacity;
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

/** 一条连接上的一次交换。业务线程持有交换，EventLoop 只移交完整帧。 */
final class DirectExchange implements AutoCloseable {
    static final long REQUEST_ID = 1;

    private record Incoming(Channel channel, FrameLease frame) {}

    private final int byteLimit;
    private final Semaphore bytes;
    private final WriteAdmission writes;
    private final Object submission = new Object();
    private final CompletableFuture<Incoming> inbox = new CompletableFuture<>();
    private final NioEndpoint endpoint;
    private Channel channel;
    private boolean submitted;
    private boolean released;

    DirectExchange(TransportConfig config) {
        // 允许受限编码增长、收帧及发送复制发生重叠。
        byteLimit = NioEndpoint.CONNECTION_BYTES + 6 * config.maxFrameBytes();
        bytes = new Semaphore(byteLimit);
        writes = new WriteAdmission(1, this::reserve);
        endpoint = NioEndpoint.open(config, false, 1, 1, 1, this::reserve, this::accept);
    }

    ByteCapacity.Reservation reserve(int size) {
        return bytes.tryAcquire(size) ? () -> bytes.release(size) : null;
    }

    private boolean accept(Channel incoming, FrameLease frame) {
        var header = frame.header();
        if (header.kind() != WireProtocol.RESPONSE) {
            inbox.completeExceptionally(new ProtocolException(ProtocolException.Reason.BRANCH));
            return false;
        }
        synchronized (submission) {
            if (submitted && header.requestId() == REQUEST_ID && inbox.complete(new Incoming(incoming, frame))) {
                return true;
            }
        }
        frame.close();
        return true;
    }

    void connect(InetSocketAddress target, int connectTimeout, Deadline deadline)
            throws InterruptedException, ExecutionException, TimeoutException {
        var connect = endpoint.connect(target, connectTimeout);
        connect.get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
        channel = connect.channel();
        channel.closeFuture().addListener(done ->
                inbox.completeExceptionally(new EOFException("Connection closed before the response")));
    }

    void send(OutboundFrame frame, Deadline deadline)
            throws InterruptedException, ExecutionException, TimeoutException, IOException {
        var mailbox = channel.eventLoop().submit(() -> TxMailbox.attach((NioSocketChannel) channel, 1, writes))
                .get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
        try (PreparedWrite write = mailbox.prepare(frame, deadline::expired)) {
            if (write == null) throw new IOException("Write preparation refused");
            synchronized (submission) {
                var admission = mailbox.tryAdmit(write, deadline);
                if (admission != TxMailbox.Admission.ACCEPTED) throw new IOException("Write refused");
                submitted = true;
            }
            mailbox.requestDrain();
        }
    }

    FrameLease receive(Deadline deadline) throws InterruptedException, ExecutionException, TimeoutException {
        var incoming = inbox.get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
        if (incoming.channel() != channel) throw new ProtocolException(ProtocolException.Reason.HEADER);
        return incoming.frame();
    }

    boolean submitted() { return submitted; }
    boolean released() { return released; }

    @Override public void close() throws IOException {
        inbox.completeExceptionally(new EOFException("Exchange closed"));
        try {
            if (!inbox.isCompletedExceptionally()) inbox.join().frame().close();
        } finally {
            endpoint.close();
        }
        var termination = endpoint.terminationFuture();
        if (!termination.awaitUninterruptibly(5, TimeUnit.SECONDS) || !termination.isSuccess()
                || writes.outstanding() != 0 || bytes.availablePermits() != byteLimit) {
            throw new IOException("Client transport cleanup incomplete");
        }
        released = true;
    }
}
