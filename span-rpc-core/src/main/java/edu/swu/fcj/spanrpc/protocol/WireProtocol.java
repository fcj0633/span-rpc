package edu.swu.fcj.spanrpc.protocol;

import edu.swu.fcj.spanrpc.config.TransportConfig;
import edu.swu.fcj.spanrpc.model.MethodSignature;
import edu.swu.fcj.spanrpc.model.ServiceIdentity;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Objects;

import static edu.swu.fcj.spanrpc.protocol.ProtocolException.Reason.*;

public final class WireProtocol {
    public static final int HEADER_BYTES = 24, MAX_ROUTE_BYTES = 65536;
    public static final int MAGIC = 0x53505243, VERSION = 1;
    public static final int REQUEST = 1, RESPONSE = 2, JSON = 1;
    public static final int ARGUMENTS = 0, VALUE = 1, VOID = 2, ERROR = 3;
    private static final int MAX_PARAMETERS = 255;
    private static final int MIN_ROUTE_BYTES = 14;
    private final int maxFrameBytes;

    public WireProtocol(TransportConfig config) {
        maxFrameBytes = config.maxFrameBytes();
    }

    public int bodyLimit(int routeLength) {
        if (routeLength < 0 || routeLength > MAX_ROUTE_BYTES || routeLength > maxFrameBytes - HEADER_BYTES) {
            throw new ProtocolException(LENGTH);
        }
        return maxFrameBytes - HEADER_BYTES - routeLength;
    }

    public FrameHeader readHeader(ByteBuffer source) {
        if (source.remaining() < HEADER_BYTES) throw new ProtocolException(HEADER);
        var in = source.duplicate().order(ByteOrder.BIG_ENDIAN);
        if (in.getInt() != MAGIC || Byte.toUnsignedInt(in.get()) != VERSION) throw new ProtocolException(HEADER);
        int kind = Byte.toUnsignedInt(in.get()), encoding = Byte.toUnsignedInt(in.get());
        int status = Byte.toUnsignedInt(in.get());
        long id = in.getLong();
        int route = in.getInt(), body = in.getInt();
        if (body < 0 || body > bodyLimit(route)) throw new ProtocolException(LENGTH);
        var header = new FrameHeader(kind, encoding, status, id, route, body);
        source.position(in.position());
        return header;
    }

    public void writeHeader(FrameHeader header, ByteBuffer target) {
        checkBranch(header);
        if (target.remaining() < HEADER_BYTES) throw new ProtocolException(LENGTH);
        var out = target.duplicate().order(ByteOrder.BIG_ENDIAN);
        out.putInt(MAGIC).put((byte) VERSION).put((byte) header.kind()).put((byte) header.encoding())
                .put((byte) header.status()).putLong(header.requestId()).putInt(header.routeLength()).putInt(header.bodyLength());
        target.position(out.position());
    }

    public void checkBranch(FrameHeader header) {
        if (header.bodyLength() > bodyLimit(header.routeLength())) throw new ProtocolException(LENGTH);
        if (header.encoding() != JSON) throw new ProtocolException(BRANCH);
        boolean valid = header.kind() == REQUEST
                ? header.status() == ARGUMENTS && header.routeLength() >= MIN_ROUTE_BYTES && header.bodyLength() > 0
                : header.routeLength() == 0 && switch (header.status()) {
                    case VOID -> header.bodyLength() == 0;
                    case VALUE, ERROR -> header.bodyLength() > 0;
                    default -> false;
                };
        if (!valid) throw new ProtocolException(BRANCH);
    }

    public int routeLength(RequestRoute route) {
        int limit = Math.min(MAX_ROUTE_BYTES, maxFrameBytes - HEADER_BYTES - 2);
        var method = route.method();
        if (method.parameterTypeNames().size() > MAX_PARAMETERS) throw new ProtocolException(ROUTE);
        int remaining = limit - Short.BYTES; // parameter count
        remaining = consumeField(route.service().interfaceName(), remaining);
        remaining = consumeField(route.service().group(), remaining);
        remaining = consumeField(route.service().version(), remaining);
        remaining = consumeField(method.methodName(), remaining);
        for (String type : method.parameterTypeNames()) remaining = consumeField(type, remaining);
        return limit - remaining;
    }

