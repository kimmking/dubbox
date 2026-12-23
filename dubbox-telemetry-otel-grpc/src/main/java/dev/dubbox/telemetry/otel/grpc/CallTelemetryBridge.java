package dev.dubbox.telemetry.otel.grpc;

import com.google.protobuf.ByteString;
import dev.dubbox.core.gov.CallRecord;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.logs.v1.SeverityNumber;
import io.opentelemetry.proto.trace.v1.Span;
import io.opentelemetry.proto.trace.v1.Status;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Call Ledger → OTLP Trace/Log 桥接：把一条 {@link CallRecord} 变成
 * 一个 OTLP {@code Span}（rpc.dubbox 调用 span）与一条 OTLP {@code LogRecord}（错误/调用摘要）。
 *
 * <p>关联口径：{@code trace_id} 由 {@code request_sha256} 前 32 hex 派生——同一请求的 client / server
 * 两条 CallRecord 落到同一个 trace；{@code span_id} 随机 8 字节。错误（{@code grpc_code != 0}）时
 * span status = ERROR、日志 severity = ERROR；否则 OK / INFO。不落 payload 原文（只带哈希与元数据）。</p>
 */
public final class CallTelemetryBridge {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String SCOPE_NAME = "dubbox";
    private static final String SCOPE_VERSION = "0.1.0";

    private CallTelemetryBridge() {}

    /** trace_id：request_sha256 前 32 hex（16 字节）；无哈希时随机（非全零）。 */
    public static byte[] traceIdOf(CallRecord r) {
        String sha = r.requestSha256();
        if (sha != null && sha.length() >= 32) {
            try {
                return HexFormat.of().parseHex(sha.substring(0, 32));
            } catch (IllegalArgumentException ignored) {
                // 非法 hex 回落随机
            }
        }
        byte[] id = new byte[16];
        RANDOM.nextBytes(id);
        id[0] |= 1; // 避免全零
        return id;
    }

    /**
     * span_id：确定性派生（同一记录的 trace 与 log 必须关联到同一 span）。
     * 取 {@code sha256(request_sha256 + ":" + side + ":" + status)} 前 16 hex（8 字节，非全零）。
     */
    public static byte[] spanIdOf(CallRecord r) {
        String basis = (r.requestSha256() == null ? "" : r.requestSha256()) + ":"
                + (r.side() == null ? "" : r.side()) + ":" + (r.status() == null ? "" : r.status());
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(basis.getBytes(StandardCharsets.UTF_8));
            byte[] id = new byte[8];
            System.arraycopy(d, 0, id, 0, 8);
            id[0] |= 1;
            return id;
        } catch (Exception e) {
            byte[] id = new byte[8];
            RANDOM.nextBytes(id);
            id[0] |= 1;
            return id;
        }
    }

    /** 调用元数据属性（指标/span/log 共用同一组键，便于按 trace 或 ledger 交叉查询）。 */
    public static Map<String, String> attributesOf(CallRecord r) {
        Map<String, String> a = new LinkedHashMap<>();
        a.put("rpc.system", "dubbox");
        putIf(a, "rpc.service", serviceOf(r.method()));
        putIf(a, "rpc.method", r.method());
        putIf(a, "rpc.dubbox.side", r.side());
        putIf(a, "rpc.dubbox.status", r.status());
        a.put("rpc.grpc.status_code", String.valueOf(r.grpcCode()));
        putIf(a, "rpc.dubbox.principal", r.principal());
        putIf(a, "rpc.dubbox.tenant", r.tenant());
        putIf(a, "rpc.dubbox.intent", r.intent());
        a.put("rpc.dubbox.attempts", String.valueOf(r.attempts()));
        a.put("rpc.dubbox.request_bytes", String.valueOf(r.requestBytes()));
        putIf(a, "rpc.dubbox.policy_id", r.policyId());
        putIf(a, "rpc.dubbox.budget_id", r.budgetId());
        putIf(a, "rpc.dubbox.endpoint", r.endpoint());
        putIf(a, "rpc.dubbox.schema_hash", r.schemaHash());
        return a;
    }

    public static Span spanOf(CallRecord r, byte[] traceId, byte[] spanId) {
        long endNanos = r.timestampMs() * 1_000_000L;
        long startNanos = Math.max(0, endNanos - Math.max(0, r.latencyNanos()));
        boolean error = r.grpcCode() != 0;
        Span.Builder b = Span.newBuilder()
                .setTraceId(ByteString.copyFrom(traceId))
                .setSpanId(ByteString.copyFrom(spanId))
                .setName(r.method() == null ? "unknown" : r.method())
                .setKind("client".equalsIgnoreCase(r.side()) ? Span.SpanKind.SPAN_KIND_CLIENT : Span.SpanKind.SPAN_KIND_SERVER)
                .setStartTimeUnixNano(startNanos)
                .setEndTimeUnixNano(endNanos)
                .setStatus(Status.newBuilder()
                        .setCode(error ? Status.StatusCode.STATUS_CODE_ERROR : Status.StatusCode.STATUS_CODE_OK)
                        .setMessage(r.status() == null ? "" : r.status()));
        for (Map.Entry<String, String> e : attributesOf(r).entrySet()) b.addAttributes(kv(e.getKey(), e.getValue()));
        return b.build();
    }

    public static LogRecord logOf(CallRecord r, byte[] traceId, byte[] spanId) {
        boolean error = r.grpcCode() != 0;
        long ts = r.timestampMs() * 1_000_000L;
        String body = "rpc " + r.method() + " side=" + r.side() + " status=" + r.status()
                + " grpc_code=" + r.grpcCode() + " latency_us=" + (r.latencyNanos() / 1000)
                + " attempts=" + r.attempts() + " request_bytes=" + r.requestBytes();
        LogRecord.Builder b = LogRecord.newBuilder()
                .setTimeUnixNano(ts)
                .setObservedTimeUnixNano(ts)
                .setSeverityNumber(error ? SeverityNumber.SEVERITY_NUMBER_ERROR : SeverityNumber.SEVERITY_NUMBER_INFO)
                .setSeverityText(error ? "ERROR" : "INFO")
                .setBody(AnyValue.newBuilder().setStringValue(body))
                .setTraceId(ByteString.copyFrom(traceId))
                .setSpanId(ByteString.copyFrom(spanId));
        for (Map.Entry<String, String> e : attributesOf(r).entrySet()) b.addAttributes(kv(e.getKey(), e.getValue()));
        return b.build();
    }

    static KeyValue kv(String k, String v) {
        return KeyValue.newBuilder().setKey(k).setValue(AnyValue.newBuilder().setStringValue(v == null ? "" : v)).build();
    }

    static String scopeName() { return SCOPE_NAME; }

    static String scopeVersion() { return SCOPE_VERSION; }

    private static String serviceOf(String method) {
        if (method == null) return null;
        String m = method.startsWith("/") ? method.substring(1) : method;
        int slash = m.lastIndexOf('/');
        return slash <= 0 ? null : m.substring(0, slash);
    }

    private static void putIf(Map<String, String> a, String k, String v) {
        if (v != null && !v.isEmpty()) a.put(k, v);
    }

    /** 测试与探针用：把字符串哈希成 64 位 hex（与内核 request_sha256 同形）。 */
    static String sha256Hex(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
