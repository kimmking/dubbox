package dev.dubbox.core.gov;

import dev.dubbox.core.TelemetrySink;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 采样 + 异步批量 JSONL 遥测出口：热路径仅做采样判定与有界队列 offer，
 * 后台单线程按批序列化落盘；错误类指标（非 *_DURATION）始终 100% 记录。
 */
public final class SamplingJsonlTelemetrySink implements TelemetrySink, AutoCloseable {
    private static final int DEFAULT_CAPACITY = 8192;
    private static final double DEFAULT_SAMPLE_RATE = 0.10;
    private static final int BATCH = 256;
    private static final long FLUSH_INTERVAL_MS = 20;
    private static final Event POISON = new Event(null, null, 0, null);

    private record Event(String name, String unit, double value, Map<String, String> attrs) {}

    private final BlockingQueue<Event> queue;
    private final BufferedWriter out;
    private final double sampleRate;
    private final AtomicLong emitted = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final Thread writer;
    private volatile boolean closed;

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
        if (!queue.offer(new Event(name, unit, value, attributes))) dropped.incrementAndGet();
    }

    private void drain() {
        Event[] batch = new Event[BATCH];
        Event pending = null;
        try {
            while (true) {
                Event first = pending != null ? pending : queue.take();
                pending = null;
                if (first == POISON) return;
                int n = 0;
                batch[n++] = first;
                while (n < BATCH) {
                    Event e = queue.poll();
                    if (e == null) break;
                    if (e == POISON) { write(batch, n); return; }
                    batch[n++] = e;
                }
                write(batch, n);
                if (queue.isEmpty()) {
                    Event next = queue.poll(FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS);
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

    private void write(Event[] batch, int n) throws IOException {
        if (n <= 0) return;
        for (int i = 0; i < n; i++) {
            Event e = batch[i];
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
        emitted.addAndGet(n);
    }

    public long emitted() { return emitted.get(); }
    public long dropped() { return dropped.get(); }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        while (!queue.offer(POISON)) {
            dropped.incrementAndGet();
            queue.poll();
        }
        try { writer.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        try { out.flush(); out.close(); } catch (IOException ignored) {}
    }
}
