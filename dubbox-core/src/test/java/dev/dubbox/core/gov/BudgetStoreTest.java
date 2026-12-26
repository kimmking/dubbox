package dev.dubbox.core.gov;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** 主题 16 残余：跨副本预算扣减 SPI（InMemoryBudgetStore）原子性与超限语义。 */
class BudgetStoreTest {
    @Test
    void inMemoryConsumeEnforcesLimitAtomically() {
        InMemoryBudgetStore store = new InMemoryBudgetStore();
        assertTrue(store.consume("tok-a", BudgetStore.SCOPE_CALLS, 3, 1, 60));
        assertTrue(store.consume("tok-a", BudgetStore.SCOPE_CALLS, 3, 1, 60));
        assertTrue(store.consume("tok-a", BudgetStore.SCOPE_CALLS, 3, 1, 60));
        assertFalse(store.consume("tok-a", BudgetStore.SCOPE_CALLS, 3, 1, 60), "第 4 次应超限且不累加");
        assertEquals(3, store.used("tok-a", BudgetStore.SCOPE_CALLS));
    }

    @Test
    void inMemoryConcurrentConsumeNeverExceedsLimit() throws Exception {
        InMemoryBudgetStore store = new InMemoryBudgetStore();
        int threads = 16, per = 200, limit = 100;
        AtomicInteger granted = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1), done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < per; i++) {
                        if (store.consume("tok-c", BudgetStore.SCOPE_CALLS, limit, 1, 60)) granted.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }).start();
        }
        start.countDown();
        done.await();
        assertEquals(limit, granted.get(), "并发下恰好放行 limit 次");
        assertEquals(limit, store.used("tok-c", BudgetStore.SCOPE_CALLS));
    }

    @Test
    void dimensionsAreIndependentAndZeroLimitMeansUnlimited() {
        InMemoryBudgetStore store = new InMemoryBudgetStore();
        assertTrue(store.consume("tok-d", BudgetStore.SCOPE_CALLS, 0, 1, 60), "limit<=0 不限额");
        assertTrue(store.consume("tok-d", BudgetStore.SCOPE_CALLS, 0, 1, 60));
        assertEquals(2, store.used("tok-d", BudgetStore.SCOPE_CALLS));
        assertTrue(store.consume("tok-d", BudgetStore.SCOPE_BYTES, 100, 60, 60));
        assertFalse(store.consume("tok-d", BudgetStore.SCOPE_BYTES, 100, 60, 60));
        assertEquals(60, store.used("tok-d", BudgetStore.SCOPE_BYTES));
        assertTrue(store.consume("tok-e", BudgetStore.SCOPE_BYTES, 100, 60, 60), "不同 token 互不影响");
    }

    @Test
    void resetClearsAllScopesForToken() {
        InMemoryBudgetStore store = new InMemoryBudgetStore();
        store.consume("tok-r", BudgetStore.SCOPE_CALLS, 1, 1, 60);
        store.consume("tok-r", BudgetStore.SCOPE_BYTES, 10, 5, 60);
        store.reset("tok-r");
        assertEquals(0, store.used("tok-r", BudgetStore.SCOPE_CALLS));
        assertEquals(0, store.used("tok-r", BudgetStore.SCOPE_BYTES));
        assertTrue(store.consume("tok-r", BudgetStore.SCOPE_CALLS, 1, 1, 60));
    }

    @Test
    void noneStoreAsNotExportedAndDefaultLimitsAccessors() {
        assertTrue(BudgetStore.NONE.consume("x", BudgetStore.SCOPE_CALLS, 1, 1, 1));
        assertEquals(0, BudgetStore.NONE.used("x", BudgetStore.SCOPE_CALLS));
        var b = dev.dubbox.core.Budget.parse(
                "v1;id=tok-budget-3;calls=3;bytes=1048576;cost=500000;depth=3;exp=4102444800;kid=k1;"
                        + "sig=89ef6d6191d6fff4676e60b11181547f21c4be555dcb89f52d3537ee4fb4cb3b",
                java.util.Map.of("k1", java.util.HexFormat.of().parseHex(
                        "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")),
                1700000000L);
        assertEquals(3, b.callsLimit());
        assertEquals(1048576, b.bytesLimit());
        assertEquals(500000, b.costLimit());
        assertEquals(3, b.depthLimit());
        assertTrue(b.remainingSeconds(1700000000L) > 0);
    }
}
