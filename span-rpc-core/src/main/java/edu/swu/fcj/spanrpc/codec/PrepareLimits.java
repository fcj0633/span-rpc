package edu.swu.fcj.spanrpc.codec;

/** 单次可信目录的元数据准备限额。 */
public record PrepareLimits(int maxShapeDepth, int maxShapes, int maxProperties, long maxWork) {
    public PrepareLimits {
        if (maxShapeDepth < 1 || maxShapeDepth > 64 || maxShapes < 0 || maxProperties < 0 || maxWork < 0) {
            throw new IllegalArgumentException("Invalid preparation limits");
        }
    }

    public static PrepareLimits defaults() {
        return new PrepareLimits(64, 4096, 256, 65_536);
    }
}
