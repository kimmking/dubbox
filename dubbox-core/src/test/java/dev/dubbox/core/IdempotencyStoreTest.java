package dev.dubbox.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** 幂等重放存储（spec 0.6 §6.1，GA-23）。 */
class IdempotencyStoreTest {
    private static final byte[] P1 = "payload-1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] P2 = "payload-2".getBytes(StandardCharsets.UTF_8);
    private static final String SCOPE = "alice|t1|Echo/IdempotentWrite|key-1";

    @Test void replayReturnsFirstSuccessfulResponseWithoutReexecuting() {
        IdempotencyStore store = new IdempotencyStore();
        AtomicInteger calls = new AtomicInteger();
        var r1 = store.execute(SCOPE, "Echo/IdempotentWrite", "key-1", P1, () -> {
            calls.incrementAndGet();
            return new byte[]{1, 2, 3};
        });
        assertFalse(r1.replayed());
        assertArrayEquals(new byte[]{1, 2, 3}, r1.body());
        var r2 = store.execute(SCOPE, "Echo/IdempotentWrite", "key-1", P1, () -> {
            calls.incrementAndGet();
            return new byte[]{9};
        });
        assertTrue(r2.replayed());
        assertArrayEquals(new byte[]{1, 2, 3}, r2.body());
        assertEquals(1, calls.get(), "重放不得再次执行 handler");
    }

    @Test void sameKeyDifferentPayloadConflicts() {
        IdempotencyStore store = new IdempotencyStore();
        store.execute(SCOPE, "Echo/IdempotentWrite", "key-1", P1, () -> new byte[]{1});
        DubboxException e = assertThrows(DubboxException.class,
                () -> store.execute(SCOPE, "Echo/IdempotentWrite", "key-1", P2, () -> new byte[]{2}));
        assertEquals("DUBBOX_IDEMPOTENCY_CONFLICT", e.code());
        assertEquals("already_exists", e.grpc());
        assertEquals(6, e.grpcCode());
        assertEquals(409, e.httpStatus());
        assertFalse(e.retryable());
        assertEquals("Echo/IdempotentWrite", e.details().get("method"));
        assertEquals("key-1", e.details().get("key"));
    }

    @Test void failedWorkIsNotCached() {
        IdempotencyStore store = new IdempotencyStore();
        AtomicInteger calls = new AtomicInteger();
        assertThrows(IllegalStateException.class, () -> store.execute(SCOPE, "m", "key-1", P1, () -> {
            calls.incrementAndGet();
            throw new IllegalStateException("boom");
        }));
        var r = store.execute(SCOPE, "m", "key-1", P1, () -> {
            calls.incrementAndGet();
            return new byte[]{7};
        });
        assertFalse(r.replayed(), "失败响应不缓存，同键重试应真实执行");
        assertArrayEquals(new byte[]{7}, r.body());
        assertEquals(2, calls.get());
    }

    @Test void expiredEntryIsReexecuted() throws Exception {
        IdempotencyStore store = new IdempotencyStore(10, 16);
        AtomicInteger calls = new AtomicInteger();
        store.execute(SCOPE, "m", "key-1", P1, () -> {
            calls.incrementAndGet();
            return new byte[]{1};
        });
        Thread.sleep(30);
        var r = store.execute(SCOPE, "m", "key-1", P1, () -> {
            calls.incrementAndGet();
            return new byte[]{2};
        });
        assertFalse(r.replayed());
        assertArrayEquals(new byte[]{2}, r.body());
        assertEquals(2, calls.get());
    }

    @Test void concurrentSameKeyIsSingleFlight() throws Exception {
        IdempotencyStore store = new IdempotencyStore();
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Future<IdempotencyStore.Result> f1 = pool.submit(() -> store.execute(SCOPE, "m", "key-1", P1, () -> {
                calls.incrementAndGet();
                entered.countDown();
                try {
                    release.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new byte[]{5};
            }));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            Future<IdempotencyStore.Result> f2 = pool.submit(
                    () -> store.execute(SCOPE, "m", "key-1", P1, () -> {
                        calls.incrementAndGet();
                        return new byte[]{6};
                    }));
            Thread.sleep(50);
            assertFalse(f2.isDone(), "同键在途调用后到者应等待首请求结果");
            release.countDown();
            var r1 = f1.get(2, TimeUnit.SECONDS);
            var r2 = f2.get(2, TimeUnit.SECONDS);
            assertFalse(r1.replayed());
            assertTrue(r2.replayed());
            assertArrayEquals(new byte[]{5}, r2.body());
            assertEquals(1, calls.get());
        } finally {
            pool.shutdownNow();
        }
    }
}
