package edu.swu.fcj.spanrpc.codec;

import java.io.InputStream;
import java.io.IOException;
import java.util.Objects;

import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;

/** 已接纳 backing 的单一业务段，外层所有者负责实际 backing 容量归还。 */
public final class BoundedInput implements AutoCloseable {
    private final Operation operation;
    private byte[] backing;
    private int position;
    private final int end;

    public BoundedInput(Operation operation, byte[] backing, int offset, int length) throws CodecFailure {
        this.operation = Objects.requireNonNull(operation);
        Objects.checkFromIndexSize(offset, length, backing.length);
        if (operation.direction().writing()) throw operation.failure(INTERNAL);
        operation.checkpoint();
        if (length > operation.bodyLimit()) throw operation.failure(LIMIT);
        this.backing = backing;
        position = offset;
        end = offset + length;
    }

    public InputStream stream() { return view; }
    public int remaining() { return end - position; }

    private final InputStream view = new InputStream() {
        @Override
        public int read() throws IOException {
            checkReadable();
            if (position == end) return -1;
            int value = backing[position++] & 0xff;
            operation.checkpoint();
            return value;
        }

        @Override
        public int read(byte[] target, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, target.length);
            checkReadable();
            if (length == 0) return 0;
            if (position == end) return -1;
            int count = Math.min(length, remaining());
            System.arraycopy(backing, position, target, offset, count);
            position += count;
            operation.checkpoint();
            return count;
        }

        @Override
        public long skip(long count) throws IOException {
            checkReadable();
            int skipped = (int) Math.min(Math.max(0L, count), remaining());
            position += skipped;
            operation.checkpoint();
            return skipped;
        }

        @Override
        public int available() throws IOException {
            checkReadable();
            return remaining();
        }

        // Reader/parser 仅借用视图；核心随后独立解除当前输入段的引用。
        @Override
        public void close() {}
    };

    private void checkReadable() throws CodecFailure {
        if (backing == null) throw operation.failure(INTERNAL);
        operation.checkpoint();
    }

    @Override
    public void close() {
        backing = null;
    }
}
