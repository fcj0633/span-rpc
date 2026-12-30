package edu.swu.fcj.spanrpc.examples.direct;

import edu.swu.fcj.spanrpc.codec.ByteCapacity;
import edu.swu.fcj.spanrpc.codec.CodecAssembly;
import edu.swu.fcj.spanrpc.config.TransportConfig;
import edu.swu.fcj.spanrpc.protocol.OutboundFrame;
import edu.swu.fcj.spanrpc.protocol.ProtocolAssembly;
import edu.swu.fcj.spanrpc.protocol.WireProtocol;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.transport.FrameLease;
import edu.swu.fcj.spanrpc.transport.NioEndpoint;
import edu.swu.fcj.spanrpc.transport.PreparedWrite;
import edu.swu.fcj.spanrpc.transport.TxMailbox;
import edu.swu.fcj.spanrpc.transport.WriteAdmission;
import io.netty.channel.Channel;
import io.netty.channel.socket.nio.NioSocketChannel;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 示例提供者的网络入口。完整帧交给业务线程处理。 */
final class DirectPeer implements AutoCloseable {
    static final int DEFAULT_PORT = 19090;
    static final TransportConfig TRANSPORT = new TransportConfig(16 * 1024, 5000);
    static final int WORKERS = 4;
    private static final int BYTE_LIMIT = NioEndpoint.CONNECTION_BYTES + 6 * WORKERS * TRANSPORT.maxFrameBytes();

    record Incoming(Channel channel, FrameLease frame) {}

    private final Semaphore bytes = new Semaphore(BYTE_LIMIT);
    final ByteCapacity capacity = size -> bytes.tryAcquire(size) ? () -> bytes.release(size) : null;
    private final WriteAdmission writes = new WriteAdmission(WORKERS, capacity);
    private final ArrayBlockingQueue<Incoming> inbox = new ArrayBlockingQueue<>(WORKERS);
    private final NioEndpoint endpoint;
    final ProtocolAssembly protocol;
    private boolean closing;
    private TxMailbox mailbox;

    DirectPeer(CodecAssembly codec) {
        protocol = new ProtocolAssembly(TRANSPORT, codec);
        endpoint = NioEndpoint.open(TRANSPORT, true, 1, 1, WORKERS, capacity, this::accept);
    }

    private synchronized boolean accept(Channel channel, FrameLease frame) {
        var header = frame.header();
        return !closing && header.kind() == WireProtocol.REQUEST && header.encoding() == WireProtocol.JSON
                && inbox.offer(new Incoming(channel, frame));
    }

    int listen(int port) throws Exception {
        var bind = endpoint.listen(new InetSocketAddress("127.0.0.1", port));
        bind.get(5, TimeUnit.SECONDS);
        return ((InetSocketAddress) bind.channel().localAddress()).getPort();
    }

    Incoming receive(Deadline deadline) throws Exception {
        var request = inbox.poll(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
        if (request == null) throw new TimeoutException("Timed out waiting for a request");
        return request;
    }

    void attach(Channel channel, Deadline deadline) throws Exception {
        mailbox = channel.eventLoop().submit(() -> TxMailbox.attach((NioSocketChannel) channel, WORKERS, writes))
                .get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
    }

    void send(OutboundFrame frame, Deadline deadline) throws Exception {
        try (frame) {
            try (PreparedWrite write = mailbox.prepare(frame, deadline::expired)) {
                if (write == null) throw new IOException("Write preparation refused");
                var admission = mailbox.tryAdmit(write, deadline);
                if (admission != TxMailbox.Admission.ACCEPTED) throw new IOException("Write refused: " + admission);
                mailbox.requestDrain();
            }
        }
    }

    @Override
    public void close() throws Exception {
        synchronized (this) {
            closing = true;
        }
        try {
            for (Incoming remaining; (remaining = inbox.poll()) != null;) remaining.frame().close();
        } finally {
            endpoint.close();
        }
        endpoint.terminationFuture().get(5, TimeUnit.SECONDS);
        if (writes.outstanding() != 0 || bytes.availablePermits() != BYTE_LIMIT) {
            throw new IllegalStateException("Outstanding transport resources");
        }
    }
}
