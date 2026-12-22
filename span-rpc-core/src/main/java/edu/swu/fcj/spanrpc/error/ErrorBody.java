package edu.swu.fcj.spanrpc.error;

import java.util.Objects;

/** 中立错误体。描述仅用于有限的线表示，禁止直接作为本地诊断。 */
public record ErrorBody(String categoryId, String description) {
    public static final int MAX_CATEGORY_LENGTH = 64;
    public static final int MAX_DESCRIPTION_LENGTH = 256;

    public ErrorBody {
        validateCategory(categoryId);
        Objects.requireNonNull(description);
        if (description.length() > MAX_DESCRIPTION_LENGTH) {
            throw new IllegalArgumentException("Error description too long");
        }
    }

    static void validateCategory(String categoryId) {
        Objects.requireNonNull(categoryId);
        if (categoryId.isEmpty() || categoryId.length() > MAX_CATEGORY_LENGTH) {
            throw new IllegalArgumentException("Invalid error category length");
        }
        for (int i = 0; i < categoryId.length(); i++) {
            char ch = categoryId.charAt(i);
            if (!(ch >= 'A' && ch <= 'Z' || ch >= 'a' && ch <= 'z'
                    || ch >= '0' && ch <= '9' || ch == '_')) {
                throw new IllegalArgumentException("Invalid error category character");
            }
        }
    }

    @Override
    public String toString() {
        return "ErrorBody[categoryId=" + categoryId + "]";
    }
}
