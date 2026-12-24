package dev.dubbox.core.gov;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** ROADMAP 主题 5：AsyncCallLedger 单测（不阻塞调用线程、队列满丢弃、关闭排空）。 */
class AsyncCallLedgerTest {
    private static CallRecord rec(int i) {
        return CallRecord.builder().timestampMs(i).side("client").method("svc/M").status("OK").build();
    }

    private static void awaitCount(AtomicInteger cnt, int expect, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (cnt.get() < expect && System.currentTimeMillis() < end) Thread.sleep(1);
    }

    @Test void deliversRecordsInOrderWithoutBlockingCaller() throws Exception {
        List<String> got = new CopyOnWriteArrayList<>();
        AtomicInteger n = new AtomicInteger();
        AsyncCallLedger ledger = new AsyncCallLedger(r -> { got.add(r.method() + "#" + r.timestampMs()); n.incrementAndGet(); }, 256);
        long t0 = System.nanoTime();
        for (int i = 0; i < 200; i++) ledger.record(rec(i));
        long offerNs = System.nanoTime() - t0;
        assertTrue(offerNs < TimeUnit.MILLISECONDS.toNanos(200), "record() 不应阻塞调用线程: " + offerNs / 1_000_000 + "ms");
        awaitCount(n, 200, 2000);
        assertEquals(200, n.get());
        assertEquals(0, ledger.dropped());
        assertEquals(200, ledger.written());
        // 顺序保持（单生产者单消费者队列 + 后台顺序 drain）
        int prev = -1;
        for (String s : got) {
            int idx = Integer.parseInt(s.substring(s.indexOf('#') + 1));
            assertTrue(idx > prev, "out-of-order " + idx + " after " + prev);
            prev = idx;
        }
        ledger.close();
    }

    @Test void dropsWhenQueueIsFullInsteadOfBlocking() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        AtomicInteger got = new AtomicInteger();
        AsyncCallLedger ledger = new AsyncCallLedger(r -> {
            try { gate.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            got.incrementAndGet();
        }, 2);
        long t0 = System.nanoTime();
        for (int i = 0; i < 50; i++) ledger.record(rec(i));
        long ns = System.nanoTime() - t0;
        assertTrue(ns < TimeUnit.MILLISECONDS.toNanos(150), "满队列不应阻塞: " + ns / 1_000_000 + "ms");
        assertTrue(ledger.dropped() > 0, "预期有丢弃");
        gate.countDown();
        ledger.close();
        assertEquals(ledger.written() + ledger.dropped(), 50);
    }

    @Test void closeDrainsPendingRecords() {
        AtomicInteger got = new AtomicInteger();
        AsyncCallLedger ledger = new AsyncCallLedger(r -> {
            got.incrementAndGet();
            try { Thread.sleep(2); } catch (InterruptedException ignored) { }
        }, 100);
        for (int i = 0; i < 20; i++) ledger.record(rec(i));
        ledger.close();
        assertEquals(20, got.get(), "close() 应排空队列");
        // close 后不再接收
        ledger.record(rec(999));
        assertEquals(20, got.get());
    }
}
