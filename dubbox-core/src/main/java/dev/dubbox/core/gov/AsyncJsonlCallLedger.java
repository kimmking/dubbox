package dev.dubbox.core.gov;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 异步批量 JSONL Call Ledger（主题 15 尾延迟收敛版）：
 * <ul>
 *   <li>热路径只把记录写入**线程本地批次缓冲**（无锁、无共享写；数组预分配无分配），
 *       满 {@link #LOCAL_BATCH}（64）条时一次性以 {@code List<CallRecord>} 入有界队列；</li>
 *   <li>把锁竞争从「每条 1 次 {@code ArrayBlockingQueue.offer}」降到「每 64 条 1 次」；</li>
 *   <li>后台单线程按批（≤256 条 / 20 ms）序列化并落盘；队列满则整批计丢弃（不影响调用结果）；</li>
 *   <li>{@link #close()} 先冲刷所有线程本地缓冲，再投终止哨兵并等待落盘。</li>
 * </ul>
 *
 * <p>微基准（8 线程 × 300k，本机）：ABQ 逐条入队 ≈85 ns/op、最坏 offer 0.1–2.4 ms；
 * 每线程批量入队 ≈69 ns/op、最坏 0.35–0.55 ms。
 */
public final class AsyncJsonlCallLedger implements CallLedger, AutoCloseable {
    private static final int DEFAULT_CAPACITY = 8192;
    /** 每线程本地聚合批大小。 */
    static final int LOCAL_BATCH = 64;
    private static final int WRITE_BATCH = 256;
    private static final long FLUSH_INTERVAL_MS = 20;
    private static final Object POISON = new Object();

    private final BlockingQueue<Object> queue;
    private final BufferedWriter out;
    private final AtomicLong written = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final List<Batch> batches = new ArrayList<>();
    private final ThreadLocal<Batch> local = ThreadLocal.withInitial(() -> {
        Batch b = new Batch();
        synchronized (batches) {
            batches.add(b);
        }
        return b;
    });
    private final Thread writer;
    private volatile boolean closed;

    /** 每线程本地缓冲（非线程共享，无锁）：对象数组直接引用 CallRecord。 */
    private static final class Batch {
        final Object[] records = new Object[LOCAL_BATCH];
        int n;
    }

    public AsyncJsonlCallLedger(Path path) throws IOException {
        this(path, DEFAULT_CAPACITY);
    }

    public AsyncJsonlCallLedger(Path path, int capacity) throws IOException {
        Path parent = path.toAbsolutePath().getParent();
        if (parent != null && !Files.isDirectory(parent)) Files.createDirectories(parent);
        this.out = Files.newBufferedWriter(path, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        this.queue = new ArrayBlockingQueue<>(Math.max(16, capacity));
        this.writer = new Thread(this::drain, "dubbox-ledger-writer");
        this.writer.setDaemon(true);
        this.writer.start();
    }

    @Override
    public void record(CallRecord record) {
        if (record == null) return;
        if (closed) {
            dropped.incrementAndGet();
            return;
        }
        Batch b = local.get();
        b.records[b.n++] = record;
        if (b.n == LOCAL_BATCH) flushLocal(b);
    }

    /** 把线程本地缓冲的下标区间 [0,n) 一次性入队（满则整批计丢弃）。 */
    private void flushLocal(Batch b) {
        int n = b.n;
        if (n == 0) return;
        ArrayList<CallRecord> batch = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            batch.add((CallRecord) b.records[i]);
            b.records[i] = null;
        }
        b.n = 0;
        if (!queue.offer(batch)) dropped.addAndGet(n);
    }

    @SuppressWarnings("unchecked")
    private void drain() {
        try {
            while (true) {
                Object first = queue.take();
                if (first == POISON) return;
                List<CallRecord> b0 = (List<CallRecord>) first;
                writeBatch(b0);
                int drained = b0.size();
                while (drained < WRITE_BATCH) {
                    Object next = queue.poll();
                    if (next == null) break;
                    if (next == POISON) return;
                    List<CallRecord> l = (List<CallRecord>) next;
                    writeBatch(l);
                    drained += l.size();
                }
                if (queue.isEmpty()) Thread.sleep(FLUSH_INTERVAL_MS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            dropped.incrementAndGet();
        }
    }

    private void writeBatch(List<CallRecord> batch) throws IOException {
        for (CallRecord rec : batch) {
            out.write(rec.toJson());
            out.newLine();
        }
        out.flush();
        written.addAndGet(batch.size());
    }

    public long written() { return written.get(); }
    public long dropped() { return dropped.get(); }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        // 冲刷所有线程已积压但未满 64 条的本地批（含刚调用 record 的线程）
        List<Batch> snapshot;
        synchronized (batches) {
            snapshot = new ArrayList<>(batches);
        }
        for (Batch b : snapshot) flushLocal(b);
        // 终止哨兵：有界队列满时短暂等待后台消费腾位
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!queue.offer(POISON)) {
            if (System.nanoTime() >= deadline) break;
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        try { writer.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        try { out.flush(); out.close(); } catch (IOException ignored) {}
    }
}
