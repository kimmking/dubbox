package dev.dubbox.core.gov;

import dev.dubbox.core.TelemetrySink;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 采样 + 异步批量 JSONL 遥测出口（主题 15 尾延迟收敛版）：
 * <ul>
 *   <li>热路径：采样判定（duration 类按 {@code sampleRate}，错误类 100%）+ 写入线程本地批次缓冲（无锁）；</li>
 *   <li>满 {@link #LOCAL_BATCH}（64）条时一次性入有界队列；后台单线程按批（≤256 条 / 20 ms）序列化落盘；</li>
 *   <li>队列满则整批计丢弃（遥测永不阻塞或破坏热路径）；{@link #close()} 先冲刷本地缓冲再等待落盘。</li>
 * </ul>
 */
public final class SamplingJsonlTelemetrySink implements TelemetrySink, AutoCloseable {
    private static final int DEFAULT_CAPACITY = 8192;
    private static final double DEFAULT_SAMPLE_RATE = 0.10;
    static final int LOCAL_BATCH = 64;
    private static final int WRITE_BATCH = 256;
    private static final long FLUSH_INTERVAL_MS = 20;
    private static final Object POISON = new Object();

    private record Event(String name, String unit, double value, Map<String, String> attrs) {}

    private final BlockingQueue<Object> queue;
    private final BufferedWriter out;
    private final double sampleRate;
    private final AtomicLong emitted = new AtomicLong();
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

    /** 每线程本地缓冲（非线程共享，无锁）。 */
    private static final class Batch {
        final Object[] events = new Object[LOCAL_BATCH];
        int n;
    }

    public SamplingJsonlTelemetrySink(Path path) throws IOException {
        this(path, DEFAULT_SAMPLE_RATE, DEFAULT_CAPACITY);
    }

    public SamplingJsonlTelemetrySink(Path path, double sampleRate, int capacity) throws IOException {
        Path parent = path.toAbsolutePath().getParent();
        if (parent != null && !Files.isDirectory(parent)) Files.createDirectories(parent);
        this.out = Files.newBufferedWriter(path, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        this.sampleRate = Math.max(0.0, Math.min(1.0, sampleRate));
        this.queue = new ArrayBlockingQueue<>(Math.max(16, capacity));
        this.writer = new Thread(this::drain, "dubbox-telemetry-writer");
        this.writer.setDaemon(true);
        this.writer.start();
    }

    @Override
    public void emit(String name, String unit, double value, Map<String, String> attributes) {
        if (closed) return;
        boolean sampled = name != null && (name.endsWith(".duration") || name.endsWith("_duration")
                || name.endsWith("_DURATION") || TelemetrySink.RETRY_BUDGET_REMAINING.equals(name));
        if (sampled && sampleRate < 1.0 && ThreadLocalRandom.current().nextDouble() >= sampleRate) return;
        Batch b = local.get();
        b.events[b.n++] = new Event(name, unit, value, attributes);
        if (b.n == LOCAL_BATCH) flushLocal(b);
    }

    private void flushLocal(Batch b) {
        int n = b.n;
        if (n == 0) return;
        ArrayList<Event> batch = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            batch.add((Event) b.events[i]);
            b.events[i] = null;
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
                List<Event> b0 = (List<Event>) first;
                writeBatch(b0);
                int drained = b0.size();
                while (drained < WRITE_BATCH) {
                    Object next = queue.poll();
                    if (next == null) break;
                    if (next == POISON) return;
                    List<Event> l = (List<Event>) next;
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

    private void writeBatch(List<Event> batch) throws IOException {
        for (Event e : batch) {
            StringBuilder b = new StringBuilder(160).append('{');
            Json.field(b, true, "ts_ms", System.currentTimeMillis());
            Json.field(b, false, "name", e.name());
            Json.field(b, false, "unit", e.unit());
            Json.field(b, false, "value", e.value());
            b.append(",\"attributes\":").append(Json.attributes(e.attrs())).append('}');
            out.write(b.toString());
            out.newLine();
        }
        out.flush();
        emitted.addAndGet(batch.size());
    }

    public long emitted() { return emitted.get(); }
    public long dropped() { return dropped.get(); }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        List<Batch> snapshot;
        synchronized (batches) {
            snapshot = new ArrayList<>(batches);
        }
        for (Batch b : snapshot) flushLocal(b);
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
