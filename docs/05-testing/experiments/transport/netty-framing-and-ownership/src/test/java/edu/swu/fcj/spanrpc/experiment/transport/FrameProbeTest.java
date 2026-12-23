package edu.swu.fcj.spanrpc.experiment.transport;

import edu.swu.fcj.spanrpc.codec.*;
import edu.swu.fcj.spanrpc.config.SerializationConfig;
import edu.swu.fcj.spanrpc.error.*;
import edu.swu.fcj.spanrpc.model.*;
import io.netty.buffer.*;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static edu.swu.fcj.spanrpc.experiment.transport.WireProbe.*;
import static org.junit.jupiter.api.Assertions.*;

public class FrameProbeTest {
    public interface Api { String echo(String s); void done(); }

    static byte[] text(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    static byte[] response(long id) { return frame(RESPONSE, VALUE, id, new byte[0], text("\"ok\"")); }
    static void push(EmbeddedChannel ch, byte[] data, int offset, int count) {
        if (count > 0) ch.writeInbound(Unpooled.wrappedBuffer(data, offset, count));
    }
    static void take(EmbeddedChannel ch, byte[] expected) {
        Frame actual = ch.readInbound();
        assertNotNull(actual);
        try (actual) { assertArrayEquals(expected, actual.bytes()); }
    }

    @Test void framingEverySplitAndCoalescedTail() {
        byte[] bytes = response(1);
        for (int split = 1; split < bytes.length; split++) {
            var ledger = new Ledger(4096);
            var ch = new EmbeddedChannel(new Decoder(1024, 100, ledger, () -> 0));
            try {
                push(ch, bytes, 0, split); assertNull(ch.readInbound());
                push(ch, bytes, split, bytes.length - split); take(ch, bytes);
                assertEquals(0, ledger.held.get());
            } finally { ch.finishAndReleaseAll(); }
        }
        var ledger = new Ledger(4096);
        var ch = new EmbeddedChannel(new Decoder(1024, 100, ledger, () -> 0));
        try {
            byte[] b = response(2), c = response(3);
            byte[] combined = ByteBuffer.allocate(bytes.length + b.length + 7).put(bytes).put(b).put(c, 0, 7).array();
            push(ch, combined, 0, combined.length); take(ch, bytes); take(ch, b);
            assertNull(ch.readInbound());
            push(ch, c, 7, c.length - 7); take(ch, c);
            assertEquals(0, ledger.held.get());
            System.out.println("F1 split points=" + (bytes.length - 1) + ", coalesced two + partial third; peak=" + ledger.peak.get());
        } finally { ch.finishAndReleaseAll(); }
    }

    @Test void lengthLimitsBeforeAllocationAndProtocolBranches() {
        int m = 1024;
        byte[] wrongMagic = header(RESPONSE, JSON, VALUE, 1, 0, 1); wrongMagic[0] = 0;
        byte[] wrongVersion = header(RESPONSE, JSON, VALUE, 1, 0, 1); wrongVersion[4] = 2;
        for (byte[] bad : List.of(wrongMagic, wrongVersion, header(RESPONSE, JSON, VALUE, 1, 0, -1),
                header(RESPONSE, JSON, VALUE, 1, Integer.MAX_VALUE, Integer.MAX_VALUE),
                header(RESPONSE, JSON, VALUE, 1, 0, m - HEADER + 1),
                header(RESPONSE, JSON, VALUE, 0, 0, 1),
                header(99, JSON, VALUE, 1, 0, 1))) {
            var ledger = new Ledger(m);
            var decoder = new Decoder(m, 100, ledger, () -> 0);
            var ch = new EmbeddedChannel(decoder);
            push(ch, bad, 0, bad.length);
            assertFalse(ch.isOpen()); assertEquals(0, ledger.acquisitions.get());
            ch.finishAndReleaseAll();
        }
        assertTrue(branchValid(inspect(header(RESPONSE, JSON, VOID, 1, 0, 0), m)));
        assertFalse(branchValid(inspect(header(RESPONSE, JSON, VOID, 1, 0, 1), m)));
        assertFalse(branchValid(inspect(header(RESPONSE, 99, VALUE, 1, 0, 1), m)));
        assertFalse(branchValid(inspect(header(RESPONSE, JSON, 99, 1, 0, 1), m)));
        byte[] exact = frame(RESPONSE, VALUE, 1, new byte[0], new byte[m - HEADER]);
        var ledger = new Ledger(m);
        var ch = new EmbeddedChannel(new Decoder(m, 100, ledger, () -> 0));
        push(ch, exact, 0, HEADER);
        assertEquals(m, ledger.held.get());
        push(ch, exact, HEADER, exact.length - HEADER);
        take(ch, exact); assertEquals(0, ledger.held.get()); ch.finishAndReleaseAll();
        var refused = new Ledger(m - 1);
        ch = new EmbeddedChannel(new Decoder(m, 100, refused, () -> 0));
        push(ch, exact, 0, HEADER);
        assertFalse(ch.isOpen()); assertEquals(0, refused.acquisitions.get()); ch.finishAndReleaseAll();
        System.out.println("F2 exact M=" + m + ", one-less capacity/overlong/negative/overflow rejected before allocation");
    }

    @Test void partialDeadlineStaysFixedAndIdleIsExempt() {
        byte[] wire = response(1);
        var clock = new AtomicLong();
        var ledger = new Ledger(1024);
        var decoder = new Decoder(1024, 10, ledger, clock::get);
        var ch = new EmbeddedChannel(decoder);
        try {
            clock.set(100_000_000); decoder.checkTimeout(ch.pipeline().context(decoder)); assertTrue(ch.isOpen());
            push(ch, wire, 0, HEADER);
            assertEquals(wire.length, ledger.held.get());
            clock.addAndGet(9_000_000); push(ch, wire, HEADER, 1);
            assertTrue(ch.isOpen());
            clock.addAndGet(1_000_000); push(ch, wire, HEADER + 1, wire.length - HEADER - 1);
            assertFalse(ch.isOpen()); assertEquals("timeout", decoder.rejected); assertEquals(0, ledger.held.get());
        } finally { ch.finishAndReleaseAll(); }
        // The scheduled callback itself, with EmbeddedEventLoop's time advanced, closes a silent partial frame.
        var silentClock = new AtomicLong();
        var silent = new Decoder(1024, 10, ledger, silentClock::get);
        var channel = new EmbeddedChannel(silent);
        try {
            push(channel, wire, 0, 1);
            silentClock.set(10_000_000);
            channel.advanceTimeBy(10, java.util.concurrent.TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            assertFalse(channel.isOpen()); assertEquals("timeout", silent.rejected);
        } finally { channel.finishAndReleaseAll(); }
        var truncated = new EmbeddedChannel(new Decoder(1024, 10, ledger, () -> 0));
        push(truncated, wire, 0, HEADER);
        truncated.close(); truncated.finishAndReleaseAll(); assertEquals(0, ledger.held.get());
        System.out.println("F3 first-byte deadline exact; drip no refresh; silent timer + channel close release; idle exempt");
    }

    @Test void defaultMegabyteAndRepeatedTimerCancellation() {
        int maximum = 1024 * 1024;
        var ledger = new Ledger(maximum);
        var ch = new EmbeddedChannel(new Decoder(maximum, 3000, ledger, () -> 0));
        try {
            byte[] exact = frame(RESPONSE, VALUE, 1, new byte[0], new byte[maximum - HEADER]);
            for (int position = 0; position < exact.length; position += 8192) {
                push(ch, exact, position, Math.min(8192, exact.length - position));
            }
            take(ch, exact);
            byte[] small = response(2);
            for (int i = 0; i < 400; i++) { push(ch, small, 0, small.length); take(ch, small); }
            assertEquals(-1, ch.runScheduledPendingTasks());
            assertEquals(0, ledger.held.get());
            assertEquals(maximum, ledger.peak.get());
            System.out.println("F6 full 1 MiB in 8192-byte reads, 400 cancelled timers, no pending deadline");
        } finally { ch.finishAndReleaseAll(); }
    }

    @Test void routeStrictAndActualCodecBodyOffset() throws Exception {
        var identity = ServiceIdentity.of(Api.class);
        var catalog = MethodCatalog.inspect(Api.class);
        var signature = MethodSignature.from(Api.class.getMethod("echo", String.class));
        byte[] route = route(identity, signature);
        assertEquals(new Route(identity, signature), route(route, 0, route.length));
        var unicode = new ServiceIdentity("包.接口$内部", "default", "1.0.0");
        var arrays = new MethodSignature("方法", List.of("[Ljava.lang.String;", "[I"));
        byte[] names = route(unicode, arrays);
        assertEquals(new Route(unicode, arrays), route(names, 0, names.length));
        byte[] bad = names.clone(); bad[2] = (byte) 0xff;
        assertThrows(Exception.class, () -> route(bad, 0, bad.length));
        assertThrows(Exception.class, () -> route(names, 0, names.length - 1));
        assertThrows(Exception.class, () -> route(Arrays.copyOf(names, names.length + 1), 0, names.length + 1));
        var maxCount = new MethodSignature("many", Collections.nCopies(255, "int"));
        byte[] maxNames = route(identity, maxCount);
        assertEquals(maxCount, route(maxNames, 0, maxNames.length).method());
        assertThrows(IllegalArgumentException.class, () -> route(identity, new MethodSignature("many", Collections.nCopies(256, "int"))));
        assertThrows(IllegalArgumentException.class, () -> route(identity, new MethodSignature("x".repeat(65536), List.of())));
        var method = catalog.entries().get(signature);
        var ledger = new Ledger(2 * 1024 * 1024);
        ByteCapacity cap = n -> { ledger.reserve(n); return () -> ledger.release(n); };
        try (var a = CodecAssembly.openDefault(SerializationConfig.defaults())) {
            var plans = a.prepare(catalog);
            int b = 1024 - HEADER - route.length;
            byte[] frame;
            try (var body = a.writeArguments(plans, method, new Object[]{"中"}, b, cap, () -> false)) {
                int frameSize = HEADER + route.length + body.length();
                ledger.reserve(frameSize);
                ByteBuf direct = null;
                try {
                    direct = Unpooled.directBuffer(frameSize, frameSize);
                    assertEquals(frameSize, direct.capacity());
                    direct.writeBytes(header(REQUEST, JSON, 0, 1, route.length, body.length()));
                    direct.writeBytes(route); direct.writeBytes(body.readOnlyBytes());
                    frame = new byte[direct.readableBytes()];
                    direct.readBytes(frame);
                } finally { if (direct != null) assertTrue(direct.release()); ledger.release(frameSize); }
            }
            Header h = inspect(frame, 1024);
            assertTrue(branchValid(h));
            assertEquals(new Route(identity, signature), route(frame, HEADER, h.route()));
            assertArrayEquals(new Object[]{"中"}, a.readArguments(plans, method, frame, HEADER + h.route(),
                    h.body(), h.body(), () -> false));
            assertEquals(0, ledger.held.get());
            try (var error = a.writeError(RemoteErrorCode.SERVER_BUSY, ExecutionEvidence.NOT_EXECUTED,
                    1024 - HEADER, cap, () -> false)) {
                byte[] data = new byte[error.length()]; error.readOnlyBytes().get(data);
                byte[] response = frame(RESPONSE, ERROR, 1, new byte[0], data);
                Header eh = inspect(response, 1024);
                assertTrue(branchValid(eh));
                assertEquals(ExecutionEvidence.NOT_EXECUTED, RemoteErrorCode.map(a.readError(response, HEADER,
                        eh.body(), eh.body(), () -> false)).evidence());
            }
            assertEquals(0, ledger.held.get());
        }
        System.out.println("F4 route=" + route.length + " bytes, actual codec offset and error roundtrip; overlap peak=" + ledger.peak.get());
    }

    @Test void lengthFieldDecoderRetainsBackingAndCapacityIsNotSliceLength() {
        // Independent length prefix control. Stock LFBFD retains a small slice of a larger inbound allocation.
        var channel = new EmbeddedChannel(new LengthFieldBasedFrameDecoder(1024, 0, 4, 0, 4));
        ByteBuf parent = Unpooled.buffer(8192, 8192).writeInt(1).writeByte(7);
        channel.writeInbound(parent);
        ByteBuf slice = channel.readInbound();
        assertEquals(1, slice.capacity());
        assertTrue(parent.refCnt() > 0);
        slice.release(); assertEquals(0, parent.refCnt());
        channel.finishAndReleaseAll();
        System.out.println("F5 stock decoder 1-byte retained slice keeps 8192-byte parent alive until release");
    }
}
