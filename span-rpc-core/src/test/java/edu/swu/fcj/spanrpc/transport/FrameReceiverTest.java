package edu.swu.fcj.spanrpc.transport;

import edu.swu.fcj.spanrpc.config.TransportConfig;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import static edu.swu.fcj.spanrpc.transport.TransportTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class FrameReceiverTest {
    private static final TransportConfig CONFIG = new TransportConfig(1024, 10);

    @Test void everySplitIncludingHeaderOnlyFramePreservesBytesAndOwnership() {
        for (int size : new int[]{24, 31}) {
            byte[] frame = frame(1, size);
            for (int split = 1; split < size; split++) {
                var capacity = new Capacity(1024);
                var received = new ArrayList<FrameLease>();
                var channel = new EmbeddedChannel(new FrameReceiver(CONFIG, new FrameAdmission(1, capacity), () -> 0,
                        (ch, lease) -> received.add(lease)));
                try {
                    push(channel, frame, 0, split);
                    assertTrue(received.isEmpty());
                    push(channel, frame, split, size - split);
                    try (var lease = received.getFirst()) {
                        assertEquals(size, capacity.held.get());
                        assertArrayEquals(frame, lease.borrowBytes());
                    }
                    received.getFirst().close();
                    assertEquals(0, capacity.held.get());
                } finally { channel.finishAndReleaseAll(); }
            }
        }
    }

    @Test void batchFirstByteSampleSurvivesSlowPriorFrameAndSlowDripCannotExtendDeadline() {
        var clock = new AtomicLong();
        var capacity = new Capacity(1024);
        var rejections = new ArrayList<Object>();
        var channel = new EmbeddedChannel(new FrameReceiver(CONFIG, new FrameAdmission(1, capacity), clock::get,
                (ch, lease) -> {
                    lease.close();
                    clock.set(9_000_000);
                    return true;
                }), events(rejections));
        try {
            byte[] first = frame(1, 24);
            byte[] next = frame(2, 30);
            byte[] batch = Arrays.copyOf(first, first.length + 1);
            batch[first.length] = next[0];
            push(channel, batch, 0, batch.length);
            push(channel, next, 1, 23);
            assertEquals(30, capacity.held.get());
            clock.set(10_000_000);
            push(channel, next, 24, 6);
            assertEquals(java.util.List.of(FrameReceiver.Rejection.DEADLINE), rejections);
            assertFalse(channel.isOpen());
            assertEquals(0, capacity.held.get());
        } finally { channel.finishAndReleaseAll(); }
    }

    @Test void idleNoTimerAndOldFrameTimerCannotCloseLaterPartialFrame() {
        var clock = new AtomicLong();
        var capacity = new Capacity(1024);
        var channel = new EmbeddedChannel(new FrameReceiver(CONFIG, new FrameAdmission(2, capacity), clock::get,
                (ch, lease) -> { lease.close(); return true; }));
        channel.freezeTime();
        byte[] wire = frame(1, 28);
        try {
            channel.advanceTimeBy(100, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            assertTrue(channel.isOpen());
            push(channel, wire, 0, 1);
            clock.set(5_000_000);
            channel.advanceTimeBy(5, TimeUnit.MILLISECONDS);
            byte[] tailAndNext = Arrays.copyOfRange(wire, 1, wire.length + 24);
            System.arraycopy(wire, 0, tailAndNext, wire.length - 1, 24);
            push(channel, tailAndNext, 0, tailAndNext.length);
            assertEquals(28, capacity.held.get());
            clock.set(10_000_000);
            channel.advanceTimeBy(5, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            assertTrue(channel.isOpen());
            clock.set(15_000_000);
            channel.advanceTimeBy(5, TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
            assertFalse(channel.isOpen());
            assertEquals(0, capacity.held.get());
        } finally { channel.finishAndReleaseAll(); }
    }

    @Test void partialAndTransferredFramesShareSlotsAndRejectedOrRemovedFrameReleases() {
        var capacity = new Capacity(64);
        var admission = new FrameAdmission(1, capacity);
        byte[] frame = frame(1, 32);
        var received = new ArrayList<FrameLease>();
        var receiver = new FrameReceiver(CONFIG, admission, () -> 0, (ch, lease) -> received.add(lease));
        var first = new EmbeddedChannel(receiver);
        try {
            push(first, frame, 0, 24);
            assertEquals(32, capacity.held.get());
            first.pipeline().remove(receiver);
            assertEquals(0, capacity.held.get());
        } finally { first.finishAndReleaseAll(); }

        for (int i = 0; i < 20; i++) {
            var reject = new EmbeddedChannel(new FrameReceiver(CONFIG, admission, () -> 0, (ch, lease) -> false));
            push(reject, frame, 0, frame.length);
            assertFalse(reject.isOpen());
            assertEquals(0, capacity.held.get());
            reject.finishAndReleaseAll();
        }
        var transferred = new EmbeddedChannel(new FrameReceiver(CONFIG, admission, () -> 0,
                (ch, lease) -> received.add(lease)));
        var blocked = new EmbeddedChannel(new FrameReceiver(CONFIG, admission, () -> 0, (ch, lease) -> fail()));
        try {
            push(transferred, frame, 0, frame.length);
            transferred.close();
            assertEquals(32, capacity.held.get());
            int acquisitions = capacity.acquired.get();
            push(blocked, frame, 0, 24);
            assertFalse(blocked.isOpen());
            assertEquals(acquisitions, capacity.acquired.get());
            received.getFirst().close();
            assertEquals(0, capacity.held.get());
        } finally {
            transferred.finishAndReleaseAll();
            blocked.finishAndReleaseAll();
        }
    }

    @Test void invalidOrOversizeHeaderDoesNotAllocateAndByteRefusalReturnsSlot() {
        var capacity = new Capacity(27);
        var admission = new FrameAdmission(1, capacity);
        byte[] invalid = frame(1, 28);
        invalid[0] = 0;
        for (byte[] header : new byte[][]{invalid, frame(1, 1025), frame(1, 28)}) {
            var channel = new EmbeddedChannel(new FrameReceiver(CONFIG, admission, () -> 0, (ch, lease) -> fail()));
            push(channel, header, 0, 24);
            assertFalse(channel.isOpen());
            assertEquals(0, capacity.acquired.get());
            channel.finishAndReleaseAll();
        }
        var channel = new EmbeddedChannel(new FrameReceiver(CONFIG, admission, () -> 0, (ch, lease) -> {
            lease.close();
            return true;
        }));
        try {
            push(channel, frame(2, 27), 0, 27);
            assertEquals(1, capacity.acquired.get());
            assertEquals(0, capacity.held.get());
        } finally { channel.finishAndReleaseAll(); }
    }

    @Test void downstreamExceptionClosesChannelAndReleasesInputAndLease() {
        var capacity = new Capacity(64);
        var rejections = new ArrayList<Object>();
        var channel = new EmbeddedChannel(new FrameReceiver(CONFIG, new FrameAdmission(1, capacity), () -> 0,
                (ch, lease) -> { throw new IllegalStateException("fixture failure"); }), events(rejections));
        try {
            var input = Unpooled.wrappedBuffer(frame(1, 32));
            channel.writeInbound(input);
            assertEquals(java.util.List.of(FrameReceiver.Rejection.DOWNSTREAM), rejections);
            assertEquals(0, input.refCnt());
            assertEquals(0, capacity.held.get());
            assertFalse(channel.isOpen());
        } finally { channel.finishAndReleaseAll(); }
    }

    private static void push(EmbeddedChannel channel, byte[] bytes, int offset, int length) {
        var buf = Unpooled.wrappedBuffer(bytes, offset, length);
        channel.writeInbound(buf);
        assertEquals(0, buf.refCnt());
    }

    private static ChannelInboundHandlerAdapter events(ArrayList<Object> events) {
        return new ChannelInboundHandlerAdapter() {
            @Override public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
                events.add(event);
            }
        };
    }
}
