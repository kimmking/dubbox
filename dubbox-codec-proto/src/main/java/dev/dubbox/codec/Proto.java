package dev.dubbox.codec;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 最小 Protobuf 线格式编解码（仅 JDK，无 protobuf-java 依赖）：
 * varint 字段（wire type 0）与长度前缀字节字段（wire type 2）。
 * 覆盖 unary 消息的 95% 场景；嵌套消息、packed 重复字段不在 0.1 范围。
 */
public final class Proto {
    private Proto() {}

    public static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        public Writer varint(int fieldNumber, long value) {
            writeTag(fieldNumber, 0);
            writeVarint(value);
            return this;
        }

        public Writer bytes(int fieldNumber, byte[] value) {
            writeTag(fieldNumber, 2);
            writeVarint(value.length);
            out.write(value, 0, value.length);
            return this;
        }

        public Writer string(int fieldNumber, String value) {
            return bytes(fieldNumber, value.getBytes(StandardCharsets.UTF_8));
        }

        private void writeTag(int fieldNumber, int wireType) {
            writeVarint(((long) fieldNumber << 3) | wireType);
        }

        private void writeVarint(long value) {
            while (true) {
                if ((value & ~0x7FL) == 0) {
                    out.write((int) value);
                    return;
                }
                out.write(((int) value & 0x7F) | 0x80);
                value >>>= 7;
            }
        }

        public byte[] toBytes() { return out.toByteArray(); }
    }

    /** 解析结果：fieldNumber → 值列表（Long 或 byte[]）。 */
    public static Map<Integer, List<Object>> parse(byte[] bytes) {
        Map<Integer, List<Object>> fields = new LinkedHashMap<>();
        int pos = 0;
        while (pos < bytes.length) {
            long tag = readVarint(bytes, pos);
            pos += varintLength(bytes, pos);
            int fieldNumber = (int) (tag >>> 3);
            int wireType = (int) (tag & 0x7);
            Object value;
            if (wireType == 0) {
                value = readVarint(bytes, pos);
                pos += varintLength(bytes, pos);
            } else if (wireType == 2) {
                int len = (int) readVarint(bytes, pos);
                pos += varintLength(bytes, pos);
                value = java.util.Arrays.copyOfRange(bytes, pos, pos + len);
                pos += len;
            } else {
                throw new IllegalArgumentException("unsupported wire type " + wireType);
            }
            fields.computeIfAbsent(fieldNumber, k -> new ArrayList<>()).add(value);
        }
        return fields;
    }

    private static long readVarint(byte[] bytes, int start) {
        long result = 0;
        int shift = 0;
        int pos = start;
        while (true) {
            int b = bytes[pos++] & 0xFF;
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return result;
            shift += 7;
        }
    }

    private static int varintLength(byte[] bytes, int start) {
        int pos = start;
        while ((bytes[pos++] & 0x80) != 0) {
            // skip continuation bytes
        }
        return pos - start;
    }
}
