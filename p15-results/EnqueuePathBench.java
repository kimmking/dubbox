import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 主题 15 归因微基准：只测「异步 ledger 入队路径」本身（不含写盘/JSON），
 * 对比 P5 原实现（每条 record → ArrayBlockingQueue.offer）与主题 15 实现（每线程聚合 64 条 → 1 次 offer）。
 * 用法：java EnqueuePathBench [threads=8] [perThreadRecords=500000] [capacity=8192]
 */
public final class EnqueuePathBench {
    static final int LOCAL_BATCH = 64;

    public static void main(String[] a) throws Exception {
        int threads = Integer.parseInt(a.length > 0 ? a[0] : "8");
        int per = Integer.parseInt(a.length > 1 ? a[1] : "500000");
        int cap = Integer.parseInt(a.length > 2 ? a[2] : "8192");
        for (int round = 1; round <= 3; round++) {
            run("per-record ABQ.offer", threads, per, cap, 0, round);
            run("per-thread batch(64) -> offer", threads, per, cap, 1, round);
        }
    }

    static void run(String label, int threads, int per, int cap, int mode, int round) throws Exception {
        BlockingQueue<List<Long>> queue = new ArrayBlockingQueue<>(cap);
        AtomicLong consumed = new AtomicLong();
        AtomicLong dropped = new AtomicLong();
        final boolean[] stop = {false};
        Thread consumer = new Thread(() -> {
            while (!stop[0]) {
                List<Long> b = queue.poll();
                if (b != null) consumed.addAndGet(b.size());
                else Thread.onSpinWait();
            }
        });
        consumer.start();
        long[] worst = new long[threads];
        CountDownLatch start = new CountDownLatch(1), done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int id = t;
            Thread th = new Thread(() -> {
                try { start.await(); } catch (InterruptedException e) { return; }
                long w = 0;
                if (mode == 0) {
                    for (int i = 0; i < per; i++) {
                        List<Long> one = List.of((long) i);
                        long s = System.nanoTime();
                        boolean ok = queue.offer(one);
                        long d = System.nanoTime() - s;
                        if (d > w) w = d;
                        if (!ok) dropped.incrementAndGet();
                    }
                } else {
                    Object[] buf = new Object[LOCAL_BATCH];
                    int n = 0;
                    for (int i = 0; i < per; i++) {
                        long s = System.nanoTime();
                        buf[n++] = (long) i;
                        if (n == LOCAL_BATCH) {
                            List<Long> batch = new ArrayList<>(n);
                            for (int k = 0; k < n; k++) batch.add((Long) buf[k]);
                            n = 0;
                            boolean ok = queue.offer(batch);
                            if (!ok) dropped.addAndGet(LOCAL_BATCH);
                        }
                        long d = System.nanoTime() - s;
                        if (d > w) w = d;
                    }
                    if (n > 0) {
                        List<Long> batch = new ArrayList<>(n);
                        for (int k = 0; k < n; k++) batch.add((Long) buf[k]);
                        if (!queue.offer(batch)) dropped.addAndGet(n);
                    }
                }
                worst[id] = w;
                done.countDown();
            });
            th.start();
        }
        long t0 = System.nanoTime();
        start.countDown();
        done.await();
        long elapsed = System.nanoTime() - t0;
        stop[0] = true;
        Thread.sleep(20);
        long w = 0;
        for (long v : worst) w = Math.max(w, v);
        long ops = (long) threads * per;
        System.out.printf("%-32s round=%d threads=%d ns_per_record=%.1f worst_call_us=%.1f queued=%d dropped=%d%n",
                label, round, threads, elapsed / (double) ops, w / 1000.0, consumed.get(), dropped.get());
    }
}
