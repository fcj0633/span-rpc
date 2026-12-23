package edu.swu.fcj.spanrpc.experiment.transport;

import edu.swu.fcj.spanrpc.model.MethodSignature;
import edu.swu.fcj.spanrpc.model.ServiceIdentity;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

final class WireProbe {
    static final int HEADER = 24, MAGIC = 0x53505243, ROUTE_MAX = 65536;
    static final int REQUEST = 1, RESPONSE = 2, JSON = 1, VALUE = 1, VOID = 2, ERROR = 3;

    record Header(int kind, int codec, int status, long id, int route, int body) {
        int total() { return HEADER + route + body; }
    }
    record Route(ServiceIdentity service, MethodSignature method) {}

    static byte[] header(int kind, int codec, int status, long id, int route, int body) {
        return ByteBuffer.allocate(HEADER).putInt(MAGIC).put((byte) 1).put((byte) kind)
                .put((byte) codec).put((byte) status).putLong(id).putInt(route).putInt(body).array();
    }

    static Header inspect(byte[] bytes, int maximum) {
        var in = ByteBuffer.wrap(bytes);
        if (in.getInt() != MAGIC || in.get() != 1) throw new IllegalArgumentException("identity");
        int kind = Byte.toUnsignedInt(in.get()), codec = Byte.toUnsignedInt(in.get()), status = Byte.toUnsignedInt(in.get());
        long id = in.getLong();
        int route = in.getInt(), body = in.getInt();
        if (kind != REQUEST && kind != RESPONSE || id <= 0) throw new IllegalArgumentException("identity");
        if (route < 0 || body < 0 || route > ROUTE_MAX || route > maximum - HEADER
                || body > maximum - HEADER - route) throw new IllegalArgumentException("length");
        return new Header(kind, codec, status, id, route, body);
    }

    static boolean branchValid(Header h) {
        if (h.codec != JSON) return false;
        if (h.kind == REQUEST) return h.status == 0 && h.route > 0 && h.body > 0;
        return h.route == 0 && (h.status == VOID && h.body == 0
                || (h.status == VALUE || h.status == ERROR) && h.body > 0);
    }

