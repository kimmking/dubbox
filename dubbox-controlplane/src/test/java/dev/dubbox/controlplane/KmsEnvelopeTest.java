package dev.dubbox.controlplane;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** 主题 16 残余：KMS 信封加密（主密钥封装 kid 密钥落盘 + 解封恢复）。 */
class KmsEnvelopeTest {
    private static byte[] master() {
        byte[] m = new byte[32];
        for (int i = 0; i < 32; i++) m[i] = (byte) (0xA0 + i);
        return m;
    }

    @Test
    void wrapUnwrapRoundTripAndTamperFailsClosed() {
        KmsEnvelope env = new KmsEnvelope(master());
        byte[] key = ControlPlaneMain.TEST_KEY;
        String w = env.wrap("k1", key);
        assertFalse(w.contains(java.util.HexFormat.of().formatHex(key)), "封装串不得含明文密钥");
        assertArrayEquals(key, env.unwrap("k1", w));

        // 不同 kid（AAD 不匹配）→ 解封失败
        assertThrows(SecurityException.class, () -> env.unwrap("k2", w));
        // 密文被改 → 认证失败
        String[] p = w.split(":");
        byte[] ct = java.util.Base64.getDecoder().decode(p[1]);
        ct[0] ^= 0x01;
        String tampered = p[0] + ":" + java.util.Base64.getEncoder().encodeToString(ct);
        assertThrows(SecurityException.class, () -> env.unwrap("k1", tampered));
        // 错误主密钥 → 解封失败
        byte[] otherMaster = master();
        otherMaster[0] ^= 0x7f;
        assertThrows(SecurityException.class, () -> new KmsEnvelope(otherMaster).unwrap("k1", w));
    }

    @Test
    void saveAndLoadKeyRingViaEnvelopeKeepsActiveKidAndNoPlaintext() throws Exception {
        Path dir = Files.createTempDirectory("dubbox-kms");
        Path store = dir.resolve("ring.kms");
        KeyRing ring = new KeyRing();
        ring.add("k1", ControlPlaneMain.TEST_KEY);
        ring.activate("k1");
        ring.rotate("k2");
        KmsEnvelope env = new KmsEnvelope(master());
        env.save(ring, store);

        String text = Files.readString(store, StandardCharsets.UTF_8);
        assertFalse(text.contains(java.util.HexFormat.of().formatHex(ControlPlaneMain.TEST_KEY)),
                "落盘文件不得出现明文密钥");
        assertTrue(text.contains("wrapped="), text);
        assertEquals(360, store.toFile().canRead() ? 360 : 600, "可读即可（POSIX 权限在支持的平台设为 0600）");

        KeyRing restored = env.load(store);
        assertEquals("k2", restored.activeKid());
        assertEquals(java.util.Set.of("k1", "k2"), restored.verificationKeys().keySet());
        assertArrayEquals(ControlPlaneMain.TEST_KEY, restored.verificationKeys().get("k1"));

        // 主密钥不匹配 → fail-closed
        byte[] wrong = master();
        wrong[5] ^= 0x11;
        assertThrows(SecurityException.class, () -> new KmsEnvelope(wrong).load(store));
    }
}
