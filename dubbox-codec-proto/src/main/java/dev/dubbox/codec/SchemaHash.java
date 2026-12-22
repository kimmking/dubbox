package dev.dubbox.codec;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/** schema-hash：服务 descriptor 字节的 SHA-256 小写 hex（spec/dubbox-1.md §3）。 */
public final class SchemaHash {
    private SchemaHash() {}

    public static String of(byte[] descriptorBytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(descriptorBytes));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String ofText(String descriptorText) {
        return of(descriptorText.getBytes(StandardCharsets.UTF_8));
    }
}
