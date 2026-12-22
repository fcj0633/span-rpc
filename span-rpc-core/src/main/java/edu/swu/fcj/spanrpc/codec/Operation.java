package edu.swu.fcj.spanrpc.codec;

import java.util.IdentityHashMap;
import java.util.Objects;

import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;

/** 一次转换独占的预算。所有计数与祖先状态均由当前工作者使用。 */
public final class Operation {
    public enum Direction {
        WRITE_ARGUMENTS, READ_ARGUMENTS, WRITE_VALUE, READ_VALUE, WRITE_ERROR, READ_ERROR;

        public boolean writing() {
            return this == WRITE_ARGUMENTS || this == WRITE_VALUE || this == WRITE_ERROR;
        }
    }

    public enum PathKind { ARGUMENT, PROPERTY, ELEMENT, MAP_KEY, MAP_VALUE }

    private static final int MAX_PATH = 16;

    private final StructureLimits limits;
    private final int bodyLimit;
    private final Direction direction;
    private final StopCheck stopCheck;
    private final IdentityHashMap<Object, Boolean> ancestors;
    private final PathKind[] pathKinds = new PathKind[MAX_PATH];
    private final int[] pathIndices = new int[MAX_PATH];
    private int pathDepth;
    private int remainingValues;
    private int depth;
    private CodecFailure failure;

    public Operation(StructureLimits limits, int bodyLimit, Direction direction, StopCheck stopCheck) {
        if (bodyLimit < 0) throw new IllegalArgumentException("Negative body limit");
        this.limits = Objects.requireNonNull(limits);
        this.bodyLimit = bodyLimit;
        this.direction = Objects.requireNonNull(direction);
        this.stopCheck = Objects.requireNonNull(stopCheck);
        remainingValues = limits.maxValues();
        ancestors = direction.writing() ? new IdentityHashMap<>() : null;
    }

    public StructureLimits limits() { return limits; }
    public int bodyLimit() { return bodyLimit; }
    public Direction direction() { return direction; }
    public int remainingValues() { return remainingValues; }

    public void checkpoint() throws CodecFailure {
        if (failure != null) throw failure;
        try {
            stopCheck.checkpoint();
        } catch (CodecFailure stopped) {
            throw failure(stopped.reason());
        } catch (RuntimeException unexpected) {
            throw failure(INTERNAL);
        }
    }

    /** 记录首个转换失败；之后不能继续推进或交付。 */
    public CodecFailure failure(CodecFailure.Reason reason) {
        if (failure == null) failure = new CodecFailure(reason, direction, position());
        return failure;
    }

    public void chargeValues(int count) throws CodecFailure {
        checkpoint();
        checkRemaining(count);
        remainingValues -= count;
    }

    /** 只预检，随后子值入口仍须各自计量。 */
    public void checkChildren(int count) throws CodecFailure {
        checkpoint();
        checkRemaining(count);
    }

    private void checkRemaining(int count) throws CodecFailure {
        if (count < 0) throw failure(INTERNAL);
        if (count > remainingValues) throw failure(LIMIT);
    }

    public void checkItem(int index) throws CodecFailure {
        checkpoint();
        if (index < 0) throw failure(INTERNAL);
        if (index >= limits.maxItems()) throw failure(LIMIT);
    }

    public void enterContainer() throws CodecFailure {
        checkpoint();
        if (depth >= limits.maxDepth()) throw failure(LIMIT);
        depth++;
    }

    public void leaveContainer() {
        if (depth == 0) {
            failure(INTERNAL);
            throw new IllegalStateException("Container depth underflow");
        }
        depth--;
    }

    public void enterIdentity(Object value) throws CodecFailure {
        checkpoint();
        if (ancestors == null || value == null) throw failure(INTERNAL);
        if (ancestors.containsKey(value)) throw failure(CYCLE);
        if (ancestors.size() >= limits.maxDepth()) throw failure(LIMIT);
        ancestors.put(value, true);
    }

    public void leaveIdentity(Object value) {
        if (ancestors == null || ancestors.remove(value) == null) {
            failure(INTERNAL);
            throw new IllegalStateException("Unknown ancestor identity");
        }
    }

    public void checkTextLength(int chars) throws CodecFailure {
        checkLength(chars, limits.maxChars());
    }

    public void checkNumberLength(int chars) throws CodecFailure {
        checkLength(chars, limits.maxNumberChars());
    }

    private void checkLength(int count, int limit) throws CodecFailure {
        checkpoint();
        if (count < 0) throw failure(INTERNAL);
        if (count > limit) throw failure(LIMIT);
    }

    /** 仅接受本地槽号/索引，路径超出16层时继续记录栈深以便正确恢复。 */
    public void pushPath(PathKind kind, int index) throws CodecFailure {
        checkpoint();
        if (kind == null || index < 0 || pathDepth == Integer.MAX_VALUE) throw failure(INTERNAL);
        if (pathDepth < MAX_PATH) {
            pathKinds[pathDepth] = kind;
            pathIndices[pathDepth] = index;
        }
        pathDepth++;
    }

    public void popPath() {
        if (pathDepth == 0) {
            failure(INTERNAL);
            throw new IllegalStateException("Diagnostic path underflow");
        }
        pathDepth--;
        if (pathDepth < MAX_PATH) pathKinds[pathDepth] = null;
    }

    /** 成功交付前确认本次转换的所有局部作用域已恢复。 */
    public void checkComplete() throws CodecFailure {
        checkpoint();
        if (depth != 0 || pathDepth != 0 || ancestors != null && !ancestors.isEmpty()) {
            throw failure(INTERNAL);
        }
    }

    private String position() {
        var result = new StringBuilder("$");
        for (int i = 0; i < Math.min(pathDepth, MAX_PATH); i++) {
            result.append('/').append(pathKinds[i].name()).append('[').append(pathIndices[i]).append(']');
        }
        if (pathDepth > MAX_PATH) result.append("/...");
        return result.toString();
    }
}
