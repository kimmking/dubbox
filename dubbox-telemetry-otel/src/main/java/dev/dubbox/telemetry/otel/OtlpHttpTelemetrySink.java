package dev.dubbox.telemetry.otel;

import dev.dubbox.core.TelemetrySink;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 可选 artifact：OTLP/HTTP（JSON 编码）指标导出器，实现 {@link TelemetrySink}（P1.4）。
 *
 * <p>设计：{@link #emit} 只做入队（无锁、不阻塞热路径），后台 daemon 线程按 {@code flushIntervalMs}
 * （默认 1s）批量编码为 OTLP {@code ExportMetricsServiceRequest} 并 POST 到 {@code /v1/metrics}。
 * 仅用 JDK {@link HttpClient}，不引入任何第三方依赖（不传递依赖到 core）。
 *
 * <p>边界：缓冲区有上限（默认 10,000 点），满了丢弃新点并计入 {@link #droppedPoints()}（宁可丢点，不拖慢调用）；
 * 导出失败计入 {@link #failedExports()}，不重试、不重排队（遥测不能反噬数据面）。
 * 所有指标点用 OTLP {@code gauge} 承载；{@code timeUnixNano} 按 OTLP JSON 规范编码为十进制字符串。
 */
public final class OtlpHttpTelemetrySink implements TelemetrySink, AutoCloseable {

    private static final class Point {
        final String name;
        final String unit;
        final double value;
        final Map<String, String> attributes;
        final long timeNanos;

        Point(String name, String unit, double value, Map<String, String> attributes, long timeNanos) {
            this.name = name;
            this.unit = unit;
            this.value = value;
            this.attributes = attributes;
            this.timeNanos = timeNanos;
        }
    }

    private final URI endpoint;
    private final String serviceName;
    private final String serviceVersion;
    private final Map<String, String> resourceAttributes;
    private final Map<String, String> headers;
    private final HttpClient http;
    private final Duration timeout;
    private final int maxBufferedPoints;
    private final ConcurrentLinkedQueue<Point> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger buffered = new AtomicInteger();
    private final AtomicLong exported = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final ScheduledExecutorService scheduler;
    private volatile boolean closed;

    private OtlpHttpTelemetrySink(Builder b) {
        this.endpoint = b.endpoint;
        this.serviceName = b.serviceName;
        this.serviceVersion = b.serviceVersion;
        this.resourceAttributes = Map.copyOf(b.resourceAttributes);
        this.headers = Map.copyOf(b.headers);
        this.timeout = Duration.ofMillis(b.timeoutMs);
        this.maxBufferedPoints = b.maxBufferedPoints;
        this.http = HttpClient.newBuilder().connectTimeout(this.timeout).build();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "dubbox-otel-export");
            t.setDaemon(true);
            return t;
        });
        if (b.flushIntervalMs > 0) {
            scheduler.scheduleWithFixedDelay(this::safeFlush, b.flushIntervalMs, b.flushIntervalMs,
                    TimeUnit.MILLISECONDS);
        }
    }

    /** 端点如 {@code http://127.0.0.1:4318/v1/metrics}。 */
    public static Builder builder(URI endpoint) {
        return new Builder(endpoint);
    }

    @Override
    public void emit(String name, String unit, double value, Map<String, String> attributes) {
        if (closed || name == null) return;
        if (buffered.get() >= maxBufferedPoints) {
            dropped.incrementAndGet();
            return;
        }
        queue.add(new Point(name, unit == null ? "" : unit, value,
                attributes == null ? Map.of() : attributes, System.currentTimeMillis() * 1_000_000L));
        buffered.incrementAndGet();
    }

    private void safeFlush() {
        try {
            flush();
        } catch (RuntimeException ignored) {
            // 后台线程异常不得杀死调度
        }
    }

    /**
     * 同步导出当前缓冲的全部指标点（不超过 maxBatch）。
     * @return 本次成功导出的点数（失败返回 0）
     */
    public int flush() {
        List<Point> batch = new ArrayList<>();
        Point p;
        while (batch.size() < 4096 && (p = queue.poll()) != null) {
            buffered.decrementAndGet();
            batch.add(p);
        }
        if (batch.isEmpty()) return 0;
        String payload = encode(batch);
        if (payload == null) return 0;
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder(endpoint)
                    .timeout(timeout)
                    .header("content-type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            headers.forEach(rb::header);
            HttpResponse<Void> resp = http.send(rb.build(), HttpResponse.BodyHandlers.discarding());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                failed.incrementAndGet();
                return 0;
            }
            exported.addAndGet(batch.size());
            return batch.size();
        } catch (IOException e) {
            failed.incrementAndGet();
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failed.incrementAndGet();
            return 0;
        }
    }

    /** OTLP ExportMetricsServiceRequest（JSON）：按 name+unit 聚合，每个点一个 gauge dataPoint。 */
    private String encode(List<Point> batch) {
        Map<String, List<Point>> groups = new LinkedHashMap<>();
        for (Point p : batch) {
            if (!Double.isFinite(p.value)) continue;
            groups.computeIfAbsent(p.name + '\u0000' + p.unit, k -> new ArrayList<>()).add(p);
        }
        if (groups.isEmpty()) return null;
        StringBuilder b = new StringBuilder(512 + batch.size() * 96);
        b.append("{\"resourceMetrics\":[{");
        b.append("\"resource\":{\"attributes\":[");
        boolean first = true;
        first = kv(first, b, "service.name", serviceName);
        first = kv(first, b, "service.version", serviceVersion);
        for (Map.Entry<String, String> e : resourceAttributes.entrySet()) {
            first = kv(first, b, e.getKey(), e.getValue());
        }
        b.append("]},");
        b.append("\"scopeMetrics\":[{\"scope\":{\"name\":\"dubbox\",\"version\":\"").append(serviceVersion).append("\"},\"metrics\":[");
        boolean firstMetric = true;
        for (Map.Entry<String, List<Point>> g : groups.entrySet()) {
            List<Point> pts = g.getValue();
            Point head = pts.get(0);
            if (!firstMetric) b.append(',');
            firstMetric = false;
            b.append("{\"name\":").append(quote(head.name))
                    .append(",\"unit\":").append(quote(head.unit))
                    .append(",\"gauge\":{\"dataPoints\":[");
            boolean firstPoint = true;
            for (Point p : pts) {
                if (!firstPoint) b.append(',');
                firstPoint = false;
                b.append("{\"timeUnixNano\":\"").append(Long.toString(p.timeNanos)).append('"')
                        .append(",\"asDouble\":").append(number(p.value));
                if (!p.attributes.isEmpty()) {
                    b.append(",\"attributes\":[");
                    boolean fa = true;
                    for (Map.Entry<String, String> e : p.attributes.entrySet()) {
                        if (!fa) b.append(',');
                        fa = false;
                        b.append("{\"key\":").append(quote(e.getKey()))
                                .append(",\"value\":{\"stringValue\":").append(quote(e.getValue())).append("}}");
                    }
                    b.append(']');
                }
                b.append('}');
            }
            b.append("]}}");
        }
        b.append("]}]}]}");
        return b.toString();
    }

    private static boolean kv(boolean first, StringBuilder b, String key, String value) {
        if (!first) b.append(',');
        b.append("{\"key\":").append(quote(key)).append(",\"value\":{\"stringValue\":")
                .append(quote(value)).append("}}");
        return false;
    }

    private static String number(double v) {
        long asLong = (long) v;
        if (v == asLong && Math.abs(v) < 1e15 && !(v == 0 && Double.doubleToRawLongBits(v) < 0)) {
            return Long.toString(asLong); // 整数值用整数形态，避免 1.0 的尾缀
        }
        return Double.toString(v);
    }

    private static String quote(String s) {
        if (s == null) return "\"\"";
        StringBuilder b = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        return b.append('"').toString();
    }

    public long exportedPoints() { return exported.get(); }
    public long droppedPoints() { return dropped.get(); }
    public long failedExports() { return failed.get(); }
    public int bufferedPoints() { return buffered.get(); }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        scheduler.shutdownNow();
        // 关闭前尽量把已缓冲的点导出（失败也不抛）
        for (int i = 0; i < 4 && buffered.get() > 0; i++) {
            if (flush() == 0) break;
        }
    }

    public static final class Builder {
        private final URI endpoint;
        private String serviceName = "dubbox";
        private String serviceVersion = "0.1.0";
        private final Map<String, String> resourceAttributes = new LinkedHashMap<>();
        private final Map<String, String> headers = new LinkedHashMap<>();
        private long flushIntervalMs = 1000;
        private int maxBufferedPoints = 10_000;
        private long timeoutMs = 5000;

        private Builder(URI endpoint) {
            if (endpoint == null) throw new IllegalArgumentException("OTLP endpoint required");
            this.endpoint = endpoint;
        }

        public Builder serviceName(String v) { if (v != null && !v.isBlank()) this.serviceName = v; return this; }
        public Builder serviceVersion(String v) { if (v != null && !v.isBlank()) this.serviceVersion = v; return this; }
        public Builder resourceAttribute(String k, String v) { this.resourceAttributes.put(k, v); return this; }
        public Builder header(String k, String v) { this.headers.put(k, v); return this; }
        public Builder flushIntervalMs(long v) { this.flushIntervalMs = Math.max(0, v); return this; }
        public Builder maxBufferedPoints(int v) { this.maxBufferedPoints = Math.max(1, v); return this; }
        public Builder timeoutMs(long v) { this.timeoutMs = Math.max(1, v); return this; }

        public OtlpHttpTelemetrySink build() {
            return new OtlpHttpTelemetrySink(this);
        }
    }
}