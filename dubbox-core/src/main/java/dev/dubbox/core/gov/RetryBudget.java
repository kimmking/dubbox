package dev.dubbox.core.gov;

import java.util.function.LongSupplier;

/**
 * 重试令牌桶（白皮书 6.6）：在 10 秒滑动窗口内，重试调用数不超过总调用数的 {@code ratio}（默认 10%）。
 * 用 10 个秒级桶实现滑动窗口；时间源可注入以便测试。线程安全（方法级 synchronized）。
 */
public final class RetryBudget {
    private static final int BUCKETS = 10;
    private final long bucketMs;
    private final LongSupplier clockMs;
    private final long[] callBuckets = new long[BUCKETS];
    private final long[] retryBuckets = new long[BUCKETS];
    private final long[] stamps = new long[BUCKETS];
    private volatile double ratio;

    public RetryBudget(double ratio) {
        this(ratio, 10_000L, System::currentTimeMillis);
    }

    public RetryBudget(double ratio, long windowMs, LongSupplier clockMs) {
        this.ratio = clamp(ratio);
        this.bucketMs = Math.max(1L, windowMs / BUCKETS);
        this.clockMs = clockMs;
        java.util.Arrays.fill(stamps, Long.MIN_VALUE);
    }

    private static double clamp(double r) {
        if (Double.isNaN(r) || r < 0) return 0;
        return Math.min(1, r);
    }

    public void setRatio(double ratio) { this.ratio = clamp(ratio); }
    public double ratio() { return ratio; }

    /** 记录一次调用尝试（每个 attempt 一次）。 */
    public synchronized void recordCall() {
        long now = clockMs.getAsLong();
        int slot = slot(now);
        callBuckets[slot]++;
    }

    /** 申请一次重试令牌；授予以滑动窗口内 {@code retries + 1 <= calls * ratio} 为界。 */
    public synchronized boolean tryRetry() {
        long now = clockMs.getAsLong();
        long calls = sum(callBuckets, now);
        long retries = sum(retryBuckets, now);
        if (retries + 1 <= calls * ratio + 1e-9) {
            retryBuckets[slot(now)]++;
            return true;
        }
        return false;
    }

    public synchronized long callsInWindow() { return sum(callBuckets, clockMs.getAsLong()); }

    public synchronized long retriesInWindow() { return sum(retryBuckets, clockMs.getAsLong()); }

    public synchronized double remaining() {
        long now = clockMs.getAsLong();
        double allowed = sum(callBuckets, now) * ratio - sum(retryBuckets, now);
        return Math.max(0, allowed);
    }

    private int slot(long now) {
        long idx = now / bucketMs;
        int slot = (int) Math.floorMod(idx, BUCKETS);
        if (stamps[slot] != idx) {
            stamps[slot] = idx;
            callBuckets[slot] = 0;
            retryBuckets[slot] = 0;
        }
        return slot;
    }

    private long sum(long[] buckets, long now) {
        long current = now / bucketMs;
        long min = current - BUCKETS + 1;
        long total = 0;
        for (int i = 0; i < BUCKETS; i++) {
            // 未来桶（时钟回拨等）不计；过期桶不计
            if (stamps[i] >= min && stamps[i] <= current) total += buckets[i];
        }
        return total;
    }
}
