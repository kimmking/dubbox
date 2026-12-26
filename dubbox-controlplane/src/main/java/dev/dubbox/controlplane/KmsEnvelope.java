package dev.dubbox.controlplane;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 密钥分发：KMS/HSM 信封加密参考实现（主题 16 残余）。
 *
 * <p>生产上数据面只接收 {@code kid → 密钥} 映射（{@code H2Server.budgetKeys}），控制面负责生成、
 * 轮换、吊销；密钥在磁盘/传输中必须以「主密钥对每个 kid 密钥分别 AES-256-GCM 封装」的形式保存，
 * 主密钥由外部 KMS/HSM 注入（本参考实现用 32 字节文件主密钥模拟，接口与 KMS 解封等价）。</p>
 *
 * <p>封装格式（每行一条）：{@code kid=<kid>;created=<epoch>;active=<0|1>;iv=<b64>;ct=<b64>}，
 * 其中 {@code ct} 为 AES-256-GCM 密文（含认证标签），AAD 绑定 kid（防止 kid 与密文互换）。</p>
 */
public final class KmsEnvelope {
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RND = new SecureRandom();

    private final SecretKey master;

    /** @param masterKey 32 字节主密钥（由 KMS 注入/派生） */
    public KmsEnvelope(byte[] masterKey) {
        if (masterKey == null || masterKey.length != 32) {
            throw new IllegalArgumentException("master key must be 32 bytes (AES-256)");
        }
        this.master = new SecretKeySpec(masterKey, "AES");
    }

    public static KmsEnvelope fromFile(Path masterKeyFile) throws IOException {
        String hex = Files.readString(masterKeyFile, StandardCharsets.UTF_8).trim();
        return new KmsEnvelope(java.util.HexFormat.of().parseHex(hex));
    }

    /** 封装单个 kid 密钥 → {@code iv:ct}（base64）。 */
    public String wrap(String kid, byte[] key) {
        if (kid == null || kid.isEmpty()) throw new IllegalArgumentException("kid required");
        if (key == null || key.length < KeyRing.MIN_KEY_BYTES) {
            throw new IllegalArgumentException("key must be >= " + KeyRing.MIN_KEY_BYTES + " bytes");
        }
        try {
            byte[] iv = new byte[IV_BYTES];
            RND.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, master, new GCMParameterSpec(TAG_BITS, iv));
            c.updateAAD(kid.getBytes(StandardCharsets.UTF_8));
            byte[] ct = c.doFinal(key);
            return Base64.getEncoder().encodeToString(iv) + ':' + Base64.getEncoder().encodeToString(ct);
        } catch (Exception e) {
            throw new IllegalStateException("wrap failed: " + e.getMessage(), e);
        }
    }

    /** 解封；kid 与 AAD 不匹配或密文被改则抛 {@code SecurityException}（fail-closed）。 */
    public byte[] unwrap(String kid, String wrapped) {
        if (wrapped == null || wrapped.indexOf(':') < 0) throw new SecurityException("malformed wrapped key");
        String[] p = wrapped.split(":", 2);
        try {
            byte[] iv = Base64.getDecoder().decode(p[0]);
            byte[] ct = Base64.getDecoder().decode(p[1]);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, master, new GCMParameterSpec(TAG_BITS, iv));
            c.updateAAD(kid.getBytes(StandardCharsets.UTF_8));
            return c.doFinal(ct);
        } catch (SecurityException e) {
            throw e;
        } catch (Exception e) {
            throw new SecurityException("unwrap failed (bad key or tampered ciphertext): " + e.getMessage(), e);
        }
    }

    /** 把密钥环整体封装写入文件（不出现明文密钥）；权限 0600。 */
    public void save(KeyRing ring, Path path) throws IOException {
        StringBuilder b = new StringBuilder();
        b.append("active=").append(ring.activeKid() == null ? "" : ring.activeKid()).append('\n');
        for (KeyRing.Entry e : ring.entries()) {
            b.append("kid.").append(e.kid()).append(".wrapped=").append(wrap(e.kid(), e.key())).append('\n');
            b.append("kid.").append(e.kid()).append(".created=").append(e.createdAtSec()).append('\n');
            if (e.active()) b.append("kid.").append(e.kid()).append(".active=1\n");
        }
        Path parent = path.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        if (!Files.exists(path)) {
            Files.createFile(path);
            try {
                Files.setPosixFilePermissions(path,
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) { }
        }
        Files.writeString(path, b.toString(), StandardCharsets.UTF_8);
    }

    /** 从封装文件恢复密钥环（主密钥不匹配 → 解封失败抛 SecurityException）。 */
    public KeyRing load(Path path) throws IOException {
        KeyRing ring = new KeyRing();
        if (!Files.exists(path)) return ring;
        Map<String, String> wrapped = new LinkedHashMap<>();
        Map<String, Long> created = new LinkedHashMap<>();
        Map<String, Boolean> activeFlags = new LinkedHashMap<>();
        String active = null;
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            if (line.isBlank()) continue;
            int i = line.indexOf('=');
            if (i <= 0) continue;
            String k = line.substring(0, i), v = line.substring(i + 1);
            if ("active".equals(k)) {
                active = v.isBlank() ? null : v;
            } else if (k.startsWith("kid.") && k.endsWith(".wrapped")) {
                wrapped.put(k.substring(4, k.length() - 8), v);
            } else if (k.startsWith("kid.") && k.endsWith(".created")) {
                created.put(k.substring(4, k.length() - 8), Long.parseLong(v));
            } else if (k.startsWith("kid.") && k.endsWith(".active")) {
                activeFlags.put(k.substring(4, k.length() - 7), "1".equals(v));
            }
        }
        for (Map.Entry<String, String> e : wrapped.entrySet()) {
            String kid = e.getKey();
            byte[] key = unwrap(kid, e.getValue());
            boolean act = activeFlags.getOrDefault(kid, false) || kid.equals(active);
            // 直接用 add + 内部激活位：通过 add 后按需 activate（active 以文件为准）
            ring.add(kid, key);
            if (act) ring.activate(kid);
        }
        if (active != null && ring.contains(active)) ring.activate(active);
        return ring;
    }
}
