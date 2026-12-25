# OTLP/gRPC 端到端联调（bench-host 测试机，真实 OTel Collector）

日期：2026-12-23 · 机器：bench-host（Linux x86_64，32 核，Java 21，Docker 29）
Collector：`otel/opentelemetry-collector-contrib:0.116.1`（容器 `dubbox-otelcol`，配置见 `otelcol-config.yaml`：
OTLP receiver gRPC `:4317` / HTTP `:4318`，三管道 metrics/traces/logs 均走 `debug` + `file` exporter，落盘 `/tmp/otel/out.json`）

## 结果

| 项 | 值 | 来源 |
|---|---|---|
| probe 输出 | `metrics_emitted=20, metrics_exported=20, metrics_failed_exports=0, traces_exported=4, logs_exported=4, traces_failed_exports=0` | `probe.out` |
| Collector 收到 | 3 个 batch：`resourceMetrics` / `resourceSpans` / `resourceLogs` | `collector-out.json` |
| Metrics | `rpc.dubbox.client.duration`（unit=ms，gauge，18 点）+ `rpc.dubbox.policy.denied`（unit=1，gauge，2 点）；resource：`service.name=dubbox-probe`、`service.version=0.1.0`、`deployment.environment=drill`；scope `dubbox@0.1.0` | 同上 |
| Spans | 4 条（2 client kind=3 status code=1 OK + 2 server kind=2 status code=2 ERROR `DUBBOX_RATE_LIMITED`），同一次调用的 client/server 共享 `traceId`（由 `request_sha256` 前 32 hex 派生），`spanId` 确定性派生（`sha256(request_sha256:side:status)` 前 8 字节）；属性含 `rpc.system=dubbox`、`rpc.service`、`rpc.method`、`rpc.dubbox.side/status/principal/tenant/intent/attempts/request_bytes/policy_id/endpoint`、`rpc.grpc.status_code` | 同上 |
| Logs | 4 条（INFO/ERROR 交替），body `rpc shop.v1.OrderService/GetOrder side=... status=... grpc_code=... latency_us=... attempts=... request_bytes=...`；每条 log 的 `traceId`/`spanId` 与对应 span 一致 | 同上 |
| 重跑一致性 | 清空输出重启容器后重跑同一命令，`collector-out.json` 大小与内容完全一致（15,636 字节），probe 输出逐字段相同 | 两次运行 |

## 原始文件

- `probe.out`：`OtlpGrpcProbe` stdout（单行 JSON）
- `collector-out.json`：Collector file exporter 输出（JSON Lines，3 行 = 3 个导出 batch）
- `otelcol-config.yaml`：Collector 配置

## 复现

```bash
# 1) bench-host 上起 collector
docker run -d --name dubbox-otelcol -p 4317:4317 -p 4318:4318 \
  -v /root/otel/config.yaml:/etc/otelcol-contrib/config.yaml \
  -v /tmp/otel:/tmp/otel otel/opentelemetry-collector-contrib:0.116.1

# 2) 仓库同步到 bench-host 后构建 classpath
mvn -B -pl dubbox-telemetry-otel-grpc -am install -DskipTests
mvn -B -pl dubbox-telemetry-otel-grpc dependency:build-classpath -Dmdep.outputFile=/tmp/cp-grpc.txt

# 3) 跑 probe
CP=$(cat /tmp/cp-grpc.txt)
java -cp "dubbox-telemetry-otel-grpc/target/classes:$CP" \
  dev.dubbox.telemetry.otel.grpc.OtlpGrpcProbe \
  --host 127.0.0.1 --port 4317 --metrics 20 --calls 4 --service dubbox-probe

# 4) 看 Collector 收到的数据
cat /tmp/otel/out.json
```

注：file exporter 以 append 方式写，重复运行会累积；要拿单次干净输出需先 `rm -f /tmp/otel/out.json && docker restart dubbox-otelcol`。
