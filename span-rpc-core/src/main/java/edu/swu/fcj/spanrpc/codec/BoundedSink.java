package edu.swu.fcj.spanrpc.codec;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Objects;
import java.util.function.IntFunction;

import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;

/** 核心独占输出，只有完整写入回调成功退出后才移交实际数组。 */
public final class BoundedSink implements AutoCloseable {
    @FunctionalInterface
    public interface Writer {
        /** 调用返回前必须完成适配器自身 flush/close。 */
        void write(OutputStream output) throws IOException;
    }

    private static final int INITIAL_CAPACITY = 4096;

    private final Operation operation;
    private final ByteCapacity capacities;
    private final IntFunction<byte[]> allocator;
    private OwnedBytes owned;
    private int used;

    private BoundedSink(Operation operation, ByteCapacity capacities, IntFunction<byte[]> allocator) throws CodecFailure {
        this.operation = operation;
        this.capacities = capacities;
        this.allocator = allocator;
        owned = OwnedBytes.allocate(Math.min(operation.bodyLimit(), INITIAL_CAPACITY), capacities, operation, allocator);
    }

    public static SealedBody encode(Operation operation, ByteCapacity capacities, Writer writer) throws CodecFailure {
        return encode(operation, capacities, writer, byte[]::new);
    }

    // 使用包内分配注入验证实际申请后的分配失败及停止窗口。
    static SealedBody encode(Operation operation, ByteCapacity capacities, Writer writer,
                             IntFunction<byte[]> allocator) throws CodecFailure {
        Objects.requireNonNull(operation);
        Objects.requireNonNull(capacities);
        Objects.requireNonNull(writer);
        Objects.requireNonNull(allocator);
        if (!operation.direction().writing()) throw operation.failure(INTERNAL);
        try (var sink = new BoundedSink(operation, capacities, allocator)) {
            writer.write(sink.view);
            return sink.seal();
        } catch (CodecFailure failure) {
            throw safeFailure(operation, failure.reason(), failure);
        } catch (IOException failure) {
            throw safeFailure(operation, IO, failure);
        } catch (RuntimeException failure) {
            throw safeFailure(operation, INTERNAL, failure);
        }
    }

    private static CodecFailure safeFailure(Operation operation, CodecFailure.Reason reason, Exception source) {
        CodecFailure recorded = operation.failure(reason);
        var failure = new CodecFailure(recorded.reason(), recorded.direction(), recorded.position());
        // 只保留有限清理诊断；致命错误仍传播。
        for (Throwable suppressed : source.getSuppressed()) {
            if (suppressed instanceof Error fatal) throw fatal;
        }
        if (source.getSuppressed().length > 0) failure.addSuppressed(new IOException("Local cleanup failed"));
        return failure;
    }

    private final OutputStream view = new OutputStream() {
        @Override
        public void write(int value) throws IOException {
            prepareWrite(1);
            owned.bytes()[used++] = (byte) value;
            operation.checkpoint();
        }

        @Override
        public void write(byte[] source, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, source.length);
            prepareWrite(length);
            System.arraycopy(source, offset, owned.bytes(), used, length);
            used += length;
            operation.checkpoint();
        }

        @Override
        public void flush() throws IOException {
            ensureOpen();
            operation.checkpoint();
        }

        // 借用视图关闭不参与核心封存或实际容量归还。
        @Override
        public void close() {}
    };

    private void ensureOpen() throws CodecFailure {
        if (owned == null) throw operation.failure(INTERNAL);
    }

    private void prepareWrite(int length) throws CodecFailure {
        ensureOpen();
        operation.checkpoint();
        if (length > operation.bodyLimit() - used) throw operation.failure(LIMIT);
        int required = used + length;
        int capacity = owned.bytes().length;
        if (required > capacity) {
            int next = nextCapacity(operation.bodyLimit(), capacity, required);
            try {
                grow(next);
            } catch (CodecFailure failure) {
                throw safeFailure(operation, failure.reason(), failure);
            } catch (RuntimeException failure) {
                throw safeFailure(operation, INTERNAL, failure);
            }
        }
        operation.checkpoint();
    }

    static int nextCapacity(int bodyLimit, int capacity, int required) {
        return (int) Math.min(bodyLimit, Math.max((long) required, 2L * capacity));
    }

    private void grow(int capacity) throws CodecFailure {
        // 新旧完整容量同时登记；申请成功才实际分配。
        OwnedBytes next = OwnedBytes.allocate(capacity, capacities, operation, allocator);
        boolean installed = false;
        try {
            operation.checkpoint();
            System.arraycopy(owned.bytes(), 0, next.bytes(), 0, used);
            operation.checkpoint();
            OwnedBytes previous = owned;
            owned = next;
            installed = true;
            previous.close();
        } catch (CodecFailure | RuntimeException | Error failure) {
            if (!installed) {
                try {
                    next.close();
                } catch (CodecFailure cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    private SealedBody seal() throws CodecFailure {
        ensureOpen();
        operation.checkComplete();
        var sealed = new SealedBody(owned, used);
        owned = null;
        return sealed;
    }

    @Override
    public void close() throws CodecFailure {
        OwnedBytes release = owned;
        owned = null;
        if (release != null) release.close();
    }
}
