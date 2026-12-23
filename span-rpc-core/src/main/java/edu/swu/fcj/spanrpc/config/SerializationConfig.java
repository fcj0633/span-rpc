package edu.swu.fcj.spanrpc.config;

import edu.swu.fcj.spanrpc.codec.PrepareLimits;
import edu.swu.fcj.spanrpc.codec.StructureLimits;
import java.util.Objects;

/** 公开实例配置的已验证结构范围，准备预算仍为固定设计约束。 */
public record SerializationConfig(StructureLimits structureLimits) {
    private static final PrepareLimits PREPARE_LIMITS = PrepareLimits.defaults();

    public SerializationConfig {
        Objects.requireNonNull(structureLimits, "serialization.structureLimits");
        validateRange(structureLimits.maxDepth(), 1, 64, "serialization.maxDepth");
        validateRange(structureLimits.maxItems(), 2, 4096, "serialization.maxItems");
        validateRange(structureLimits.maxValues(), 3, 16_384, "serialization.maxValues");
        validateRange(structureLimits.maxChars(), 64, 65_536, "serialization.maxChars");
        validateRange(structureLimits.maxNumberChars(), 32, 32, "serialization.maxNumberChars");
    }

    public static SerializationConfig defaults() {
        return new SerializationConfig(StructureLimits.defaults());
    }

    public PrepareLimits prepareLimits() {
        return PREPARE_LIMITS;
    }

    private static void validateRange(int value, int min, int max, String field) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(field + " must be between " + min + " and " + max);
        }
    }
}
