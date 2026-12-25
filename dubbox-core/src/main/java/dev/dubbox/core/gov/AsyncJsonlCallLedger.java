package dev.dubbox.core.gov;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 异步批量 JSONL Call Ledger：热路径仅做有界队列 offer（不阻塞、不序列化、不 flush），
 * 后台单线程按批（≤256 条 / 20 ms）序列化并落盘；队列满时计数丢弃（不影响调用结果）。
 * 与 {@link JsonlCallLedger} 的同步语义不同：本实现用于高吞吐场景，close() 会等待落盘完成。
 */
public final class AsyncJsonlCallLedger implements CallLedger, AutoCloseable {
    private static final int DEFAULT_CAPACITY = 8192;
    private static final int BATCH = 256;
    private static final long FLUSH_INTERVAL_MS = 20;
    private static final CallRecord POISON = CallRecord.builder().method("__poison__").build();

    private final BlockingQueue<CallRecord> queue;
    private final BufferedWriter out;
    private final AtomicLong written = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final Thread writer;
    private volatile boolean closed;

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
        if (closed || !queue.offer(record)) dropped.incrementAndGet();
    }

    private void drain() {
        CallRecord[] batch = new CallRecord[BATCH];
        CallRecord pending = null;
        try {
            while (true) {
                CallRecord first = pending != null ? pending : queue.take();
                pending = null;
                if (first == POISON) return;
                int n = 0;
                batch[n++] = first;
                while (n < BATCH) {
                    CallRecord r = queue.poll();
                    if (r == null) break;
                    if (r == POISON) { write(batch, n); return; }
                    batch[n++] = r;
                }
                write(batch, n);
                if (queue.isEmpty()) {
                    CallRecord next = queue.poll(FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS);
                    if (next == POISON) return;
                    if (next != null) pending = next;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            dropped.addAndGet(queue.size());
        }
    }

    private void write(CallRecord[] batch, int n) throws IOException {
        if (n <= 0) return;
        for (int i = 0; i < n; i++) {
            out.write(batch[i].toJson());
            out.newLine();
        }
        out.flush();
        written.addAndGet(n);
    }

    public long written() { return written.get(); }
    public long dropped() { return dropped.get(); }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        while (!queue.offer(POISON)) {
            dropped.incrementAndGet();
            queue.poll(); // 为终止哨兵腾出空间，保证 close 有限时间内返回
        }
        try { writer.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        try { out.flush(); out.close(); } catch (IOException ignored) {}
    }
}
