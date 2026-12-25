package dev.dubbox.core.gov;

import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.LongSupplier;

/**
 * 重试令牌桶（白皮书 6.6）：在 10 秒滑动窗口内，重试调用数不超过总调用数的 {@code ratio}（默认 10%）。
 * 用 10 个秒级桶实现滑动窗口；时间源可注入以便测试。
 * 热路径 {@link #recordCall()} / {@link #remaining()} 无锁（AtomicLongArray），
 * 仅秒级桶翻转（每秒一次）进入同步块，避免 8 路并发下全局 monitor 争用。
 */
public final class RetryBudget {
    private static final int BUCKETS = 10;
    private final long bucketMs;
    private final LongSupplier clockMs;
    private final AtomicLongArray callBuckets = new AtomicLongArray(BUCKETS);
    private final AtomicLongArray retryBuckets = new AtomicLongArray(BUCKETS);
    private final AtomicLongArray stamps = new AtomicLongArray(BUCKETS);
    private final Object rollLock = new Object();
    private volatile double ratio;

    public RetryBudget(double ratio) {
        this(ratio, 10_000L, System::currentTimeMillis);
    }

    public RetryBudget(double ratio, long windowMs, LongSupplier clockMs) {
        this.ratio = clamp(ratio);
        this.bucketMs = Math.max(1L, windowMs / BUCKETS);
        this.clockMs = clockMs;
        for (int i = 0; i < BUCKETS; i++) stamps.set(i, Long.MIN_VALUE);
    }

    private static double clamp(double r) {
        if (Double.isNaN(r) || r < 0) return 0;
        return Math.min(1, r);
    }

    public void setRatio(double ratio) { this.ratio = clamp(ratio); }
    public double ratio() { return ratio; }

    /** 记录一次调用尝试（每个 attempt 一次）。 */
    public void recordCall() {
        long now = clockMs.getAsLong();
        callBuckets.incrementAndGet(slot(now));
    }

    /** 申请一次重试令牌；授予以滑动窗口内 {@code retries + 1 <= calls * ratio} 为界。 */
    public boolean tryRetry() {
        long now = clockMs.getAsLong();
        int slot = slot(now);
        long calls = sum(callBuckets, now);
        long retries = sum(retryBuckets, now);
        if (retries + 1 <= calls * ratio + 1e-9) {
            retryBuckets.incrementAndGet(slot);
            return true;
        }
        return false;
    }

    public long callsInWindow() { return sum(callBuckets, clockMs.getAsLong()); }
    public long retriesInWindow() { return sum(retryBuckets, clockMs.getAsLong()); }

    public double remaining() {
        long now = clockMs.getAsLong();
        double allowed = sum(callBuckets, now) * ratio - sum(retryBuckets, now);
        return Math.max(0, allowed);
    }

    private int slot(long now) {
        long idx = now / bucketMs;
        int slot = (int) Math.floorMod(idx, BUCKETS);
        if (stamps.get(slot) != idx) {
            synchronized (rollLock) {
                if (stamps.get(slot) != idx) {
                    stamps.set(slot, idx);
                    callBuckets.set(slot, 0);
                    retryBuckets.set(slot, 0);
                }
            }
        }
        return slot;
    }

    private long sum(AtomicLongArray buckets, long now) {
        long current = now / bucketMs;
        long min = current - BUCKETS + 1;
        long total = 0;
        for (int i = 0; i < BUCKETS; i++) {
            // 未来桶（时钟回拨等）不计；过期桶不计
            long stamp = stamps.get(i);
            if (stamp >= min && stamp <= current) total += buckets.get(i);
        }
        return total;
    }
}
