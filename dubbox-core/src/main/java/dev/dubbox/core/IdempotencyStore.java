package dev.dubbox.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 幂等重放存储（spec 0.6 §6.1，GA-23 关闭）：
 * <ul>
 *   <li>键作用域由调用方拼成 {@code scopeKey}（规范建议 {@code principal|tenant|method|idempotency-key}）；</li>
 *   <li>payload 指纹 = SHA-256(原始请求体)；同键同指纹 → 重放首个成功结果（{@code replayed=true}，不再执行 work）；</li>
 *   <li>同键不同指纹 → {@code DUBBOX_IDEMPOTENCY_CONFLICT}（ALREADY_EXISTS 6 / 409，retryable=false）；</li>
 *   <li>并发同键 single-flight：后到者等待首请求结果；失败（work 抛异常）不缓存，允许同键重试；</li>
 *   <li>仅成功响应（返回字节）缓存，TTL 默认 24h；单实例进程内存储，跨副本共享存储属部署/控制面职责。</li>
 * </ul>
 */
public final class IdempotencyStore {
    /** 默认 TTL：24 小时（spec 0.6 §6.1）。 */
    public static final long DEFAULT_TTL_MS = 24L * 3600 * 1000;

    public record Result(byte[] body, boolean replayed) {}

    private static final class Entry {
        final byte[] fingerprint;
        boolean done;
        byte[] response;
        long expiresAt;
        Entry(byte[] fingerprint) { this.fingerprint = fingerprint; }
    }

    private final long ttlMs;
    private final int maxEntries;
    private final Map<String, Entry> entries = new HashMap<>();

    public IdempotencyStore() { this(DEFAULT_TTL_MS, 4096); }

    public IdempotencyStore(long ttlMs, int maxEntries) {
        if (ttlMs <= 0) throw new IllegalArgumentException("ttlMs must be > 0");
        if (maxEntries <= 0) throw new IllegalArgumentException("maxEntries must be > 0");
        this.ttlMs = ttlMs;
        this.maxEntries = maxEntries;
    }

    /**
     * 执行或重放。冲突抛 {@link DubboxException#idempotencyConflict}。
     * work 的抛出的运行时异常按失败不缓存处理并原样上抛。
     */
    public Result execute(String scopeKey, String method, String key, byte[] payload, Supplier<byte[]> work) {
        byte[] fp = fingerprint(payload);
        Entry mine;
        while (true) {
            synchronized (this) {
                long now = System.currentTimeMillis();
                Entry e = entries.get(scopeKey);
                if (e != null && e.done && e.expiresAt <= now) {
                    entries.remove(scopeKey);
                    e = null;
                }
                if (e == null) {
                    evictIfNeeded();
                    mine = new Entry(fp);
                    entries.put(scopeKey, mine);
                    break;
                }
                if (e.done) {
                    if (!MessageDigest.isEqual(e.fingerprint, fp)) {
                        throw DubboxException.idempotencyConflict(method, key);
                    }
                    return new Result(e.response.clone(), true);
                }
                try {
                    wait(50);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while awaiting in-flight idempotent call", ie);
                }
            }
        }
        try {
            byte[] resp = work.get();
            synchronized (this) {
                mine.response = resp.clone();
                mine.done = true;
                mine.expiresAt = System.currentTimeMillis() + ttlMs;
                notifyAll();
            }
            return new Result(resp, false);
        } catch (RuntimeException | Error ex) {
            synchronized (this) {
                if (entries.get(scopeKey) == mine) entries.remove(scopeKey);
                notifyAll();
            }
            throw ex;
        }
    }

    public synchronized int size() { return entries.size(); }

    private void evictIfNeeded() {
        if (entries.size() < maxEntries) return;
        String victimDone = null;
        String victimAny = null;
        for (Map.Entry<String, Entry> me : entries.entrySet()) {
            if (victimAny == null) victimAny = me.getKey();
            if (me.getValue().done) { victimDone = me.getKey(); break; }
        }
        entries.remove(victimDone != null ? victimDone : victimAny);
    }

    private static byte[] fingerprint(byte[] payload) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(payload == null ? new byte[0] : payload);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
