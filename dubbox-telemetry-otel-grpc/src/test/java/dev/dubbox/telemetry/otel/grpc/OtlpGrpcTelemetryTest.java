package dev.dubbox.telemetry.otel.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.dubbox.core.TelemetrySink;
import dev.dubbox.core.gov.CallRecord;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceResponse;
import io.opentelemetry.proto.collector.logs.v1.LogsServiceGrpc;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceResponse;
import io.opentelemetry.proto.collector.metrics.v1.MetricsServiceGrpc;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceResponse;
import io.opentelemetry.proto.collector.trace.v1.TraceServiceGrpc;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.metrics.v1.NumberDataPoint;
import io.opentelemetry.proto.trace.v1.Span;
import io.opentelemetry.proto.trace.v1.Status;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * OTLP/gRPC 导出端到端：进程内 gRPC server 扮演 OTel Collector（Metrics/Trace/Logs 三个服务），
 * 断言 protobuf 请求内容（resource / scope / gauge / span / log record）。
 */
class OtlpGrpcTelemetryTest {

    static final class MetricsCollector extends MetricsServiceGrpc.MetricsServiceImplBase {
        final List<ExportMetricsServiceRequest> requests = new CopyOnWriteArrayList<>();

        @Override public void export(ExportMetricsServiceRequest req, StreamObserver<ExportMetricsServiceResponse> resp) {
            requests.add(req);
            resp.onNext(ExportMetricsServiceResponse.getDefaultInstance());
            resp.onCompleted();
        }
    }

    static final class TraceCollector extends TraceServiceGrpc.TraceServiceImplBase {
        final List<ExportTraceServiceRequest> requests = new CopyOnWriteArrayList<>();

        @Override public void export(ExportTraceServiceRequest req, StreamObserver<ExportTraceServiceResponse> resp) {
            requests.add(req);
            resp.onNext(ExportTraceServiceResponse.getDefaultInstance());
            resp.onCompleted();
        }
    }

    static final class LogCollector extends LogsServiceGrpc.LogsServiceImplBase {
        final List<ExportLogsServiceRequest> requests = new CopyOnWriteArrayList<>();

        @Override public void export(ExportLogsServiceRequest req, StreamObserver<ExportLogsServiceResponse> resp) {
            requests.add(req);
            resp.onNext(ExportLogsServiceResponse.getDefaultInstance());
            resp.onCompleted();
        }
    }

    private static Server server;
    private static int port;
    private static MetricsCollector metrics;
    private static TraceCollector traces;
    private static LogCollector logs;

    @BeforeAll static void start() throws Exception {
        metrics = new MetricsCollector();
        traces = new TraceCollector();
        logs = new LogCollector();
        server = ServerBuilder.forPort(0).addService(metrics).addService(traces).addService(logs).build().start();
        port = server.getPort();
    }

    @AfterAll static void stop() {
        if (server != null) server.shutdownNow();
    }

    private static CallRecord record(boolean error, String sha, String side) {
        return CallRecord.builder()
                .timestampMs(1_700_000_000_000L)
                .side(side)
                .method("shop.v1.OrderService/GetOrder")
                .principal("spiffe://dubbox.local/ns/default/sa/client")
                .tenant("acme")
                .intent("task-1")
                .attempts(1)
                .endpoint("https://127.0.0.1:19446")
                .status(error ? "DUBBOX_RATE_LIMITED" : "OK")
                .grpcCode(error ? 8 : 0)
                .latencyNanos(1_500_000L)
                .requestBytes(68)
                .requestSha256(sha)
                .policyId("pol-1")
                .build();
    }

