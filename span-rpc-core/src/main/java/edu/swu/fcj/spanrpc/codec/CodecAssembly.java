package edu.swu.fcj.spanrpc.codec;

import edu.swu.fcj.spanrpc.codec.json.JsonValueCodec;
import edu.swu.fcj.spanrpc.config.SerializationConfig;
import edu.swu.fcj.spanrpc.error.*;
import edu.swu.fcj.spanrpc.lifecycle.CleanupReport;
import edu.swu.fcj.spanrpc.model.MethodCatalog;
import edu.swu.fcj.spanrpc.model.ServiceMethod;
import edu.swu.fcj.spanrpc.model.TypeShape;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.invoke.MethodType;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;

import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;
import static edu.swu.fcj.spanrpc.codec.Operation.Direction.*;

/**
 * 单角色的局部序列化装配。真实角色负责接纳、启动期限、关闭等待及传输提交。
 * 此处只协调组件的实际使用关系，外部代码始终在短同步区之外执行。
 */
public final class CodecAssembly implements AutoCloseable {
    private final SerializationConfig config;
    private final boolean owned;
    private BodyCodec codec;
    private volatile boolean closing;
    private int active;
    private boolean releasing;
    private Failure closeFailure;
    private BodyCodec failedRelease;

    private CodecAssembly(SerializationConfig config, BodyCodec codec, boolean owned) {
        this.config = Objects.requireNonNull(config);
        this.codec = Objects.requireNonNull(codec);
        this.owned = owned;
    }

    /** P0 唯一默认组件。角色传入其固定 serialization() 快照。 */
    public static CodecAssembly openDefault(SerializationConfig config) {
        return openOwned(config, new JsonValueCodec(config.structureLimits()));
    }

    /** 接管自有组件，初始化失败时先尝试清理已取得的部分资源。 */
    public static CodecAssembly openOwned(SerializationConfig config, BodyCodec codec) {
        var assembly = new CodecAssembly(config, codec, true);
        try {
            codec.initialize(config.structureLimits());
            return assembly;
        } catch (Exception failure) {
            restoreInterrupt(failure);
            boolean released = false;
            try {
                codec.close();
                released = true;
            } catch (Exception cleanup) {
                restoreInterrupt(cleanup);
            }
            throw new InitializationFailure(new CleanupReport(released ? 0 : 1, 0));
        } catch (Error fatal) {
            try {
                codec.close();
            } catch (Exception cleanup) {
                restoreInterrupt(cleanup);
                fatal.addSuppressed(lifecycleFailure());
            } catch (Error cleanup) {
                if (cleanup != fatal) fatal.addSuppressed(cleanup);
            }
            throw fatal;
        }
    }

    /** 局部初始化失败，角色依据实际清理结果确定启动结果及残余责任。 */
    public static final class InitializationFailure extends RuntimeException {
        private final CleanupReport cleanupReport;

        private InitializationFailure(CleanupReport cleanupReport) {
            super("Codec initialization failed", null, false, true);
            this.cleanupReport = cleanupReport;
        }

        public Failure failure() { return Failure.local(RpcErrorCode.INTERNAL, FailureStage.LIFECYCLE); }
        public CleanupReport cleanupReport() { return cleanupReport; }
    }

    /** 外部拥有者已经初始化并保证配置/并发合同；本实例仅借用关系。 */
    public static CodecAssembly attachShared(SerializationConfig config, BodyCodec codec) {
        return new CodecAssembly(config, codec, false);
    }

    private static RpcException lifecycleFailure() {
        return new RpcException(Failure.local(RpcErrorCode.INTERNAL, FailureStage.LIFECYCLE));
    }

    private static void restoreInterrupt(Exception failure) {
        if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
    }

    /** 每次可信目录独立准备；由角色管理目录数量及保有期。 */
    public PreparedMethods prepare(MethodCatalog catalog) {
        if (closing) throw new RpcException(Failure.local(RpcErrorCode.CLOSING, FailureStage.LIFECYCLE));
        var entries = new PlanPreparer().prepare(catalog, config.prepareLimits(), config.structureLimits());
        if (closing) throw new RpcException(Failure.local(RpcErrorCode.CLOSING, FailureStage.LIFECYCLE));
        return new PreparedMethods(this, entries);
    }

    public static final class PreparedMethods {
        private final CodecAssembly owner;
        private final Map<ServiceMethod, PlanEntry> entries;

        private PreparedMethods(CodecAssembly owner, Map<ServiceMethod, PlanEntry> entries) {
            this.owner = owner;
            this.entries = entries;
        }

        public Map<ServiceMethod, PlanEntry> entries() { return entries; }
    }

    private MethodPlan plan(PreparedMethods methods, ServiceMethod method, Operation op) throws CodecFailure {
        if (methods == null || methods.owner != this || method == null) throw op.failure(INTERNAL);
        PlanEntry entry = methods.entries.get(method);
        if (entry instanceof PlanEntry.Ready ready) return ready.plan();
        throw op.failure(entry == null ? INTERNAL : TYPE);
    }

