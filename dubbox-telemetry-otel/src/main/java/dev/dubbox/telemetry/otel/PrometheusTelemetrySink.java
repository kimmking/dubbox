package dev.dubbox.telemetry.otel;

import com.sun.net.httpserver.HttpServer;
import dev.dubbox.core.TelemetrySink;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;

/**
 * 可选 artifact：OTel 语义命名 → Prometheus 文本格式（0.0.4）导出器，零第三方依赖（仅 JDK）。
 *
 * <p>{@link #emit} 只做内存聚合（有界序列数，不阻塞热路径）；{@code scrape()} 返回 Prometheus
 * exposition 文本；{@code startHttpServer(port)} 在 {@code /metrics} 暴露同一文本。
 * 每个 OTel 指标产出三个序列：{@code <name>}（最近一次值 gauge）、{@code <name>_count}（发射次数 counter）、
 * {@code <name>_sum}（累计值 counter）。</p>
 */
public final class PrometheusTelemetrySink implements TelemetrySink, AutoCloseable {
    private static final int DEFAULT_MAX_SERIES = 4096;

    private static final class Series {
        final String promName;
        final String labels; // 已排序且转义的 label 串，形如 `method="...",status="..."`
        volatile double last;
        final DoubleAdder sum = new DoubleAdder();
        final LongAdder count = new LongAdder();

        Series(String promName, String labels) {
            this.promName = promName;
            this.labels = labels;
        }
    }

    private final int maxSeries;
    private final ConcurrentHashMap<String, Series> series = new ConcurrentHashMap<>();
    private final LongAdder droppedSeries = new LongAdder();
    private HttpServer httpServer;

    public PrometheusTelemetrySink() {
        this(DEFAULT_MAX_SERIES);
    }

    public PrometheusTelemetrySink(int maxSeries) {
        if (maxSeries < 1) throw new IllegalArgumentException("maxSeries must be >= 1");
        this.maxSeries = maxSeries;
    }

    @Override
    public void emit(String name, String unit, double value, Map<String, String> attributes) {
        if (name == null || name.isEmpty() || !Double.isFinite(value)) return;
        String promName = sanitizeMetricName(name);
        String labels = formatLabels(attributes);
        String key = promName + '{' + labels + '}';
        Series s = series.get(key);
        if (s == null) {
            if (series.size() >= maxSeries) {
                droppedSeries.increment();
                return;
            }
            Series created = new Series(promName, labels);
            Series prev = series.putIfAbsent(key, created);
            s = prev == null ? created : prev;
        }
        s.last = value;
        s.sum.add(value);
        s.count.increment();
    }

    /** 返回 Prometheus 文本格式 0.0.4 快照。 */
    public String scrape() {
        List<Series> snapshot = new ArrayList<>(series.values());
        snapshot.sort((a, b) -> {
            int c = a.promName.compareTo(b.promName);
            return c != 0 ? c : a.labels.compareTo(b.labels);
        });
        StringBuilder b = new StringBuilder(512 + snapshot.size() * 160);
        b.append("# HELP dubbox_telemetry_series Prometheus exposition of Dubbox OTel metrics.\n");
        b.append("# TYPE dubbox_telemetry_dropped_series counter\n");
        b.append("dubbox_telemetry_dropped_series ").append(droppedSeries.sum()).append('\n');
        String lastType = "";
        for (Series s : snapshot) {
            String sep = s.labels.isEmpty() ? "" : ",";
            if (!lastType.equals(s.promName)) {
                b.append("# TYPE ").append(s.promName).append(" gauge\n");
                b.append("# TYPE ").append(s.promName).append("_count counter\n");
                b.append("# TYPE ").append(s.promName).append("_sum counter\n");
                lastType = s.promName;
            }
            b.append(s.promName).append('{').append(s.labels).append(sep).append("window=\"latest\"} ")
                    .append(num(s.last)).append('\n');
            b.append(s.promName).append("_count{").append(s.labels).append("} ")
                    .append(s.count.sum()).append('\n');
            b.append(s.promName).append("_sum{").append(s.labels).append("} ")
                    .append(num(s.sum.sum())).append('\n');
        }
        return b.toString();
    }

    /** 启动 JDK 内置 HTTP 服务器在 {@code /metrics} 暴露 Prometheus 指标；返回实际绑定端口。 */
    public synchronized int startHttpServer(int port) throws IOException {
        if (httpServer != null) return httpServer.getAddress().getPort();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        srv.createContext("/metrics", ex -> {
            byte[] body = scrape().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("content-type", "text/plain; version=0.0.4; charset=utf-8");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(body); }
        });
        srv.setExecutor(null);
        srv.start();
        httpServer = srv;
        return srv.getAddress().getPort();
    }

    public long droppedSeries() { return droppedSeries.sum(); }
    public int seriesCount() { return series.size(); }

    @Override
    public synchronized void close() {
        if (httpServer != null) {
            httpServer.stop(0);
            httpServer = null;
        }
    }

    static String sanitizeMetricName(String name) {
        StringBuilder b = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            b.append((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_'
                    || (i > 0 && c >= '0' && c <= '9') ? c : '_');
        }
        return b.toString();
    }

    private static String formatLabels(Map<String, String> attributes) {
        if (attributes == null || attributes.isEmpty()) return "";
        List<Map.Entry<String, String>> entries = new ArrayList<>(attributes.entrySet());
        entries.sort(Map.Entry.comparingByKey());
        StringBuilder b = new StringBuilder(128);
        for (Map.Entry<String, String> e : entries) {
            if (b.length() > 0) b.append(',');
            b.append(sanitizeMetricName(e.getKey())).append("=\"").append(escape(e.getValue())).append('"');
        }
        return b.toString();
    }

    private static String escape(String v) {
        if (v == null) return "";
        StringBuilder b = new StringBuilder(v.length());
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            switch (c) {
                case '\\' -> b.append("\\\\");
                case '"' -> b.append("\\\"");
                case '\n' -> b.append("\\n");
                default -> b.append(c);
            }
        }
        return b.toString();
    }

    private static String num(double v) {
        long asLong = (long) v;
        return v == asLong && Math.abs(v) < 1e15 ? Long.toString(asLong) : Double.toString(v);
    }
}