    @Test void metricsAreExportedAsOtlpGauges() {
        metrics.requests.clear();
        OtlpGrpcTelemetrySink sink = OtlpGrpcTelemetrySink.builder("127.0.0.1", port)
                .serviceName("dubbox-test").serviceVersion("0.1.0")
                .resourceAttribute("deployment.environment", "test")
                .flushIntervalMs(0).build();
        try {
            sink.emit(TelemetrySink.CLIENT_DURATION, "ms", 120.5, Map.of("rpc.method", "m1", "status", "OK"));
            sink.emit(TelemetrySink.CLIENT_DURATION, "ms", 130.5, Map.of("rpc.method", "m1", "status", "OK"));
            sink.emit(TelemetrySink.POLICY_DENIED, "1", 1.0, Map.of("rpc.method", "m1"));
            assertEquals(3, sink.flush());
            assertEquals(3, sink.exportedPoints());
            assertEquals(0, sink.failedExports());
        } finally {
            sink.close();
        }
        assertEquals(1, metrics.requests.size());
        ExportMetricsServiceRequest req = metrics.requests.get(0);
        assertEquals(1, req.getResourceMetricsCount());
        var rm = req.getResourceMetrics(0);
        Map<String, String> resAttrs = attrs(rm.getResource().getAttributesList());
        assertEquals("dubbox-test", resAttrs.get("service.name"));
        assertEquals("test", resAttrs.get("deployment.environment"));
        var sm = rm.getScopeMetrics(0);
        assertEquals("dubbox", sm.getScope().getName());
        assertEquals(2, sm.getMetricsCount());
        Metric duration = sm.getMetrics(0);
        assertEquals(TelemetrySink.CLIENT_DURATION, duration.getName());
        assertEquals("ms", duration.getUnit());
        assertEquals(2, duration.getGauge().getDataPointsCount());
        NumberDataPoint dp = duration.getGauge().getDataPoints(0);
        assertEquals(120.5, dp.getAsDouble(), 1e-9);
        assertTrue(dp.getTimeUnixNano() > 0);
        assertEquals("m1", attrs(dp.getAttributesList()).get("rpc.method"));
        Metric denied = sm.getMetrics(1);
        assertEquals(TelemetrySink.POLICY_DENIED, denied.getName());
        assertEquals(1.0, denied.getGauge().getDataPoints(0).getAsDouble(), 1e-9);
    }

    @Test void boundedBufferDropsNewPointsWhenFull() {
        metrics.requests.clear();
        OtlpGrpcTelemetrySink sink = OtlpGrpcTelemetrySink.builder("127.0.0.1", port)
                .flushIntervalMs(0).maxBufferedPoints(2).build();
        try {
            sink.emit("m", "1", 1, Map.of());
            sink.emit("m", "1", 2, Map.of());
            sink.emit("m", "1", 3, Map.of());
            assertEquals(1, sink.droppedPoints());
            assertEquals(2, sink.bufferedPoints());
            assertEquals(2, sink.flush());
            assertEquals(0, sink.bufferedPoints());
        } finally {
            sink.close();
        }
        assertEquals(1, metrics.requests.size());
        assertEquals(2, metrics.requests.get(0).getResourceMetrics(0).getScopeMetrics(0).getMetrics(0).getGauge().getDataPointsCount());
    }

    @Test void unreachableCollectorIsCountedNotThrown() throws Exception {
        int deadPort;
        try (ServerSocket s = new ServerSocket(0)) { deadPort = s.getLocalPort(); }
        OtlpGrpcTelemetrySink sink = OtlpGrpcTelemetrySink.builder("127.0.0.1", deadPort)
                .flushIntervalMs(0).timeoutMs(500).build();
        try {
            sink.emit("m", "1", 1, Map.of());
            assertEquals(0, sink.flush());
            assertEquals(1, sink.failedExports());
            assertEquals(0, sink.exportedPoints());
        } finally {
            sink.close();
        }
        OtlpGrpcCallExporter exporter = new OtlpGrpcCallExporter("127.0.0.1", deadPort, "s", "0.1.0", 500, false);
        try {
            CallRecord r = record(false, CallTelemetryBridge.sha256Hex("x"), "client");
            assertEquals(0, exporter.exportTraces(List.of(r)));
            assertEquals(0, exporter.exportLogs(List.of(r)));
            assertEquals(2, exporter.failedExports());
        } finally {
            exporter.close();
        }
    }

