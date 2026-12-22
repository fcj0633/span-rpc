package edu.swu.fcj.spanrpc.codec.json;

import com.fasterxml.jackson.core.*;
import edu.swu.fcj.spanrpc.codec.Operation;
import java.io.IOException;
import java.util.Base64;

import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;
import static edu.swu.fcj.spanrpc.codec.json.JsonValueCodec.require;

/** 严格 RFC4648 标准带填充表示，目标字节分配前核对逻辑长度和尾位。 */
final class JsonBinary {
    private JsonBinary() {}

    static void write(JsonGenerator generator, byte[] bytes, Operation op) throws IOException {
        int length = bytes.length;
        JsonValueCodec.checkCount(length, op);
        long encoded = encodedLength(length);
        require(encoded <= op.limits().maxChars(), op, LIMIT);
        op.chargeValues(length);
        generator.writeBinary(Base64Variants.MIME_NO_LINEFEEDS, bytes, 0, length);
    }

    static byte[] read(JsonParser parser, Operation op) throws IOException {
        require(parser.currentToken() == JsonToken.VALUE_STRING, op, SHAPE);
        int allowed = Math.min(op.limits().maxItems(), op.remainingValues());
        int chars = parser.getTextLength();
        op.checkTextLength(chars);
        require(chars <= encodedLength(allowed), op, LIMIT);
        require(chars % 4 == 0, op, MALFORMED);
        String text = parser.getText();
        if (chars == 0) return new byte[0];
        int padding = text.charAt(chars - 1) == '=' ? (text.charAt(chars - 2) == '=' ? 2 : 1) : 0;
        int data = chars - padding;
        for (int i = 0; i < data; i++) {
            if ((i & 1023) == 0) op.checkpoint();
            require(digit(text.charAt(i)) >= 0, op, MALFORMED);
        }
        int last = digit(text.charAt(data - 1));
        require(padding != 2 || (last & 15) == 0, op, MALFORMED);
        require(padding != 1 || (last & 3) == 0, op, MALFORMED);
        int length = (chars / 4) * 3 - padding;
        require(length <= allowed, op, LIMIT);
        op.chargeValues(length);
        try {
            byte[] result = Base64.getDecoder().decode(text);
            require(result.length == length, op, INTERNAL);
            op.checkpoint();
            return result;
        } catch (IllegalArgumentException invalid) {
            throw op.failure(MALFORMED);
        }
    }

    private static long encodedLength(int length) { return 4L * ((length + 2L) / 3L); }

    private static int digit(char c) {
        if (c >= 'A' && c <= 'Z') return c - 'A';
        if (c >= 'a' && c <= 'z') return c - 'a' + 26;
        if (c >= '0' && c <= '9') return c - '0' + 52;
        if (c == '+') return 62;
        if (c == '/') return 63;
        return -1;
    }
}
