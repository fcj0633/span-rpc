package edu.swu.fcj.spanrpc.codec;

/** 单次值转换的结构限额；准备阶段只使用 maxChars 核对静态属性名。 */
public record StructureLimits(int maxDepth, int maxItems, int maxValues, int maxChars, int maxNumberChars) {
    public StructureLimits {
        if (maxDepth < 0 || maxItems < 0 || maxValues < 0 || maxChars < 0 || maxNumberChars < 0) {
            throw new IllegalArgumentException("Invalid structure limits");
        }
    }

    public static StructureLimits defaults() {
        return new StructureLimits(32, 4096, 16_384, 65_536, 32);
    }
}