    static byte[] route(ServiceIdentity service, MethodSignature method) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            text(out, service.interfaceName()); text(out, service.group()); text(out, service.version());
            text(out, method.methodName());
            if (method.parameterTypeNames().size() > 255 || out.size() > ROUTE_MAX - 2) throw new IllegalArgumentException("count");
            out.writeShort(method.parameterTypeNames().size());
            for (String type : method.parameterTypeNames()) text(out, type);
        }
        return bytes.toByteArray();
    }

    private static void text(DataOutputStream out, String value) throws IOException {
        var chars = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .encode(java.nio.CharBuffer.wrap(value));
        int size = chars.remaining();
        if (size == 0 || size > 65535 || size + 2 > ROUTE_MAX - out.size()) throw new IllegalArgumentException("route");
        out.writeShort(size);
        while (chars.hasRemaining()) out.writeByte(chars.get());
    }

    static Route route(byte[] data, int offset, int length) throws CharacterCodingException {
        if (length > ROUTE_MAX) throw new IllegalArgumentException("route");
        var in = ByteBuffer.wrap(data, offset, length).slice();
        var identity = new ServiceIdentity(text(in), text(in), text(in));
        String method = text(in);
        int count = Short.toUnsignedInt(in.getShort());
        if (count > 255 || count > in.remaining() / 3) throw new IllegalArgumentException("count");
        var names = new ArrayList<String>(count);
        for (int i = 0; i < count; i++) names.add(text(in));
        if (in.hasRemaining()) throw new IllegalArgumentException("trailing");
        return new Route(identity, new MethodSignature(method, names));
    }

    private static String text(ByteBuffer in) throws CharacterCodingException {
        int size = Short.toUnsignedInt(in.getShort());
        if (size == 0 || size > in.remaining()) throw new IllegalArgumentException("text");
        var bounded = in.slice(in.position(), size);
        in.position(in.position() + size);
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(bounded).toString();
    }

    static byte[] frame(int kind, int status, long id, byte[] route, byte[] body) {
        return ByteBuffer.allocate(HEADER + route.length + body.length)
                .put(header(kind, JSON, status, id, route.length, body.length)).put(route).put(body).array();
    }

    // Exact live allocation ledger, not a JVM heap metric. One reservation before each array or direct buffer.
    static final class Ledger {
        final long limit;
        final AtomicLong held = new AtomicLong(), peak = new AtomicLong(), acquisitions = new AtomicLong();
        Ledger(long limit) { this.limit = limit; }
        void reserve(int bytes) {
            for (;;) {
                long previous = held.get();
                if (bytes > limit - previous) throw new IllegalStateException("capacity");
                if (held.compareAndSet(previous, previous + bytes)) break;
            }
            acquisitions.incrementAndGet();
            peak.accumulateAndGet(held.get(), Math::max);
        }
        void release(int bytes) {
            if (held.addAndGet(-bytes) < 0) throw new AssertionError("double release");
        }
    }

    static final class Frame implements AutoCloseable {
        final Header header;
        private byte[] bytes;
        final Ledger ledger;
        Frame(Header header, byte[] bytes, Ledger ledger) { this.header = header; this.bytes = bytes; this.ledger = ledger; }
        byte[] bytes() { if (bytes == null) throw new IllegalStateException("released"); return bytes; }
        @Override public void close() {
            if (bytes != null) { int length = bytes.length; bytes = null; ledger.release(length); }
        }
    }

    // Candidate assembly: no implicit cumulation. Only the fixed header and one exact accepted frame.
    static final class Decoder extends ChannelInboundHandlerAdapter {
        final int maximum, timeout;
        final Ledger ledger;
        final NanoClock clock;
        final byte[] prefix = new byte[HEADER];
        int headerRead, used;
        Frame current;
        Deadline deadline;
        io.netty.util.concurrent.ScheduledFuture<?> timer;
        volatile String rejected;
        Decoder(int maximum, int timeout, Ledger ledger, NanoClock clock) {
            this.maximum = maximum; this.timeout = timeout; this.ledger = ledger; this.clock = clock;
        }
        @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {
            ByteBuf in = (ByteBuf) msg;
            try {
                while (in.isReadable()) {
                    if (deadline == null) begin(ctx);
                    if (deadline.expired()) { reject(ctx, "timeout"); return; }
                    if (current == null) {
                        int count = Math.min(in.readableBytes(), HEADER - headerRead);
                        in.readBytes(prefix, headerRead, count); headerRead += count;
                        if (headerRead != HEADER) continue;
                        Header h = inspect(prefix, maximum);
                        ledger.reserve(h.total());
                        try {
                            current = new Frame(h, new byte[h.total()], ledger);
                        } catch (RuntimeException | Error e) {
                            ledger.release(h.total()); throw e;
                        }
                        System.arraycopy(prefix, 0, current.bytes(), 0, HEADER);
                        used = HEADER;
                    }
                    int count = Math.min(in.readableBytes(), current.header.total() - used);
                    in.readBytes(current.bytes(), used, count); used += count;
                    if (used == current.header.total()) {
                        if (deadline.expired()) { reject(ctx, "timeout"); return; }
                        Frame ready = current; current = null;
                        reset();
                        ctx.fireChannelRead(ready);
                    }
                }
            } catch (IllegalArgumentException | IllegalStateException e) {
                reject(ctx, e.getMessage());
            } finally { in.release(); }
        }
        private void begin(ChannelHandlerContext ctx) {
            deadline = Deadline.afterMillis(clock, timeout);
            schedule(ctx, deadline);
        }
        private void schedule(ChannelHandlerContext ctx, Deadline expected) {
            timer = ctx.executor().schedule(() -> {
                if (deadline != expected) return;
                if (expected.expired()) reject(ctx, "timeout");
                else schedule(ctx, expected);
            }, expected.remainingNanos(), TimeUnit.NANOSECONDS);
        }
        void checkTimeout(ChannelHandlerContext ctx) {
            if (deadline != null && deadline.expired()) reject(ctx, "timeout");
        }
        private void reset() {
            if (timer != null) timer.cancel(false);
            timer = null; deadline = null; headerRead = 0; used = 0;
        }
        private void discard() {
            if (current != null) current.close();
            current = null; reset();
        }
        private void reject(ChannelHandlerContext ctx, String reason) {
            rejected = reason; discard(); ctx.close();
        }
        @Override public void channelInactive(ChannelHandlerContext ctx) {
            discard(); ctx.fireChannelInactive();
        }
        @Override public void handlerRemoved(ChannelHandlerContext ctx) { discard(); }
    }
}