    @Test void callRecordBridgeExportsSpanWithDerivedIdsAndStatus() {
        traces.requests.clear();
        String sha = CallTelemetryBridge.sha256Hex("req-42");
        CallRecord ok = record(false, sha, "client");
        CallRecord err = record(true, sha, "server");
        OtlpGrpcCallExporter exporter = new OtlpGrpcCallExporter("127.0.0.1", port, "dubbox-test", "0.1.0", 3000, false);
        try {
            assertEquals(2, exporter.exportTraces(List.of(ok, err)));
            assertEquals(2, exporter.exportedSpans());
            assertEquals(0, exporter.failedExports());
        } finally {
            exporter.close();
        }
        assertEquals(1, traces.requests.size());
        var rs = traces.requests.get(0).getResourceSpans(0);
        assertEquals("dubbox-test", attrs(rs.getResource().getAttributesList()).get("service.name"));
        var ss = rs.getScopeSpans(0);
        assertEquals("dubbox", ss.getScope().getName());
        assertEquals(2, ss.getSpansCount());

        Span s0 = ss.getSpans(0);
        Span s1 = ss.getSpans(1);
        // trace_id 由 request_sha256 前 32 hex 派生；client/server 同一请求 → 同 trace
        assertEquals(sha.substring(0, 32), hex(s0.getTraceId().toByteArray()));
        assertEquals(hex(s0.getTraceId().toByteArray()), hex(s1.getTraceId().toByteArray()));
        // span_id 确定性派生且 client/server 不同
        assertFalse(hex(s0.getSpanId().toByteArray()).equals(hex(s1.getSpanId().toByteArray())));
        assertEquals("shop.v1.OrderService/GetOrder", s0.getName());
        assertEquals(Span.SpanKind.SPAN_KIND_CLIENT, s0.getKind());
        assertEquals(Span.SpanKind.SPAN_KIND_SERVER, s1.getKind());
        assertEquals(1_500_000L, s0.getEndTimeUnixNano() - s0.getStartTimeUnixNano());
        Map<String, String> a0 = attrs(s0.getAttributesList());
        assertEquals("dubbox", a0.get("rpc.system"));
        assertEquals("shop.v1.OrderService", a0.get("rpc.service"));
        assertEquals("shop.v1.OrderService/GetOrder", a0.get("rpc.method"));
        assertEquals("client", a0.get("rpc.dubbox.side"));
        assertEquals("0", a0.get("rpc.grpc.status_code"));
        assertEquals("spiffe://dubbox.local/ns/default/sa/client", a0.get("rpc.dubbox.principal"));
        assertEquals(Status.StatusCode.STATUS_CODE_OK, s0.getStatus().getCode());
        assertEquals(Status.StatusCode.STATUS_CODE_ERROR, s1.getStatus().getCode());
        assertEquals("DUBBOX_RATE_LIMITED", s1.getStatus().getMessage());
        assertEquals("8", attrs(s1.getAttributesList()).get("rpc.grpc.status_code"));
    }

    @Test void callRecordBridgeExportsLogsCorrelatedWithSpans() {
        logs.requests.clear();
        String sha = CallTelemetryBridge.sha256Hex("req-7");
        CallRecord ok = record(false, sha, "client");
        CallRecord err = record(true, sha, "server");
        OtlpGrpcCallExporter exporter = new OtlpGrpcCallExporter("127.0.0.1", port, "dubbox-test", "0.1.0", 3000, false);
        try {
            assertEquals(2, exporter.exportLogs(List.of(ok, err)));
            assertEquals(2, exporter.exportedLogs());
        } finally {
            exporter.close();
        }
        assertEquals(1, logs.requests.size());
        var rl = logs.requests.get(0).getResourceLogs(0);
        var sl = rl.getScopeLogs(0);
        assertEquals(2, sl.getLogRecordsCount());
        var l0 = sl.getLogRecords(0);
        var l1 = sl.getLogRecords(1);
        assertEquals(9, l0.getSeverityNumberValue());  // INFO
        assertEquals(17, l1.getSeverityNumberValue()); // ERROR
        assertEquals("INFO", l0.getSeverityText());
        assertEquals("ERROR", l1.getSeverityText());
        assertTrue(l0.getBody().getStringValue().contains("status=OK"), l0.getBody().getStringValue());
        assertTrue(l1.getBody().getStringValue().contains("DUBBOX_RATE_LIMITED"), l1.getBody().getStringValue());
        // 与 span 关联：trace_id / span_id 一致
        assertEquals(hex(CallTelemetryBridge.traceIdOf(err)), hex(l1.getTraceId().toByteArray()));
        assertEquals(hex(CallTelemetryBridge.spanIdOf(err)), hex(l1.getSpanId().toByteArray()));
        assertEquals("dubbox", sl.getScope().getName());
    }

    private static Map<String, String> attrs(List<io.opentelemetry.proto.common.v1.KeyValue> list) {
        Map<String, String> m = new java.util.LinkedHashMap<>();
        for (var kv : list) m.put(kv.getKey(), kv.getValue().getStringValue());
        return m;
    }

    private static String hex(byte[] b) {
        return java.util.HexFormat.of().formatHex(b);
    }
}
