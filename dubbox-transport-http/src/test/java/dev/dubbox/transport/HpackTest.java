package dev.dubbox.transport;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** F6（RFC 9113 §6.5.2 / §8.2）HPACK 动态表上限协商与请求头全量合法性回归。 */
class HpackTest {
    private static Map<String, String> validHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put(":method", "POST");
        h.put(":scheme", "http");
        h.put(":authority", "127.0.0.1");
        h.put(":path", "/Echo/Echo");
        h.put("content-type", "application/grpc");
        h.put("dubbox-version", "1");
        return h;
    }

    @Test
    void dynamicTableSizeUpdateHonorsAdvertisedMax() {
        Hpack h = new Hpack(4096);
        assertDoesNotThrow(() -> h.setMaxSize(0), "缩到 0 应合法（禁用动态表）");
        assertDoesNotThrow(() -> h.setMaxSize(2048), "在宣告上限内恢复应合法");
        assertDoesNotThrow(() -> h.setMaxSize(4096), "恢复到宣告上限应合法");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> h.setMaxSize(8192));
        assertTrue(e.getMessage().contains("SETTINGS_HEADER_TABLE_SIZE"));
        assertEquals(4096, h.maxSizeForTest(), "越界更新不得改变上限");
    }

    @Test
    void dynamicTableSizeUpdateInstructionOverAdvertisedMaxRejected() {
        Hpack h = new Hpack(0);
        // RFC 7541 §4.2：0x3F 0xE1 0x3F = 动态表大小更新 8192
        byte[] block = new byte[]{(byte) 0x3F, (byte) 0xE1, 0x3F};
        assertThrows(IllegalArgumentException.class, () -> h.decode(block, 0, block.length));
    }

    @Test
    void dynamicTableDisabledEvictsIndexedEntries() {
        Hpack h = new Hpack(0);
        byte[] block = new byte[]{0x40, 0x04, 'x', 'a', 'b', 'c', 0x01, 'v'};
        Map<String, String> out = h.decode(block, 0, block.length);
        assertEquals("v", out.get("xabc"));
        assertEquals(0, h.dynamicSizeForTest());
    }

    @Test
    void validateRequestHeadersAcceptsValidAndRejectsIllegal() {
        assertDoesNotThrow(() -> Hpack.validateRequestHeaders(validHeaders()));

        String[][] bad = {
                {"uppercase name", "DUBBOX-VERSION", "1"},
                {"invalid token", "bad name", "1"},
                {"empty name", "", "1"},
                {"connection", "connection", "keep-alive"},
                {"keep-alive", "keep-alive", "timeout=5"},
                {"proxy-connection", "proxy-connection", "keep-alive"},
                {"transfer-encoding", "transfer-encoding", "chunked"},
                {"upgrade", "upgrade", "h2c"},
                {"te non-trailers", "te", "gzip"},
                {"CR in value", "x-bad", "a\rb"},
                {"LF in value", "x-bad", "a\nb"},
                {"NUL in value", "x-bad", "a\0b"},
                {"unknown pseudo", ":status", "200"},
                {"custom pseudo", ":dubbox", "1"},
        };
        for (String[] t : bad) {
            Map<String, String> h = validHeaders();
            h.put(t[1], t[2]);
            assertThrows(IllegalArgumentException.class,
                    () -> Hpack.validateRequestHeaders(h), "expected reject: " + t[0]);
        }
        // 伪头出现在普通头之后 → PROTOCOL_ERROR
        Map<String, String> latePseudo = new LinkedHashMap<>();
        latePseudo.put(":method", "POST");
        latePseudo.put("content-type", "application/grpc");
        latePseudo.put(":path", "/Echo/Echo");
        assertThrows(IllegalArgumentException.class, () -> Hpack.validateRequestHeaders(latePseudo));
        // 缺少必需伪头 → PROTOCOL_ERROR
        Map<String, String> missing = validHeaders();
        missing.remove(":authority");
        assertThrows(IllegalArgumentException.class, () -> Hpack.validateRequestHeaders(missing));
        // te: trailers 合法
        Map<String, String> te = validHeaders();
        te.put("te", "trailers");
        assertDoesNotThrow(() -> Hpack.validateRequestHeaders(te));
    }

    @Test
    void decodePreservesHeaderOrderForPseudoHeaderRule() {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        literal(b, ":method", "POST");
        literal(b, ":scheme", "http");
        literal(b, ":authority", "127.0.0.1");
        literal(b, ":path", "/Echo/Echo");
        byte[] block = b.toByteArray();
        Map<String, String> out = new Hpack().decode(block, 0, block.length);
        assertEquals(4, out.size());
        assertDoesNotThrow(() -> Hpack.validateRequestHeaders(out));
        // 顺序颠倒：普通头在伪头之前 → 拒绝
        java.io.ByteArrayOutputStream bad = new java.io.ByteArrayOutputStream();
        literal(bad, "content-type", "application/grpc");
        literal(bad, ":method", "POST");
        Map<String, String> reversed = new Hpack().decode(bad.toByteArray(), 0, bad.size());
        assertThrows(IllegalArgumentException.class, () -> Hpack.validateRequestHeaders(reversed));
    }

    private static void literal(java.io.ByteArrayOutputStream o, String name, String value) {
        byte[] n = name.getBytes(StandardCharsets.US_ASCII);
        byte[] v = value.getBytes(StandardCharsets.US_ASCII);
        o.write(0x00);
        o.write(n.length);
        o.write(n, 0, n.length);
        o.write(v.length);
        o.write(v, 0, v.length);
    }
}
