package dev.dubbox.core.gov;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class QpsLimiterTest {
    @Test void bucketAllowsQuotaThenRejectsAndRefillsOverTime() {
        QpsLimiter limiter = new QpsLimiter();
        long t = 1_000_000_000L;
        for (int i = 0; i < 5; i++) {
            assertTrue(limiter.tryAcquire("svc/M", "spiffe://a", 5, t), "call " + i);
        }
        assertFalse(limiter.tryAcquire("svc/M", "spiffe://a", 5, t));
        // 5 qps → 每 200ms 补 1 个令牌
        assertEquals(200, QpsLimiter.retryAfterMs(5));
        t += 200_000_000L;
        assertTrue(limiter.tryAcquire("svc/M", "spiffe://a", 5, t));
        assertFalse(limiter.tryAcquire("svc/M", "spiffe://a", 5, t), "只补了 1 个令牌");
    }

    @Test void bucketsAreSeparatedByPrincipalAndMethod() {
        QpsLimiter limiter = new QpsLimiter();
        long t = 0;
        for (int i = 0; i < 3; i++) assertTrue(limiter.tryAcquire("svc/M", "spiffe://a", 3, t));
        assertFalse(limiter.tryAcquire("svc/M", "spiffe://a", 3, t));
        assertTrue(limiter.tryAcquire("svc/M", "spiffe://b", 3, t), "另一个 principal 有独立配额");
        assertTrue(limiter.tryAcquire("svc/Other", "spiffe://a", 3, t), "另一个方法有独立配额");
        assertEquals(3, limiter.trackedKeys());
    }

    @Test void zeroOrNegativeLimitMeansUnlimited() {
        QpsLimiter limiter = new QpsLimiter();
        for (int i = 0; i < 1000; i++) assertTrue(limiter.tryAcquire("svc/M", "spiffe://a", 0, i));
        assertEquals(0, limiter.trackedKeys());
    }

    @Test void retryAfterRoundsUpAndNeverZeroForPositiveLimit() {
        assertEquals(0, QpsLimiter.retryAfterMs(0));
        assertEquals(1, QpsLimiter.retryAfterMs(1000));
        assertEquals(1, QpsLimiter.retryAfterMs(5000));
        assertEquals(17, QpsLimiter.retryAfterMs(60));
        assertEquals(1000, QpsLimiter.retryAfterMs(1));
    }
}