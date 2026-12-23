package dev.dubbox.telemetry.otel.grpc;

import dev.dubbox.core.TelemetrySink;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.StatusRuntimeException;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.collector.metrics.v1.MetricsServiceGrpc;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.metrics.v1.Gauge;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.metrics.v1.NumberDataPoint;
import io.opentelemetry.proto.metrics.v1.ResourceMetrics;
import io.opentelemetry.proto.metrics.v1.ScopeMetrics;
import io.opentelemetry.proto.resource.v1.Resource;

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
 * OTLP/gRPC 指标导出器（{@code :4317} 形态）：与 {@code OtlpHttpTelemetrySink} 同语义——
 * emit 入队无锁、后台 daemon 线程按 {@code flushIntervalMs} 批量导出、有界缓冲（满了丢新点计数）、
 * 导出失败只计 {@link #failedExports()}，不重试、不阻塞热路径。
 *
 * <p>指标点统一用 OTLP {@code gauge}（{@code NumberDataPoint.as_double}）；resource 带
 * {@code service.name}/{@code service.version}；scope {@code dubbox 0.1.0}。
 * gRPC 通道：默认明文（本地 collector / sidecar 常见形态），{@link Builder#useTls(boolean)} 可切 TLS。</p>
 */
public final class OtlpGrpcTelemetrySink implements TelemetrySink, AutoCloseable {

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

    private final String host;
    private final int port;
    private final String serviceName;
    private final String serviceVersion;
    private final Map<String, String> resourceAttributes;
    private final int maxBufferedPoints;
    private final long timeoutMs;
    private final ManagedChannel channel;
    private final MetricsServiceGrpc.MetricsServiceBlockingStub stub;
    private final ConcurrentLinkedQueue<Point> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger buffered = new AtomicInteger();
    private final AtomicLong exported = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final ScheduledExecutorService scheduler;
    private volatile boolean closed;

    private OtlpGrpcTelemetrySink(Builder b) {
        this.host = b.host;
        this.port = b.port;
        this.serviceName = b.serviceName;
        this.serviceVersion = b.serviceVersion;
        this.resourceAttributes = Map.copyOf(b.resourceAttributes);
        this.maxBufferedPoints = b.maxBufferedPoints;
        this.timeoutMs = b.timeoutMs;
        ManagedChannelBuilder<?> cb = ManagedChannelBuilder.forAddress(host, port);
        if (b.tls) cb.useTransportSecurity(); else cb.usePlaintext();
        this.channel = cb.build();
        this.stub = MetricsServiceGrpc.newBlockingStub(channel);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "dubbox-otel-grpc-export");
            t.setDaemon(true);
            return t;
        });
        if (b.flushIntervalMs > 0) {
            scheduler.scheduleWithFixedDelay(this::safeFlush, b.flushIntervalMs, b.flushIntervalMs,
                    TimeUnit.MILLISECONDS);
        }
    }

    public static Builder builder(String host, int port) {
        return new Builder(host, port);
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
     * 同步导出当前缓冲的全部指标点（单批不超过 4096 点）。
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
        ExportMetricsServiceRequest req = encode(batch);
        try {
            stub.withDeadlineAfter(timeoutMs, TimeUnit.MILLISECONDS).export(req);
            exported.addAndGet(batch.size());
            return batch.size();
        } catch (RuntimeException e) {
            failed.incrementAndGet();
            return 0;
        }
    }

    ExportMetricsServiceRequest encode(List<Point> batch) {
        Resource.Builder res = Resource.newBuilder();
        res.addAttributes(kv("service.name", serviceName));
        res.addAttributes(kv("service.version", serviceVersion));
        for (Map.Entry<String, String> e : resourceAttributes.entrySet()) {
            res.addAttributes(kv(e.getKey(), e.getValue()));
        }
        // 按 (name, unit) 分组聚合成 gauge
        Map<String, List<Point>> groups = new LinkedHashMap<>();
        for (Point p : batch) groups.computeIfAbsent(p.name + "\u0000" + p.unit, k -> new ArrayList<>()).add(p);
        ScopeMetrics.Builder scope = ScopeMetrics.newBuilder()
                .setScope(InstrumentationScope.newBuilder().setName("dubbox").setVersion("0.1.0"));
        for (List<Point> pts : groups.values()) {
            Point first = pts.get(0);
            Gauge.Builder gauge = Gauge.newBuilder();
            for (Point p : pts) {
                NumberDataPoint.Builder dp = NumberDataPoint.newBuilder()
                        .setTimeUnixNano(p.timeNanos)
                        .setAsDouble(p.value);
                for (Map.Entry<String, String> a : p.attributes.entrySet()) {
                    dp.addAttributes(kv(a.getKey(), a.getValue()));
                }
                gauge.addDataPoints(dp);
            }
            scope.addMetrics(Metric.newBuilder()
                    .setName(first.name)
                    .setUnit(first.unit)
                    .setGauge(gauge));
        }
        return ExportMetricsServiceRequest.newBuilder()
                .addResourceMetrics(ResourceMetrics.newBuilder()
                        .setResource(res)
                        .addScopeMetrics(scope))
                .build();
    }

    private static KeyValue kv(String k, String v) {
        return KeyValue.newBuilder().setKey(k).setValue(AnyValue.newBuilder().setStringValue(v == null ? "" : v)).build();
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
        for (int i = 0; i < 4 && buffered.get() > 0; i++) {
            if (flush() == 0) break;
        }
        channel.shutdownNow();
    }

    public static final class Builder {
        private final String host;
        private final int port;
        private String serviceName = "dubbox";
        private String serviceVersion = "0.1.0";
        private final Map<String, String> resourceAttributes = new LinkedHashMap<>();
        private long flushIntervalMs = 1000;
        private int maxBufferedPoints = 10_000;
        private long timeoutMs = 5000;
        private boolean tls = false;

        private Builder(String host, int port) {
            if (host == null || host.isBlank()) throw new IllegalArgumentException("OTLP gRPC host required");
            this.host = host;
            this.port = port;
        }

        public Builder serviceName(String v) { if (v != null && !v.isBlank()) this.serviceName = v; return this; }
        public Builder serviceVersion(String v) { if (v != null && !v.isBlank()) this.serviceVersion = v; return this; }
        public Builder resourceAttribute(String k, String v) { this.resourceAttributes.put(k, v); return this; }
        public Builder flushIntervalMs(long v) { this.flushIntervalMs = Math.max(0, v); return this; }
        public Builder maxBufferedPoints(int v) { this.maxBufferedPoints = Math.max(1, v); return this; }
        public Builder timeoutMs(long v) { this.timeoutMs = Math.max(1, v); return this; }
        public Builder useTls(boolean v) { this.tls = v; return this; }

        public OtlpGrpcTelemetrySink build() {
            return new OtlpGrpcTelemetrySink(this);
        }
    }
}
