package dev.dubbox.codec;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class SchemaHashTest {
    @Test void knownSha256() {
        // SHA-256("abc") 是公开已知值
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                SchemaHash.ofText("abc"));
    }

    @Test void stableAnd64Hex() {
        String h = SchemaHash.ofText("syntax = \"proto3\";");
        assertEquals(64, h.length());
        assertTrue(h.matches("[0-9a-f]{64}"));
    }
}