    private Operation operation(Operation.Direction direction, int bodyLimit, BooleanSupplier stop) {
        Objects.requireNonNull(stop);
        return new Operation(config.structureLimits(), bodyLimit, direction,
                StopCheck.forOperation(() -> closing || stop.getAsBoolean(), direction));
    }

    public SealedBody writeArguments(PreparedMethods methods, ServiceMethod method, Object[] args,
                                     int bodyLimit, ByteCapacity capacity, BooleanSupplier stop) throws CodecFailure {
        Operation op = operation(WRITE_ARGUMENTS, bodyLimit, stop);
        MethodPlan plan = plan(methods, method, op);
        checkArguments(plan, args, op, false);
        return write(op, capacity, (component, out) -> component.writeArguments(plan, args, out, op));
    }

    public Object[] readArguments(PreparedMethods methods, ServiceMethod method, byte[] bytes, int offset,
                                  int length, int bodyLimit, BooleanSupplier stop) throws CodecFailure {
        Operation op = operation(READ_ARGUMENTS, bodyLimit, stop);
        MethodPlan plan = plan(methods, method, op);
        return read(op, bytes, offset, length, (component, in) -> {
            Object[] result = component.readArguments(plan, in, op);
            checkArguments(plan, result, op, true);
            return result;
        });
    }

    public SealedBody writeValue(PreparedMethods methods, ServiceMethod method, Object value,
                                 int bodyLimit, ByteCapacity capacity, BooleanSupplier stop) throws CodecFailure {
        Operation op = operation(WRITE_VALUE, bodyLimit, stop);
        MethodPlan plan = plan(methods, method, op);
        checkRoot(plan.result(), value, op, false);
        return write(op, capacity, (component, out) -> component.writeValue(plan, value, out, op));
    }

    public Object readValue(PreparedMethods methods, ServiceMethod method, byte[] bytes, int offset,
                            int length, int bodyLimit, BooleanSupplier stop) throws CodecFailure {
        Operation op = operation(READ_VALUE, bodyLimit, stop);
        MethodPlan plan = plan(methods, method, op);
        if (ValueTypes.erasure(plan.result()) == void.class) throw op.failure(SHAPE);
        return read(op, bytes, offset, length, (component, in) -> {
            Object result = component.readValue(plan, in, op);
            checkRoot(plan.result(), result, op, true);
            return result;
        });
    }

    /** 调用方提供已确认的执行证据；固定模板由核心构造，不接收任意描述。 */
    public SealedBody writeError(RemoteErrorCode code, ExecutionEvidence evidence, int bodyLimit,
                                 ByteCapacity capacity, BooleanSupplier stop) throws CodecFailure {
        Operation op = operation(WRITE_ERROR, bodyLimit, stop);
        ErrorBody error;
        try {
            error = code.createBody(evidence);
        } catch (RuntimeException invalid) {
            throw op.failure(INTERNAL);
        }
        return write(op, capacity, (component, out) -> {
            op.checkTextLength(error.categoryId().length());
            op.checkTextLength(error.description().length());
            component.writeError(error, out, op);
            if (op.limits().maxValues() - op.remainingValues() != 3) throw op.failure(INTERNAL);
        });
    }

    public ErrorBody readError(byte[] bytes, int offset, int length, int bodyLimit,
                               BooleanSupplier stop) throws CodecFailure {
        Operation op = operation(READ_ERROR, bodyLimit, stop);
        return read(op, bytes, offset, length, (component, in) -> {
            ErrorBody error = component.readError(in, op);
            if (error == null) throw op.failure(INTERNAL);
            if (op.limits().maxValues() - op.remainingValues() != 3) throw op.failure(INTERNAL);
            op.checkTextLength(error.categoryId().length());
            op.checkTextLength(error.description().length());
            return error;
        });
    }

    private static void checkArguments(MethodPlan plan, Object[] values, Operation op,
                                       boolean restored) throws CodecFailure {
        op.checkpoint();
        if (values == null || values.length != plan.arguments().size()) {
            throw op.failure(restored ? INTERNAL : SHAPE);
        }
        if (values.length > op.limits().maxItems() || values.length >= op.limits().maxValues()) {
            throw op.failure(LIMIT);
        }
        for (int i = 0; i < values.length; i++) {
            op.pushPath(Operation.PathKind.ARGUMENT, i);
            try {
                checkRoot(plan.arguments().get(i), values[i], op, restored);
            } finally {
                op.popPath();
            }
        }
    }

