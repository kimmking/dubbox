package dev.dubbox.core.gov;

import static org.junit.jupiter.api.Assertions.*;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;

class RetryBudgetTest {
    @Test void defaultTenPercentNeedsTenCallsForOneRetry() {
        long[] now = {0};
        RetryBudget b = new RetryBudget(0.10, 10_000, () -> now[0]);
        for (int i = 0; i < 9; i++) b.recordCall();
        assertFalse(b.tryRetry());
        b.recordCall(); // 10 calls -> 1 retry token
        assertTrue(b.tryRetry());
        assertFalse(b.tryRetry());
        assertEquals(10, b.callsInWindow());
        assertEquals(1, b.retriesInWindow());
        assertEquals(0.0, b.remaining(), 1e-9);
    }

    @Test void slidingWindowExpiresOldCalls() {
        long[] now = {0};
        RetryBudget b = new RetryBudget(0.5, 10_000, () -> now[0]);
        for (int i = 0; i < 4; i++) b.recordCall();
        assertTrue(b.tryRetry());
        assertTrue(b.tryRetry());
        assertFalse(b.tryRetry());
        now[0] += 10_000; // 窗口整体滑出
        assertEquals(0, b.callsInWindow());
        assertFalse(b.tryRetry());
        for (int i = 0; i < 2; i++) b.recordCall();
        assertTrue(b.tryRetry());
    }

    @Test void ratioCanBeUpdatedAtRuntime() {
        long[] now = {0};
        RetryBudget b = new RetryBudget(0.0, 10_000, () -> now[0]);
        for (int i = 0; i < 10; i++) b.recordCall();
        assertFalse(b.tryRetry());
        b.setRatio(0.10);
        assertTrue(b.tryRetry());
    }
}
