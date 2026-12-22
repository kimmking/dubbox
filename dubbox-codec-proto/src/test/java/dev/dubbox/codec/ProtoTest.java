package dev.dubbox.codec;

import static org.junit.jupiter.api.Assertions.*;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ProtoTest {
    @Test void roundTripMatchesE2GoldenMessage() {
        // E2 黄金消息：field1(seq=1) + field2(64 字节 payload)
        byte[] msg = new Proto.Writer()
                .varint(1, 1)
                .bytes(2, new byte[64])
                .toBytes();
        byte[] expected = new byte[68];
        expected[0] = 0x08; expected[1] = 0x01; expected[2] = 0x12; expected[3] = 0x40;
        assertArrayEquals(expected, msg);
        Map<Integer, java.util.List<Object>> parsed = Proto.parse(msg);
        assertEquals(1L, parsed.get(1).get(0));
        assertEquals(64, ((byte[]) parsed.get(2).get(0)).length);
    }

    @Test void varintMultiByte() {
        byte[] msg = new Proto.Writer().varint(1, 300).toBytes();
        assertArrayEquals(new byte[]{(byte) 0x08, (byte) 0xAC, 0x02}, msg);
        assertEquals(300L, Proto.parse(msg).get(1).get(0));
    }

    @Test void stringField() {
        byte[] msg = new Proto.Writer().string(2, "hello").toBytes();
        assertEquals("hello", new String((byte[]) Proto.parse(msg).get(2).get(0), java.nio.charset.StandardCharsets.UTF_8));
    }
}