    private static void checkRoot(TypeShape shape, Object value, Operation op,
                                  boolean restored) throws CodecFailure {
        op.checkpoint();
        Class<?> raw = ValueTypes.erasure(shape);
        if (raw == null) throw op.failure(INTERNAL);
        if (raw == void.class) throw op.failure(SHAPE);
        boolean valid;
        if (value == null) {
            valid = !raw.isPrimitive();
        } else if (raw.isPrimitive()) {
            valid = MethodType.methodType(raw).wrap().returnType() == value.getClass();
        } else {
            var kind = ValueTypes.preparedKind(shape, raw);
            valid = restored ? ValueTypes.recoveryClass(raw).isInstance(value)
                    : raw.isInstance(value);
            if (kind == ValueTypes.Kind.BEAN || restored && kind != ValueTypes.Kind.SCALAR) {
                valid = value.getClass() == (restored ? ValueTypes.recoveryClass(raw) : raw);
            }
        }
        if (!valid) throw op.failure(restored ? INTERNAL : TYPE);
    }

    @FunctionalInterface
    private interface WriteAction {
        void write(BodyCodec codec, OutputStream out) throws CodecFailure;
    }

    @FunctionalInterface
    private interface ReadAction<T> {
        T read(BodyCodec codec, InputStream in) throws CodecFailure;
    }

    private SealedBody write(Operation op, ByteCapacity capacity, WriteAction action) throws CodecFailure {
        BodyCodec component = acquire(op);
        SealedBody body = null;
        try {
            body = BoundedSink.encode(op, capacity, out -> {
                try {
                    action.write(component, out);
                } catch (CodecFailure failure) {
                    throw componentFailure(op, failure).safeCopy(failure);
                }
                checkRootCharged(op);
            });
            if (body.length() == 0) {
                try (var discarded = body) {
                    throw op.failure(INTERNAL);
                }
            }
            return body;
        } finally {
            try {
                release();
            } catch (Error fatal) {
                if (body != null) {
                    try { body.close(); } catch (CodecFailure cleanup) { fatal.addSuppressed(cleanup); }
                }
                throw fatal;
            }
        }
    }

    private <T> T read(Operation op, byte[] bytes, int offset, int length, ReadAction<T> action) throws CodecFailure {
        BodyCodec component = acquire(op);
        try (var input = new BoundedInput(op, bytes, offset, length)) {
            if (length == 0) throw op.failure(MALFORMED);
            T result = action.read(component, input.stream());
            if (input.remaining() != 0) throw op.failure(MALFORMED);
            checkRootCharged(op);
            op.checkComplete();
            return result;
        } catch (CodecFailure failure) {
            throw componentFailure(op, failure).safeCopy(failure);
        } catch (RuntimeException failure) {
            throw op.failure(INTERNAL).safeCopy(failure);
        } finally {
            release();
        }
    }

    private static void checkRootCharged(Operation op) throws CodecFailure {
        if (op.remainingValues() == op.limits().maxValues()) throw op.failure(INTERNAL);
    }

    private static CodecFailure componentFailure(Operation op, CodecFailure failure) {
        return op.failure(failure.direction() == op.direction() ? failure.reason() : INTERNAL);
    }

    private BodyCodec acquire(Operation op) throws CodecFailure {
        op.checkpoint();
        synchronized (this) {
            if (closing) throw op.failure(STOPPED);
            if (active == Integer.MAX_VALUE) throw op.failure(RESOURCE);
            active++;
            return codec;
        }
    }

    private void release() {
        BodyCodec release;
        synchronized (this) {
            active--;
            release = detachIfIdle();
        }
        releaseComponent(release);
    }

    /** 请求关闭/解除关系。实际组件关闭可能阻塞，角色须安排在其控制边界之外。 */
    @Override
    public void close() {
        BodyCodec release;
        synchronized (this) {
            closing = true;
            release = detachIfIdle();
        }
        releaseComponent(release);
    }

    private BodyCodec detachIfIdle() {
        if (!closing || active != 0 || codec == null) return null;
        BodyCodec detached = codec;
        codec = null;
        if (!owned) return null;
        releasing = true;
        return detached;
    }

    private void releaseComponent(BodyCodec detached) {
        if (detached == null) return;
        boolean success = false;
        try {
            detached.close();
            success = true;
        } catch (Exception failure) {
            restoreInterrupt(failure);
        } finally {
            synchronized (this) {
                releasing = false;
                if (!success) {
                    failedRelease = detached;
                    closeFailure = Failure.local(RpcErrorCode.INTERNAL, FailureStage.LIFECYCLE);
                }
            }
        }
    }

    /** 仅组件关系的当前责任，角色关闭报告由实际拥有者在其期限内固定。 */
    public synchronized CleanupReport cleanupSnapshot() {
        long remaining = (long) active + (codec != null || releasing || failedRelease != null ? 1 : 0);
        return new CleanupReport(remaining, 0);
    }

    public synchronized Optional<Failure> closeFailure() {
        return Optional.ofNullable(closeFailure);
    }
}
