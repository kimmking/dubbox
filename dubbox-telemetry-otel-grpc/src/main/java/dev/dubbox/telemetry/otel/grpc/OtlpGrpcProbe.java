package dev.dubbox.telemetry.otel.grpc;

import dev.dubbox.core.TelemetrySink;
import dev.dubbox.core.gov.CallRecord;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OTLP/gRPC 探针：向 OTel Collector（默认 {@code 127.0.0.1:4317}）发一批指标点 + CallRecord 的 trace/log，
 * 用于真实 collector 端到端联调与回归。
 *
 * <p>用法：{@code OtlpGrpcProbe [--host 127.0.0.1] [--port 4317] [--metrics 20] [--calls 4]
 * [--service dubbox-probe] [--tls]}；输出一行 JSON 摘要。</p>
 */
public final class OtlpGrpcProbe {

    private OtlpGrpcProbe() {}

    public static void main(String[] args) throws Exception {
        String host = "127.0.0.1";
        int port = 4317;
        int metrics = 20;
        int calls = 4;
        String service = "dubbox-probe";
        boolean tls = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--host" -> host = args[++i];
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--metrics" -> metrics = Integer.parseInt(args[++i]);
                case "--calls" -> calls = Integer.parseInt(args[++i]);
                case "--service" -> service = args[++i];
                case "--tls" -> tls = true;
                default -> {
                    System.err.println("unknown option: " + args[i]);
                    System.exit(2);
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("endpoint", host + ":" + port);
        out.put("service", service);

        OtlpGrpcTelemetrySink sink = OtlpGrpcTelemetrySink.builder(host, port)
                .serviceName(service)
                .serviceVersion("0.1.0")
                .resourceAttribute("deployment.environment", "drill")
                .flushIntervalMs(0)
                .build();
        try {
            for (int i = 0; i < metrics; i++) {
                boolean denied = i % 10 == 9;
                sink.emit(denied ? TelemetrySink.POLICY_DENIED : TelemetrySink.CLIENT_DURATION,
                        denied ? "1" : "ms",
                        denied ? 1.0 : 100 + i,
                        Map.of("rpc.method", "shop.v1.OrderService/GetOrder", "status", "OK",
                                "rpc.grpc.status_code", "0"));
            }
            int exported = sink.flush();
            out.put("metrics_emitted", metrics);
            out.put("metrics_exported", exported);
            out.put("metrics_failed_exports", sink.failedExports());
        } finally {
            sink.close();
        }

        List<CallRecord> records = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (int i = 0; i < calls; i++) {
            boolean error = i % 2 == 1;
            CallRecord.Builder b = CallRecord.builder()
                    .timestampMs(now - (calls - i) * 1000L)
                    .side(i % 2 == 0 ? "client" : "server")
                    .method("shop.v1.OrderService/GetOrder")
                    .principal("spiffe://dubbox.local/ns/default/sa/conformance-client")
                    .tenant("acme")
                    .intent("drill-" + i)
                    .attempts(1)
                    .endpoint("https://127.0.0.1:19446")
                    .status(error ? "DUBBOX_RATE_LIMITED" : "OK")
                    .grpcCode(error ? 8 : 0)
                    .latencyNanos((i + 1) * 1_000_000L)
                    .requestBytes(68)
                    .requestSha256(CallTelemetryBridge.sha256Hex("probe-req-" + (i / 2)))
                    .policyId(error ? "pol-rate-limit" : "pol-default");
            records.add(b.build());
        }
        OtlpGrpcCallExporter exporter = new OtlpGrpcCallExporter(host, port, service, "0.1.0", 5000, tls);
        try {
            out.put("traces_exported", exporter.exportTraces(records));
            out.put("logs_exported", exporter.exportLogs(records));
            out.put("traces_failed_exports", exporter.failedExports());
        } finally {
            exporter.close();
        }
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> e : out.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(e.getKey()).append("\":");
            Object v = e.getValue();
            if (v instanceof Number) sb.append(v);
            else sb.append('"').append(String.valueOf(v).replace("\"", "\\\"")).append('"');
        }
        System.out.println(sb.append('}').toString());
    }
}