    private static int consumeField(String value, int remaining) {
        return remaining - Short.BYTES - utf8Length(value, Math.min(65535, remaining - Short.BYTES));
    }

    /** 只扫描能放进剩余路由的前缀，无 UTF-8 中间数组。 */
    private static int utf8Length(String value, int limit) {
        if (value.isEmpty() || value.length() > limit) throw new ProtocolException(ROUTE);
        int size = 0;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch <= 0x7f) size++;
            else if (ch <= 0x7ff) size += 2;
            else if (Character.isHighSurrogate(ch)) {
                if (++i == value.length() || !Character.isLowSurrogate(value.charAt(i))) throw new ProtocolException(ROUTE);
                size += 4;
            } else if (Character.isLowSurrogate(ch)) throw new ProtocolException(ROUTE);
            else size += 3;
            if (size > limit) throw new ProtocolException(ROUTE);
        }
        return size;
    }

    /** 调用者持有已接纳目标容量，可直接写入完整帧的路由段。 */
    public void writeRoute(RequestRoute route, ByteBuffer target) {
        int length = routeLength(route);
        if (target.remaining() < length) throw new ProtocolException(LENGTH);
        var out = target.slice(target.position(), length).order(ByteOrder.BIG_ENDIAN);
        var encoder = StandardCharsets.UTF_8.newEncoder();
        putText(out, route.service().interfaceName(), encoder);
        putText(out, route.service().group(), encoder);
        putText(out, route.service().version(), encoder);
        putText(out, route.method().methodName(), encoder);
        out.putShort((short) route.method().parameterTypeNames().size());
        for (String type : route.method().parameterTypeNames()) putText(out, type, encoder);
        target.position(target.position() + length);
    }

    private static void putText(ByteBuffer out, String value, CharsetEncoder encoder) {
        int size = utf8Length(value, Math.min(65535, out.remaining() - Short.BYTES));
        out.putShort((short) size);
        encoder.reset();
        if (!encoder.encode(CharBuffer.wrap(value), out, true).isUnderflow() || !encoder.flush(out).isUnderflow()) {
            throw new ProtocolException(ROUTE);
        }
    }

    public RequestRoute readRoute(byte[] bytes, int offset, int length) {
        Objects.checkFromIndexSize(offset, length, bytes.length);
        if (length < MIN_ROUTE_BYTES || length > MAX_ROUTE_BYTES || length > maxFrameBytes - HEADER_BYTES) {
            throw new ProtocolException(ROUTE);
        }
        var in = ByteBuffer.wrap(bytes, offset, length);
        try {
            var service = new ServiceIdentity(getText(in), getText(in), getText(in));
            String name = getText(in);
            if (in.remaining() < Short.BYTES) throw new ProtocolException(ROUTE);
            int count = Short.toUnsignedInt(in.getShort());
            if (count > MAX_PARAMETERS || count > in.remaining() / 3) throw new ProtocolException(ROUTE);
            var types = new ArrayList<String>(count);
            for (int i = 0; i < count; i++) types.add(getText(in));
            if (in.hasRemaining()) throw new ProtocolException(ROUTE);
            return new RequestRoute(service, new MethodSignature(name, types));
        } catch (CharacterCodingException | IllegalArgumentException invalid) {
            throw new ProtocolException(ROUTE);
        }
    }

    private static String getText(ByteBuffer in) throws CharacterCodingException {
        if (in.remaining() < Short.BYTES) throw new ProtocolException(ROUTE);
        int length = Short.toUnsignedInt(in.getShort());
        if (length == 0 || length > in.remaining()) throw new ProtocolException(ROUTE);
        var field = in.slice(in.position(), length);
        in.position(in.position() + length);
        return StandardCharsets.UTF_8.newDecoder().decode(field).toString();
    }
}
