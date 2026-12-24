package edu.swu.fcj.spanrpc.transport;

import edu.swu.fcj.spanrpc.codec.ByteCapacity;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import static edu.swu.fcj.spanrpc.protocol.WireProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

final class TransportTestSupport {
    private TransportTestSupport() {}

    static byte[] frame(long id, int bytes) {
        var out = ByteBuffer.allocate(bytes);
        out.putInt(MAGIC).put((byte) VERSION).put((byte) RESPONSE).put((byte) JSON)
                .put((byte) (bytes == HEADER_BYTES ? VOID : VALUE)).putLong(id).putInt(0).putInt(bytes - HEADER_BYTES);
        for (int i = HEADER_BYTES; i < bytes; i++) out.put((byte) i);
        return out.array();
    }

    static final class Capacity implements ByteCapacity {
        final AtomicInteger held = new AtomicInteger();
        final AtomicInteger acquired = new AtomicInteger();
        final int limit;

        Capacity(int limit) { this.limit = limit; }

        @Override public Reservation tryAcquire(int bytes) {
            for (;;) {
                int used = held.get();
                if (bytes > limit - used) return null;
                if (held.compareAndSet(used, used + bytes)) break;
            }
            acquired.incrementAndGet();
            var released = new AtomicBoolean();
            return () -> {
                assertTrue(released.compareAndSet(false, true));
                assertTrue(held.addAndGet(-bytes) >= 0);
            };
        }
    }
}
