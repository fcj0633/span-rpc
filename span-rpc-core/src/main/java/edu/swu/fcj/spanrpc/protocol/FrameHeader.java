package edu.swu.fcj.spanrpc.protocol;

/** 已安全框定的 v1 头，编码和状态按消息分支另行核验。 */
public record FrameHeader(int kind, int encoding, int status, long requestId, int routeLength, int bodyLength) {
    public FrameHeader {
        if ((kind != WireProtocol.REQUEST && kind != WireProtocol.RESPONSE) || requestId <= 0
                || (encoding & ~255) != 0 || (status & ~255) != 0) {
            throw new ProtocolException(ProtocolException.Reason.HEADER);
        }
        if (routeLength < 0 || routeLength > WireProtocol.MAX_ROUTE_BYTES || bodyLength < 0
                || bodyLength > Integer.MAX_VALUE - WireProtocol.HEADER_BYTES - routeLength) {
            throw new ProtocolException(ProtocolException.Reason.LENGTH);
        }
    }

    public int frameLength() { return WireProtocol.HEADER_BYTES + routeLength + bodyLength; }
}
