# dubbox-telemetry-otel-grpc

可选 artifact：OTLP/gRPC（`:4317`）遥测导出 + Trace/Log 桥接。与 `dubbox-telemetry-otel`（OTLP/HTTP JSON，0 第三方依赖）并列，
需要第三方 gRPC/protobuf 依赖，故独立成模块；`dubbox-core` / `codec` / `transport` 仍 0 第三方运行时依赖。

## 内容

| 类 | 作用 |
|---|---|
| `OtlpGrpcTelemetrySink` | `implements TelemetrySink, AutoCloseable`；把 `Point` 按 `(name, unit)` 聚合为 OTLP `Gauge` 经 gRPC `MetricsService/Export` 发送；`builder(host, port)` 可配 `serviceName` / `serviceVersion` / `resourceAttribute` / `flushIntervalMs` / `maxBufferedPoints` / `timeoutMs` / `useTls`；有界缓冲（满则丢新点计 `droppedPoints`）、失败只计 `failedExports` 不抛不反噬数据面 |
| `CallTelemetryBridge` | `CallRecord` → OTel `Span` / `LogRecord` 映射：`traceId` = `request_sha256` 前 32 hex；`spanId` = `sha256(request_sha256:side:status)` 前 8 字节（确定性，重放可对齐）；属性 `rpc.system=dubbox`、`rpc.service`、`rpc.method`、`rpc.dubbox.side/status/principal/tenant/intent/attempts/request_bytes/policy_id/endpoint`、`rpc.grpc.status_code`；client span `kind=CLIENT`、server span `kind=SERVER`，非 OK 状态映射为 `Status.ERROR`；log body `rpc <method> side=... status=... grpc_code=... latency_us=... attempts=... request_bytes=...`，`severity` 由状态决定 |
| `OtlpGrpcCallExporter` | 把一批 `CallRecord` 分别导出为 `ExportTraceServiceRequest` / `ExportLogsServiceRequest`；计数 `exportedSpans` / `exportedLogs` / `failedExports`；`close()` 关 channel |
| `OtlpGrpcProbe` | CLI 探针：`--host --port --metrics --calls --service --tls`；先发 N 个指标点，再发 N 次调用（client+server 成对）的 span/log，最后打印一行 JSON 汇总 |

## 依赖

`io.opentelemetry.proto:opentelemetry-proto:1.3.1-alpha` + `io.grpc:grpc-{netty-shaded,stub,protobuf,api}:1.66.0` + `com.google.protobuf:protobuf-java:3.25.4`。

版本说明：本地/aliyun 仓库没有 `1.3.0-alpha`；`1.12.0-alpha` 的 gencode 需要 protobuf 4.36.2 运行时的
`RuntimeVersion$RuntimeDomain`（与本仓库锁定的 3.25.4 不兼容，初始化即抛 `ProtobufRuntimeVersionException`），
因此锁 `otel-proto 1.3.1-alpha` + `protobuf-java 3.25.4`。

## 测试（5）

`OtlpGrpcTelemetryTest`：进程内 gRPC collector 收包

- `metricsAreExportedAsOtlpGauges`：`ExportMetricsServiceRequest` 中 gauge 点、unit、点级 attributes、resource 属性
- `boundedBufferDropsNewPointsWhenFull`：`maxBufferedPoints` 满后丢新点计 `droppedPoints`
- `unreachableCollectorIsCountedNotThrown`：端点不可达只计 `failedExports`，不抛异常
- `callRecordBridgeExportsSpanWithDerivedIdsAndStatus`：client/server span 的 traceId/spanId 派生、kind、status、attributes
- `callRecordBridgeExportsLogsCorrelatedWithSpans`：log 的 traceId/spanId 与对应 span 一致、severity 与 body

## 端到端联调

bench-host 上真实 `otel/opentelemetry-collector-contrib:0.116.1` 收包验证通过，产物与复现命令见
`p1-results/otlp-grpc-drill/`（`README.md`、`probe.out`、`collector-out.json`、`otelcol-config.yaml`）。

## 边界

- 仅 gauge（指标点都是即时值）；histogram/sum 不做聚合。
- Trace/Log 只做 `CallRecord` 映射，不接入第三方 OTel SDK（无自动埋点、无采样器、无 baggage 传播）。
- 单 channel + 阻塞 stub，失败不重试（与 `OtlpHttpTelemetrySink` 口径一致）。
