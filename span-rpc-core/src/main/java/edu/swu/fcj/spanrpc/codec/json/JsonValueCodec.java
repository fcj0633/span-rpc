package edu.swu.fcj.spanrpc.codec.json;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.core.util.BufferRecycler;
import com.fasterxml.jackson.core.util.JsonRecyclerPools;
import com.fasterxml.jackson.core.util.RecyclerPool;
import edu.swu.fcj.spanrpc.codec.*;
import edu.swu.fcj.spanrpc.model.TypeShape;
import edu.swu.fcj.spanrpc.error.ErrorBody;
import edu.swu.fcj.spanrpc.error.RemoteErrorCode;

import java.io.*;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;
import static edu.swu.fcj.spanrpc.codec.Operation.Direction.*;

/** 默认 JSON 适配器。工厂可并行共享，流和 Operation 由核心单次借用。 */
public final class JsonValueCodec implements BodyCodec {
    private final StructureLimits limits;
    private final JsonFactory factory;

    public JsonValueCodec(StructureLimits limits) {
        this(limits, JsonRecyclerPools.nonRecyclingPool());
    }

    // 包内观测入口，仅用于验证实际生产路径的 recycler 归还及暂存。
    JsonValueCodec(StructureLimits limits, RecyclerPool<BufferRecycler> pool) {
        this.limits = Objects.requireNonNull(limits);
        if (limits.maxDepth() > 64) throw new IllegalArgumentException("Unsupported local recursion depth");
        factory = JsonFactory.builder()
                .disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES)
                .disable(JsonFactory.Feature.INTERN_FIELD_NAMES)
                .disable(JsonFactory.Feature.CHARSET_DETECTION)
                .disable(StreamReadFeature.AUTO_CLOSE_SOURCE)
                .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
                .disable(StreamWriteFeature.AUTO_CLOSE_TARGET)
                .disable(StreamWriteFeature.AUTO_CLOSE_CONTENT)
                // 内存载体由核心管理；关闭时的第二次底层 flush 可能跳过库缓冲归还。
                .disable(StreamWriteFeature.FLUSH_PASSED_TO_STREAM)
                .recyclerPool(pool)
                .streamReadConstraints(StreamReadConstraints.builder()
                        .maxNestingDepth(Math.max(1, limits.maxDepth()))
                        .maxNameLength(Math.max(1, limits.maxChars()))
                        .maxStringLength(Math.max(1, limits.maxChars()))
                        .maxNumberLength(Math.max(1, limits.maxNumberChars())).build())
                .streamWriteConstraints(StreamWriteConstraints.builder()
                        .maxNestingDepth(Math.max(1, limits.maxDepth())).build())
                .errorReportConfiguration(ErrorReportConfiguration.builder()
                        .maxErrorTokenLength(64).maxRawContentLength(0).build())
                .build();
    }

    @Override
    public void writeArguments(MethodPlan plan, Object[] arguments, OutputStream output, Operation op) throws CodecFailure {
        validate(plan, op, WRITE_ARGUMENTS);
        write(output, op, generator -> new JsonValueWriter(generator, plan.beans(), op)
                .arguments(plan.arguments(), arguments));
    }

    @Override
    public Object[] readArguments(MethodPlan plan, InputStream input, Operation op) throws CodecFailure {
        validate(plan, op, READ_ARGUMENTS);
        return read(input, op, parser -> new JsonValueReader(parser, plan.beans(), op).arguments(plan.arguments()));
    }

    @Override
    public void writeValue(MethodPlan plan, Object value, OutputStream output, Operation op) throws CodecFailure {
        validate(plan, op, WRITE_VALUE);
        require(!plan.result().equals(new TypeShape.Named(void.class)), op, SHAPE);
        write(output, op, generator -> new JsonValueWriter(generator, plan.beans(), op).value(plan.result(), value));
    }

    @Override
    public Object readValue(MethodPlan plan, InputStream input, Operation op) throws CodecFailure {
        validate(plan, op, READ_VALUE);
        require(!plan.result().equals(new TypeShape.Named(void.class)), op, SHAPE);
        return read(input, op, parser -> new JsonValueReader(parser, plan.beans(), op).value(plan.result()));
    }

    @Override
    public void initialize(StructureLimits configured) {
        if (!limits.equals(configured)) throw new IllegalArgumentException("Codec limits mismatch");
    }

    @Override
    public void writeError(ErrorBody error, OutputStream output, Operation op) throws CodecFailure {
        validate(op, WRITE_ERROR);
        require(RemoteErrorCode.isFixedBody(error), op, INTERNAL);
        write(output, op, generator -> {
            op.chargeValues(1);
            op.enterContainer();
            try {
                checkCount(2, op);
                generator.writeStartArray();
                writeErrorField(generator, error.categoryId(), op);
                writeErrorField(generator, error.description(), op);
                generator.writeEndArray();
            } finally {
                op.leaveContainer();
            }
        });
    }

    private static void writeErrorField(JsonGenerator generator, String field, Operation op) throws IOException {
        op.chargeValues(1);
        op.checkTextLength(field.length());
        generator.writeString(field);
    }

    @Override
    public ErrorBody readError(InputStream input, Operation op) throws CodecFailure {
        validate(op, READ_ERROR);
        return read(input, op, parser -> {
            op.chargeValues(1);
            require(parser.currentToken() == JsonToken.START_ARRAY, op, SHAPE);
            op.enterContainer();
            try {
                checkCount(2, op);
                String category = readErrorField(parser, ErrorBody.MAX_CATEGORY_LENGTH, op);
                String description = readErrorField(parser, ErrorBody.MAX_DESCRIPTION_LENGTH, op);
                require(next(parser, op) == JsonToken.END_ARRAY, op, SHAPE);
                try {
                    return new ErrorBody(category, description);
                } catch (IllegalArgumentException invalid) {
                    throw op.failure(SHAPE);
                }
            } finally {
                op.leaveContainer();
            }
        });
    }

    private static String readErrorField(JsonParser parser, int limit, Operation op) throws IOException {
        op.chargeValues(1);
        require(next(parser, op) == JsonToken.VALUE_STRING, op, SHAPE);
        int length = parser.getTextLength();
        op.checkTextLength(length);
        require(length <= limit, op, LIMIT);
        return parser.getText();
    }

    private void validate(MethodPlan plan, Operation op, Operation.Direction direction) throws CodecFailure {
        validate(op, direction);
        require(plan != null, op, INTERNAL);
    }

    private void validate(Operation op, Operation.Direction direction) throws CodecFailure {
        op.checkpoint();
        require(limits.equals(op.limits()) && op.direction() == direction, op, INTERNAL);
    }

    @FunctionalInterface
    private interface WriteAction { void write(JsonGenerator generator) throws IOException; }

    @FunctionalInterface
    private interface ReadAction<T> { T read(JsonParser parser) throws IOException; }

    private void write(OutputStream output, Operation op, WriteAction action) throws CodecFailure {
        try {
            try (JsonGenerator generator = factory.createGenerator(output, JsonEncoding.UTF8)) {
                action.write(generator);
                op.checkComplete();
            }
            op.checkComplete();
        } catch (IOException | RuntimeException failure) {
            throw mapped(op, failure).safeCopy(failure);
        }
    }

    private <T> T read(InputStream input, Operation op, ReadAction<T> action) throws CodecFailure {
        try {
            // Reader 自身关闭，底层流由核心的载体所有者关闭。
            var borrowed = new FilterInputStream(input) {
                @Override public void close() {}
            };
            var decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
            T result;
            try (var reader = new PushbackReader(new InputStreamReader(borrowed, decoder), 1)) {
                op.checkpoint();
                int first = reader.read();
                require(first != '\uFEFF', op, MALFORMED);
                if (first != -1) reader.unread(first);
                try (JsonParser parser = factory.createParser(reader)) {
                    require(next(parser, op) != null, op, MALFORMED);
                    result = action.read(parser);
                    require(next(parser, op) == null, op, MALFORMED);
                    op.checkComplete();
                }
            }
            op.checkComplete();
            return result;
        } catch (IOException | RuntimeException failure) {
            throw mapped(op, failure).safeCopy(failure);
        }
    }

    static void require(boolean condition, Operation op, CodecFailure.Reason reason) throws CodecFailure {
        if (!condition) throw op.failure(reason);
    }

    static JsonToken next(JsonParser parser, Operation op) throws IOException {
        op.checkpoint();
        try {
            JsonToken token = parser.nextToken();
            op.checkpoint();
            return token;
        } catch (IOException failure) {
            throw mapped(op, failure);
        }
    }

    static CodecFailure mapped(Operation op, Exception failure) {
        if (failure instanceof CodecFailure known) return op.failure(known.reason());
        if (failure instanceof StreamConstraintsException) return op.failure(LIMIT);
        if (failure instanceof CharacterCodingException || failure instanceof JsonParseException) {
            return op.failure(MALFORMED);
        }
        if (failure instanceof JsonProcessingException) return op.failure(INTERNAL);
        if (failure instanceof IOException) return op.failure(IO);
        return op.failure(INTERNAL);
    }

    static Class<?> raw(TypeShape shape, Operation op) throws CodecFailure {
        Class<?> raw = ValueTypes.erasure(shape);
        require(raw != null && raw != void.class, op, INTERNAL);
        return raw;
    }

    static void checkCount(int count, Operation op) throws CodecFailure {
        if (count > 0) op.checkItem(count - 1);
        op.checkChildren(count);
    }

    static BeanAccess bean(BeanIndex index, TypeShape shape, Class<?> raw, Operation op) throws CodecFailure {
        BeanAccess access = index.find(shape);
        require(access != null && access.beanClass() == raw, op, INTERNAL);
        return access;
    }
}
