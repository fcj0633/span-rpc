package edu.swu.fcj.spanrpc.examples.direct;

import edu.swu.fcj.spanrpc.codec.ByteCapacity;
import edu.swu.fcj.spanrpc.codec.CodecAssembly;
import edu.swu.fcj.spanrpc.config.TransportConfig;
import edu.swu.fcj.spanrpc.model.MethodCatalog;
import edu.swu.fcj.spanrpc.model.ServiceMethod;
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

import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** 仅供示例使用。一个进程只处理一条连接上的一次调用，不复用请求号。 */
final class DirectPeer implements AutoCloseable {
    static final int DEFAULT_PORT = 19090;
    static final long REQUEST_ID = 1;
    private static final TransportConfig TRANSPORT = new TransportConfig(16 * 1024, 5000);
    private static final int BYTE_LIMIT = 128 * 1024;

    record Incoming(Channel channel, FrameLease frame) {}

    private final Semaphore bytes = new Semaphore(BYTE_LIMIT);
    final ByteCapacity capacity = size -> bytes.tryAcquire(size) ? () -> bytes.release(size) : null;
    private final WriteAdmission writes = new WriteAdmission(1, capacity);
    private final CompletableFuture<Incoming> inbox = new CompletableFuture<>();
    private final NioEndpoint endpoint;
    final ProtocolAssembly protocol;
    final ProtocolAssembly.PreparedService service;
    final ServiceMethod divide;

    DirectPeer(boolean provider, MethodCatalog catalog, CodecAssembly codec) throws NoSuchMethodException {
        protocol = new ProtocolAssembly(TRANSPORT, codec);
        service = protocol.prepare(catalog);
        divide = catalog.resolveLocal(Calculator.class.getMethod("divide", int.class, int.class)).orElseThrow();
        endpoint = NioEndpoint.open(TRANSPORT, provider, 1, 1, 1, capacity, (channel, frame) -> {
            var header = frame.header();
            if (header.kind() != (provider ? WireProtocol.REQUEST : WireProtocol.RESPONSE)) return false;
            // 只有已知的请求编码才有可安全返回的错误格式。
            if (provider && header.encoding() != WireProtocol.JSON) return false;
            if (!provider && header.requestId() != REQUEST_ID) {
                frame.close();
                return true;
            }
            // 只交接帧。读写业务值、等待和执行用户代码都在 main 线程。
            return inbox.complete(new Incoming(channel, frame));
        });
    }

    int listen(int port) throws Exception {
        var bind = endpoint.listen(new InetSocketAddress("127.0.0.1", port));
        bind.get(5, TimeUnit.SECONDS);
        return ((InetSocketAddress) bind.channel().localAddress()).getPort();
    }

    Channel connect(int port, Deadline deadline) throws Exception {
        var connect = endpoint.connect(new InetSocketAddress("127.0.0.1", port), 3000);
        connect.get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
        var channel = connect.channel();
        channel.closeFuture().addListener(done ->
                inbox.completeExceptionally(new EOFException("Connection closed before the response")));
        return channel;
    }

    Incoming receive(Deadline deadline) throws Exception {
        return inbox.get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
    }

    void send(Channel channel, OutboundFrame frame, Deadline deadline) throws Exception {
        try (frame) {
            var mailbox = channel.eventLoop().submit(() -> TxMailbox.attach((NioSocketChannel) channel, 1, writes))
                    .get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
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
        // 停止接纳后，未被主线程取走的帧也必须归还。FrameLease.close 可重复调用。
        inbox.completeExceptionally(new EOFException("Endpoint stopped"));
        try {
            if (!inbox.isCompletedExceptionally()) inbox.join().frame().close();
        } finally {
            endpoint.close();
        }
        endpoint.terminationFuture().get(5, TimeUnit.SECONDS);
        if (writes.outstanding() != 0 || bytes.availablePermits() != BYTE_LIMIT) {
            throw new IllegalStateException("Outstanding transport resources");
        }
    }
}
