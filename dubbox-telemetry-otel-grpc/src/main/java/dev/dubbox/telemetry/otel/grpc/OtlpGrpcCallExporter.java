package dev.dubbox.telemetry.otel.grpc;

import dev.dubbox.core.gov.CallRecord;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.StatusRuntimeException;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.logs.v1.LogsServiceGrpc;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.TraceServiceGrpc;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;
import io.opentelemetry.proto.resource.v1.Resource;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.ScopeSpans;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Call Ledger → OTLP Trace/Log 导出器（gRPC）：一批 {@link CallRecord} 变成 OTLP
 * {@code ExportTraceServiceRequest}（{@code TraceService/Export}）与
 * {@code ExportLogsServiceRequest}（{@code LogsService/Export}），发往 OTel Collector {@code :4317}。
 *
 * <p>失败只计 {@link #failedExports()}，不重试、不抛给数据面；成功返回导出的记录条数。
 * 同一记录的 span 与 log 共用 {@code trace_id}（request_sha256 派生）与 {@code span_id}（确定性派生）。</p>
 */
public final class OtlpGrpcCallExporter implements AutoCloseable {

    private final String serviceName;
    private final String serviceVersion;
    private final long timeoutMs;
    private final ManagedChannel channel;
    private final TraceServiceGrpc.TraceServiceBlockingStub traceStub;
    private final LogsServiceGrpc.LogsServiceBlockingStub logsStub;
    private final AtomicLong exportedSpans = new AtomicLong();
    private final AtomicLong exportedLogs = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();

    public OtlpGrpcCallExporter(String host, int port, String serviceName, String serviceVersion,
                                long timeoutMs, boolean tls) {
        this.serviceName = serviceName == null || serviceName.isBlank() ? "dubbox" : serviceName;
        this.serviceVersion = serviceVersion == null || serviceVersion.isBlank() ? "0.1.0" : serviceVersion;
        this.timeoutMs = timeoutMs <= 0 ? 5000 : timeoutMs;
        ManagedChannelBuilder<?> cb = ManagedChannelBuilder.forAddress(host, port);
        if (tls) cb.useTransportSecurity(); else cb.usePlaintext();
        this.channel = cb.build();
        this.traceStub = TraceServiceGrpc.newBlockingStub(channel);
        this.logsStub = LogsServiceGrpc.newBlockingStub(channel);
    }

    /** 导出 trace：每条 CallRecord 一个 span。@return 成功导出的条数（失败返回 0） */
    public int exportTraces(List<CallRecord> records) {
        if (records == null || records.isEmpty()) return 0;
        ExportTraceServiceRequest.Builder req = ExportTraceServiceRequest.newBuilder();
        ScopeSpans.Builder scope = ScopeSpans.newBuilder()
                .setScope(InstrumentationScope.newBuilder()
                        .setName(CallTelemetryBridge.scopeName())
                        .setVersion(CallTelemetryBridge.scopeVersion()));
        for (CallRecord r : records) {
            scope.addSpans(CallTelemetryBridge.spanOf(r, CallTelemetryBridge.traceIdOf(r), CallTelemetryBridge.spanIdOf(r)));
        }
        req.addResourceSpans(ResourceSpans.newBuilder()
                .setResource(resource())
                .addScopeSpans(scope));
        try {
            traceStub.withDeadlineAfter(timeoutMs, TimeUnit.MILLISECONDS).export(req.build());
            exportedSpans.addAndGet(records.size());
            return records.size();
        } catch (RuntimeException e) {
            failed.incrementAndGet();
            return 0;
        }
    }

    /** 导出 log：每条 CallRecord 一条 LogRecord。@return 成功导出的条数（失败返回 0） */
    public int exportLogs(List<CallRecord> records) {
        if (records == null || records.isEmpty()) return 0;
        ExportLogsServiceRequest.Builder req = ExportLogsServiceRequest.newBuilder();
        ScopeLogs.Builder scope = ScopeLogs.newBuilder()
                .setScope(InstrumentationScope.newBuilder()
                        .setName(CallTelemetryBridge.scopeName())
                        .setVersion(CallTelemetryBridge.scopeVersion()));
        for (CallRecord r : records) {
            scope.addLogRecords(CallTelemetryBridge.logOf(r, CallTelemetryBridge.traceIdOf(r), CallTelemetryBridge.spanIdOf(r)));
        }
        req.addResourceLogs(ResourceLogs.newBuilder()
                .setResource(resource())
                .addScopeLogs(scope));
        try {
            logsStub.withDeadlineAfter(timeoutMs, TimeUnit.MILLISECONDS).export(req.build());
            exportedLogs.addAndGet(records.size());
            return records.size();
        } catch (RuntimeException e) {
            failed.incrementAndGet();
            return 0;
        }
    }

    private Resource resource() {
        return Resource.newBuilder()
                .addAttributes(kv("service.name", serviceName))
                .addAttributes(kv("service.version", serviceVersion))
                .build();
    }

    private static KeyValue kv(String k, String v) {
        return KeyValue.newBuilder().setKey(k).setValue(AnyValue.newBuilder().setStringValue(v == null ? "" : v)).build();
    }

    public long exportedSpans() { return exportedSpans.get(); }
    public long exportedLogs() { return exportedLogs.get(); }
    public long failedExports() { return failed.get(); }

    @Override
    public void close() {
        channel.shutdownNow();
    }
}
