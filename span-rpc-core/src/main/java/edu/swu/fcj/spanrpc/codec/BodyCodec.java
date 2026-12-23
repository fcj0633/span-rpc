package edu.swu.fcj.spanrpc.codec;

import edu.swu.fcj.spanrpc.error.ErrorBody;
import java.io.InputStream;
import java.io.OutputStream;

/** 受信组件的共同值合同。流、计划和 Operation 仅在单次调用期间借用。 */
public interface BodyCodec extends AutoCloseable {
    /** 自有组件的初始化；失败后仍须允许 close 清理部分取得的资源。 */
    default void initialize(StructureLimits limits) throws Exception {}

    void writeArguments(MethodPlan plan, Object[] args, OutputStream out, Operation op) throws CodecFailure;
    Object[] readArguments(MethodPlan plan, InputStream in, Operation op) throws CodecFailure;
    void writeValue(MethodPlan plan, Object value, OutputStream out, Operation op) throws CodecFailure;
    Object readValue(MethodPlan plan, InputStream in, Operation op) throws CodecFailure;
    void writeError(ErrorBody error, OutputStream out, Operation op) throws CodecFailure;
    ErrorBody readError(InputStream in, Operation op) throws CodecFailure;

    @Override
    default void close() throws Exception {}
}
