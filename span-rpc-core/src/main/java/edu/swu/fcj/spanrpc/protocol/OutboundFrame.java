package edu.swu.fcj.spanrpc.protocol;

import edu.swu.fcj.spanrpc.codec.CodecFailure;
import edu.swu.fcj.spanrpc.codec.SealedBody;
import java.nio.ByteBuffer;
import java.nio.ReadOnlyBufferException;

/** 持有已封存业务体。调用者用自己的已接纳目标完成一次帧拷贝。 */
public final class OutboundFrame implements AutoCloseable {
    private final WireProtocol wire;
    private final FrameHeader header;
    private final RequestRoute route;
    private final SealedBody body;
    private boolean closed;

    OutboundFrame(WireProtocol wire, FrameHeader header, RequestRoute route, SealedBody body) {
        this.wire = wire;
        this.header = header;
        this.route = route;
        this.body = body;
    }

    public FrameHeader header() { return header; }

    public synchronized void writeTo(ByteBuffer target) {
        if (closed) throw new IllegalStateException("Outbound frame has been closed");
        if (target.isReadOnly()) throw new ReadOnlyBufferException();
        if (target.remaining() < header.frameLength()) throw new ProtocolException(ProtocolException.Reason.LENGTH);
        var bytes = body == null ? null : body.readOnlyBytes();
        wire.writeHeader(header, target);
        if (route != null) wire.writeRoute(route, target);
        if (bytes != null) target.put(bytes);
    }

    @Override
    public void close() throws CodecFailure {
        synchronized (this) {
            if (closed) return;
            closed = true;
        }
        if (body != null) body.close();
    }
}
