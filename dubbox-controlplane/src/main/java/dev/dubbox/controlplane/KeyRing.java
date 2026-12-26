package dev.dubbox.controlplane;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 预算令牌签名密钥环（spec 0.7 §5.1 密钥轮换）：
 * <ul>
 *   <li>每个 {@code kid} 随机 ≥32 字节（{@link #MIN_KEY_BYTES}）；</li>
 *   <li>{@link #rotate} 生成新 kid 并切换为签发用密钥，旧 kid 默认仍保留在验签集合中
 *       （支持 {@link #RETENTION_SECONDS} 重叠窗口，数据面可并存多 kid）；</li>
 *   <li>{@link #retire} 显式移除；移除后携带该 kid 的令牌在数据面回落为
 *       {@code DUBBOX_BUDGET_INVALID / cause=unknown_kid}（fail-closed）。</li>
 * </ul>
 * 持久化为简单 properties（无第三方依赖），权限 0600；生产密钥由密钥管理系统下发，本类仅参考实现。
 */
public final class KeyRing {
    public static final int MIN_KEY_BYTES = 32;
    /** 重叠保留窗口（秒）：轮换后旧 kid 继续验签的最短保留时长（规范建议 ≥24h）。 */
    public static final long RETENTION_SECONDS = 24L * 3600L;

    public record Entry(String kid, byte[] key, long createdAtSec, boolean active) {}

    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final SecureRandom rnd = new SecureRandom();
    private String activeKid;

    /** 生成 32 字节随机密钥的新 kid 并设为签发用；不落盘。 */
    public synchronized Entry rotate(String kid) {
        validateKid(kid);
        if (entries.containsKey(kid)) {
            throw new IllegalArgumentException("kid already exists: " + kid);
        }
        byte[] k = new byte[MIN_KEY_BYTES];
        rnd.nextBytes(k);
        Entry e = new Entry(kid, k, System.currentTimeMillis() / 1000L, true);
        for (String kk : new ArrayList<>(entries.keySet())) {
            Entry old = entries.get(kk);
            entries.put(kk, new Entry(kk, old.key(), old.createdAtSec(), false));
        }
        entries.put(kid, e);
        activeKid = kid;
        return e;
    }

    /** 导入既有 kid（用于从外部 KMS 注入或测试固定向量）；已存在则拒绝。 */
    public synchronized Entry add(String kid, byte[] key) {
        validateKid(kid);
        if (key == null || key.length < MIN_KEY_BYTES) {
            throw new IllegalArgumentException("key must be >= " + MIN_KEY_BYTES + " bytes");
        }
        if (entries.containsKey(kid)) throw new IllegalArgumentException("kid already exists: " + kid);
        Entry e = new Entry(kid, key.clone(), System.currentTimeMillis() / 1000L, false);
        entries.put(kid, e);
        return e;
    }

    /** 设为当前签发用 kid（必须已存在）。 */
    public synchronized void activate(String kid) {
        if (!entries.containsKey(kid)) throw new IllegalArgumentException("unknown kid: " + kid);
        activeKid = kid;
        for (String kk : new ArrayList<>(entries.keySet())) {
            Entry old = entries.get(kk);
            entries.put(kk, new Entry(kk, old.key(), old.createdAtSec(), kk.equals(kid)));
        }
    }

    /** 显式吊销：从验签集合移除（之后该 kid 一律 unknown_kid）。 */
    public synchronized boolean retire(String kid) {
        Entry removed = entries.remove(kid);
        if (kid.equals(activeKid)) activeKid = null;
        return removed != null;
    }

    public synchronized String activeKid() { return activeKid; }

    /** 当前签发用密钥；无 active kid 返回 null（调用方必须 fail-closed）。 */
    public synchronized byte[] activeKey() {
        Entry e = activeKid == null ? null : entries.get(activeKid);
        return e == null ? null : e.key();
    }

    /** 数据面验签集合（全部在场 kid，含旧 kid 重叠窗口内）。 */
    public synchronized Map<String, byte[]> verificationKeys() {
        Map<String, byte[]> m = new LinkedHashMap<>();
        for (Entry e : entries.values()) m.put(e.kid(), e.key().clone());
        return Collections.unmodifiableMap(m);
    }

    public synchronized List<Entry> entries() {
        return new ArrayList<>(entries.values());
    }

    public synchronized boolean contains(String kid) { return entries.containsKey(kid); }

    /** 写入 properties 文件（active kid + 每 kid 的 hex 密钥/创建时间），权限 0600。 */
    public synchronized void save(Path path) throws IOException {
        StringBuilder b = new StringBuilder();
        b.append("active=").append(activeKid == null ? "" : activeKid).append('\n');
        for (Entry e : entries.values()) {
            b.append("kid.").append(e.kid()).append(".key=").append(HexFormat.of().formatHex(e.key())).append('\n');
            b.append("kid.").append(e.kid()).append(".created=").append(e.createdAtSec()).append('\n');
        }
        Path parent = path.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        boolean exists = Files.exists(path);
        if (!exists) {
            Files.createFile(path);
            try {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) { }
        }
        Files.writeString(path, b.toString(), StandardCharsets.UTF_8);
    }

    /** 从 properties 文件恢复（缺文件返回空环）。仅支持本类 save 写出的格式。 */
    public static KeyRing load(Path path) throws IOException {
        KeyRing ring = new KeyRing();
        if (!Files.exists(path)) return ring;
        Map<String, byte[]> keys = new LinkedHashMap<>();
        Map<String, Long> created = new LinkedHashMap<>();
        String active = null;
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            int i = line.indexOf('=');
            if (i <= 0) continue;
            String name = line.substring(0, i);
            String val = line.substring(i + 1);
            if (name.equals("active")) {
                active = val.isBlank() ? null : val;
            } else if (name.startsWith("kid.") && name.endsWith(".key")) {
                String kid = name.substring(4, name.length() - 4);
                keys.put(kid, HexFormat.of().parseHex(val));
            } else if (name.startsWith("kid.") && name.endsWith(".created")) {
                String kid = name.substring(4, name.length() - 8);
                created.put(kid, Long.parseLong(val));
            }
        }
        for (Map.Entry<String, byte[]> e : keys.entrySet()) {
            String kid = e.getKey();
            ring.entries.put(kid, new Entry(kid, e.getValue(), created.getOrDefault(kid, 0L), kid.equals(active)));
        }
        ring.activeKid = active;
        return ring;
    }

    private static void validateKid(String kid) {
        if (kid == null || kid.isEmpty() || kid.length() > 32 || !kid.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("kid must match [A-Za-z0-9._-]{1,32}: " + kid);
        }
    }
}
