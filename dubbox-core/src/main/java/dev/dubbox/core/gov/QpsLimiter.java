package dev.dubbox.core.gov;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 方法级、每 principal 的 QPS 配额（spec §4.5，`DubboxPolicy.max_qps_per_principal`）：
 * 令牌桶，容量 = 配额、补充速率 = 配额/秒；**只拒绝、不排队**。
 * 计数键 = 方法 × principal（principal 只取传输层注入值）。
 */
public final class QpsLimiter {
    private static final class Bucket {
        double tokens;
        long lastNanos;
    }

    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    /**
     * @param limitQps 0 或负 = 不限
     * @return true = 本次放行（扣一个令牌）；false = 拒绝（调用方应返 DUBBOX_RATE_LIMITED）
     */
    public boolean tryAcquire(String method, String principal, int limitQps, long nowNanos) {
        if (limitQps <= 0) return true;
        String key = method + "|" + (principal == null ? "" : principal);
        Bucket b = buckets.get(key);
        if (b == null) {
            Bucket fresh = new Bucket();
            fresh.tokens = limitQps;
            fresh.lastNanos = nowNanos;
            b = buckets.putIfAbsent(key, fresh);
            if (b == null) b = fresh;
        }
        synchronized (b) {
            long elapsed = nowNanos - b.lastNanos;
            if (elapsed > 0) {
                b.tokens = Math.min(limitQps, b.tokens + elapsed * (limitQps / 1_000_000_000.0));
                b.lastNanos = nowNanos;
            }
            if (b.tokens >= 1.0) {
                b.tokens -= 1.0;
                return true;
            }
            return false;
        }
    }

    /** 补足 1 个令牌所需毫秒数（向上取整，≥1）；与 spec §4.5 的 retry_after_ms 口径一致。 */
    public static long retryAfterMs(int limitQps) {
        if (limitQps <= 0) return 0;
        return Math.max(1, (long) Math.ceil(1000.0 / limitQps));
    }

    /** 活跃计数键数（诊断/测试用）。 */
    public int trackedKeys() {
        return buckets.size();
    }
}