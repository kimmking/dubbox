# P1 生产就绪 — 治理执行点 + xDS delta 策略客户端（2026-12-22）

**结论**：P1 中可在本仓库闭环的两块已完成并实测通过——
**P1.1 内核治理执行点**（Resolver + 3 均衡器 + PolicyCache LKG + RetryBudget + SPIFFE principal 注入 + Call Ledger + 遥测）与
**P1.2 xDS delta 策略客户端**（可选 artifact `dubbox-resolver-xds`，对 E5 Go 控制面完成 v1→v2→stale NACK、LKG 重启恢复、`kill -9` 控制面后 fail-static）。
全量 **80 个测试**（含 P1.3 / P1.4 / P1.5 / P2.7 流式新增；全 reactor 140）在 Java 21 与 Java 17 运行时均通过（0 失败）。
P1 退出条件中的「3 个内部服务影子流量 2 周」需要真实业务环境，尚未执行；其余可离线验证项已闭环。

**P1.5 补丁（2026-12-23）**：OTLP/gRPC（`:4317`）形态 + Trace/Log 桥接（可选模块 `dubbox-telemetry-otel-grpc`），
并在 bench-host 上用真实 `otel/opentelemetry-collector-contrib:0.116.1` 完成端到端联调（metrics 20 点 / spans 4 / logs 4 全部落盘，
`traces_failed_exports=0`，产物 `p1-results/otlp-grpc-drill/`）。
**P1.4 补丁（2026-12-23）**：OTLP/HTTP JSON 指标导出器（可选模块 `dubbox-telemetry-otel`，仅 JDK），补上 P1 里最后一个可离线闭环的可观测缺口。
**P1.3 补丁（2026-12-23）**：上一轮遗留的两项已闭环——xDS **EDS 端点解析**（`XdsEndpointClient`，delta EDS/ClusterLoadAssignment）
与**策略字段执行语义**（spec 0.3 的两个新语义码 `DUBBOX_MESSAGE_TOO_LARGE` / `DUBBOX_RATE_LIMITED`，数据面执行 `max_message_bytes` / `max_qps_per_principal`）。
全量测试 **66 个**（core 40 + codec 5 + transport 18 + xds 3），Java 17 与 21 运行时均通过。

## 1. P1 清单逐项状态

| P1 交付项 | 状态 | 落点 | 实测/说明 |
|---|---|---|---|
| mTLS / SPIFFE | ✅ 已实现 | `H2Server` 强制 `setNeedClientAuth(true)`；`SpiffePrincipals` 从对端证书 SAN URI(type 6) 取 `spiffe://…` 写入 `CallContext`（不信任应用层 header，客户端自设仍被 `DUBBOX_PRINCIPAL_CLIENT_SUPPLIED` 拒绝） | 治理集成测试：handler 看到的 principal = `spiffe://dubbox.local/ns/default/sa/conformance-client`；Call Ledger 落该值 |
| retry budget | ✅ 已实现 | `RetryBudget`：10×1s 滑动窗口，`retries+1 ≤ calls×ratio`（默认 10%，策略可覆盖）；`GovernedClient` 仅对 `error.retryable() && 安全方法或带幂等键的写 && grpc 码在策略 retryableCodes` 重试，全抖动退避，受 deadline 约束 | 单测：10 次调用换 1 次重试、窗口滑出、运行时 ratio 更新；集成：Flaky 服务前 2 次 UNAVAILABLE，客户端第 3 次成功（attempts=3，server ledger 2×UNAVAILABLE + 1×OK） |
| xDS policy（delta）+ LKG | ✅ 已实现 | `PolicyCache`（版本严格递增、stale 拒绝计数、Properties LKG 原子写盘/重启加载/损坏回落默认）；可选模块 `dubbox-resolver-xds` 的 `XdsPolicyClient`（ADS `DeltaAggregatedResources`、resource `default`、type URL `dubbox.policy.v1.DubboxPolicy`、ACK/NACK error_detail） | bench-host 上对 E5 Go 控制面实测：v1→v2 热更新、stale v1 被 NACK（`stale policy version 1 (current 2)`）、LKG 落盘 version=2、重启静态读取 version=2；`kill -9` 控制面后保持 v2 并后台重连（reconnects=4） |
| xDS resolver（endpoints） | ✅ 已实现（P1.3） | 可选模块 `dubbox-resolver-xds` 的 `XdsEndpointClient implements Resolver`：delta ADS 订阅 `type.googleapis.com/envoy.config.endpoint.v3.ClusterLoadAssignment`，资源名 = 服务名；CLA → `EndpointSet`（locality.zone → zone、端点/局部权重、UNHEALTHY/DEGRADED/TIMEOUT → 不健康、socket address → `https://host:port`）；版本严格递增（stale NACK）、断连保持 LKG 并按 `initial_resource_versions` 续传、`removed_resources` 清空端点（下线语义，不保留 LKG） | `XdsEndpointClientTest` 2 个测试：v1 三端点（zone/权重/健康映射）→ v2 单端点 → stale v1 NACK 保持 v2 → removed 清空端点，ACK≥3；并作为 Resolver 驱动 `GovernedClient`，v2 更新后调用自动切到新端点 |
| Call Ledger | ✅ 已实现 | `CallRecord` + `JsonlCallLedger`；client（GovernedClient）与 server（H2Server）双端记录：method、principal、tenant、intent、delegation_sha256、schema_hash、budget_id、attempts、endpoint、status、grpc_code、latency_us、request_bytes、request_sha256、policy_id；**不落 payload 原文** | 集成测试逐字段断言；`request_sha256` 与请求体 SHA-256 一致；`delegation_sha256` 为委派链哈希；JSON 中无 payload 字段 |
| OTel 可观测 | ✅ 已实现（含 P1.4 / P1.5 导出） | `TelemetrySink`（只发射、不阻塞热路径）+ `JsonlTelemetrySink`；指标名按 OTel 语义：`rpc.dubbox.client.duration`、`rpc.dubbox.server.duration`、`rpc.dubbox.retry.budget.remaining`、`rpc.dubbox.budget.exhausted`、`rpc.dubbox.policy.denied`、`rpc.dubbox.rate.limited`、`rpc.dubbox.message.too.large`（属性 `rpc.method`、`status`、`rpc.grpc.status_code`）；可选模块 `dubbox-telemetry-otel` 的 `OtlpHttpTelemetrySink`：OTLP/HTTP JSON（`ExportMetricsServiceRequest`，`/v1/metrics`，仅 JDK HttpClient，0 第三方依赖），emit 入队无锁、后台 daemon 线程按 `flushIntervalMs` 批量导出；可选模块 `dubbox-telemetry-otel-grpc`：`OtlpGrpcTelemetrySink`（OTLP/gRPC `:4317` gauge）+ `CallTelemetryBridge` / `OtlpGrpcCallExporter`（`CallRecord` → Span/Log，traceId 由 `request_sha256` 前 32 hex 派生、spanId 确定性派生，client/server 同 trace，log 与 span 同 traceId/spanId） | 集成测试断言七类指标均发射；`OtlpHttpTelemetrySinkTest` 4 测试：真实 `HttpServer` 收包核对 `resourceMetrics`/`resource.attributes`（service.name）/`scopeMetrics`/`gauge.dataPoints`/`timeUnixNano` 字符串/`asDouble`/点级 attributes、周期 flush、端点不可达只计数不抛（`failedExports=1`）、有界缓冲丢弃计数（`maxBufferedPoints=2` → `droppedPoints=1`）；导出样例用 Python `json.load` 验证为合法 JSON；`OtlpGrpcTelemetryTest` 5 测试：进程内 gRPC collector 收包核对 gauge/unit/attributes/resource、有界缓冲丢弃、不可达只计 `failedExports`、span 派生 ID 与状态（client CLIENT/OK、server SERVER/ERROR）、log 与 span 关联；bench-host 真实 `otelcol-contrib 0.116.1` 联调：20 指标点（18 duration + 2 policy.denied）、4 spans、4 logs 全部落盘，`metrics_failed_exports=0`、`traces_failed_exports=0`（`p1-results/otlp-grpc-drill/`） |
| 安全默认（mTLS） | ✅ | TLS 1.3 + ALPN h2 + 必选客户端证书；明文仅测试/loopback 显式构造 | Conformance 10 测试 + Governance 5 测试均在 mTLS 下通过 |

## 2. 端到端实测（bench-host，xDS delta 演练）

控制面：`experiments/e5-xds` 的 Go 控制面（`GOOS=linux GOARCH=amd64` 交叉编译后在 bench-host 本机运行，`127.0.0.1:50061`，`-step 800ms` 下发 v1→v2→stale v1）。客户端：`dev.dubbox.xds.XdsPolicyProbe`（Java 21，grpc-netty-shaded + controlplane api）。

| 演练 | 结果 | 关键输出 |
|---|---|---|
| 正常热更新 | ✅ | `EVENT version=1 retry=0.1 max_bytes=4194304` → `EVENT version=2 retry=0.25 max_bytes=2097152`；`RESULT`：`version=2, refund_denied=true, refund_policy_id="pol-deny-refund-2026-12", stale_rejected=1, updates=2, acks=2, nacks=1, transitions=2` |
| 控制面日志 | ✅ | `ACK ... nonce=n-1-v1 err=""`、`ACK ... nonce=n-2-v2 err=""`、`ACK ... nonce=n-3-stale-v1 err="stale policy version 1 (current 2)"`（Go 控制面把所有请求都记为 ACK，error_detail 即 NACK 原因） |
| LKG 重启恢复 | ✅ | `-static` 读取 `policy.lkg`：`version=2, retry_budget_ratio=0.25, max_message_bytes=2097152, refund_denied=true, refund_policy_id=pol-deny-refund-2026-12` |
| 控制面 `kill -9` | ✅ | 下发 v1/v2/stale 后 2.2s 杀控制面（SIGKILL）；探针结束仍为 `version=2`、`refund_denied=true`、`stale_rejected=1`、`nacks=1`，后台重连 `reconnects=4` |

原始产物：`p1-results/xds-drill/`（`probe.txt`、`static.txt`、`policy.lkg`、`cp.log`）、`p1-results/xds-kill-drill/`（`probe.txt`、`cp.log`、`policy.lkg`）。

### 2.1 P1.3 EDS 端点演练（Go 控制面 + `XdsEndpointProbe`，本机 macOS Java 17）

E5 的 Go 控制面（`experiments/e5-xds/cmd/controlplane`）已扩展为**按订阅的 `type_url` 分派脚本**：`DubboxPolicy` 仍发 v1→v2→stale v1；
EDS（`ClusterLoadAssignment`）对订阅的服务下发 **v1 → v2 → stale v1 → removed**。客户端探针 `dev.dubbox.xds.XdsEndpointProbe`
（`dubbox-resolver-xds`，Java 17 运行时，`-step 500ms`）。

| 演练 | 结果 | 关键输出 |
|---|---|---|
| EDS v1 映射 | ✅ | `EVENT version=1 endpoints=3 healthy=2 [https://127.0.0.1:8443(zone=zone-a,w=3,healthy=true), https://127.0.0.1:8444(zone=zone-a,w=2,healthy=false), https://127.0.0.1:8445(zone=zone-b,w=1,healthy=true)]`（zone/权重/健康映射与 CLA 一致：8444 为 UNHEALTHY，8444 端点权重回落 locality 权重 2，8445 回落 1） |
| EDS v2 换端点 | ✅ | `EVENT version=2 endpoints=1 healthy=1 [https://127.0.0.1:9443(zone=zone-c,w=1,healthy=true)]` |
| stale v1 被 NACK | ✅ | 控制面日志 `ACK ... nonce=e-3-stale-v1 err="stale endpoint version 1 (current 2)"`；客户端保持 v2 |
| removed 清空 | ✅ | `EVENT version=3 endpoints=0 healthy=0 []`；`RESULT ... version=3 endpoints=0 acks=3 nacks=1 updates=3 removals=1` |
| 策略演练回归 | ✅ | 改控制面后重跑 `XdsPolicyProbe`：`EVENT version=1` → `EVENT version=2`，`RESULT ... version=2, stale_rejected=1, updates=2, acks=2, nacks=1, lkg_version=2`（行为不变） |

原始产物：`p1-results/eds-drill/`（`probe.txt`、`cp.log`）。

### 2.2 离线影子流量演练（`experiments/shadow-drill/`，本机 macOS）

主服务（无策略）同步返回，同一请求异步镜像到影子 Dubbox 服务（`max_message_bytes=256` 策略 + Call Ledger），
统计主/影子一致性、影子拒绝分类与延迟分位。`./experiments/shadow-drill/run.sh 15 100` 实测：

| 指标 | 结果 |
|---|---|
| 请求 | 1,501（15 s，达成 100.03 QPS）；主 1,501 OK / 0 错 |
| 影子 | 1,469 OK + 32 `DUBBOX_MESSAGE_TOO_LARGE`（2% 超限流量，符合预期）；Ledger 1,501 条 |
| 一致性 | `mirror_mismatch=0`、`mirror_errors=0` |
| 延迟 | 主 p50/p99 1,474 / 5,551 µs；影子 1,314 / 7,540 µs |

原始产物：`p1-results/shadow-drill/summary.json`；2026-12-23 合并 P2 代码后以 `./experiments/shadow-drill/run.sh 5 50` 复跑通过（251 请求、0 不一致）。

复现（bench-host 上）：

```bash
# 1) 构建并跑全量测试（Java 21 / Java 17）
cd ~/dubbox-exp/p1
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
mvn -B test

# 2) 控制面 + Java xDS 客户端演练
./controlplane-linux -addr 127.0.0.1:50061 -step 800ms > cp.log 2>&1 &
CP="dubbox-resolver-xds/target/classes:dubbox-core/target/classes:$(cat dubbox-resolver-xds/target/cp.txt)"
java -cp "$CP" dev.dubbox.xds.XdsPolicyProbe -addr 127.0.0.1:50061 \
  -lkg policy.lkg -node drill-1 -window 2800 -no-reconnect

# 3) 静态读取 LKG（模拟控制面不可达时重启）
java -cp "$CP" dev.dubbox.xds.XdsPolicyProbe -lkg policy.lkg -static

# 4) 断连演练：探针跑 4.2s，2.2s 时 kill -9 控制面
java -cp "$CP" dev.dubbox.xds.XdsPolicyProbe -addr 127.0.0.1:50061 \
  -lkg policy.lkg -node drill-kill -window 4200 &
sleep 2.2; kill -9 $CONTROL_PLANE_PID; wait
```

## 3. 测试与预算

| 模块 | 测试数 | 说明 |
|---|---|---|
| dubbox-core | 40 | 含治理单测：`BalancerTest`(4) / `RetryBudgetTest`(3) / `PolicyCacheTest`(4) / `GovernedClientTest`(8，+1 消息上限预检) / `QpsLimiterTest`(4) |
| dubbox-codec-proto | 5 | 既有 |
| dubbox-transport-http | 23 | Conformance 10 + `GovernanceIntegrationTest` 5 + `PolicyLimitsIntegrationTest` 3（413 / 429 / 指标）+ `StreamingIntegrationTest` 5（server-stream / bidi / budget repeat / bridge / unary >16 KiB 分帧回归） |
| dubbox-resolver-xds | 3 | `XdsPolicyClientTest` 1 + `XdsEndpointClientTest` 2（EDS 映射/更新/NACK/移除 + 驱动 GovernedClient） |
| dubbox-telemetry-otel | 4 | OTLP JSON 形状 / 周期 flush / 失败计数 / 有界缓冲（P1.4） |
| dubbox-telemetry-otel-grpc | 5 | gauge 导出 / 有界缓冲 / 不可达计数 / span 派生 ID 与状态 / log 关联（P1.5） |
| **合计** | **80** | Java 17 与 Java 21 运行时均全过 |

- 主代码：**5,060 行**（core 1,890 + codec 124 + transport 1,464 + xds 684 + telemetry-otel 279 + telemetry-otel-grpc 619；2026-12-24 统计，含 P2.7 流式接口、H2Server 流式响应与 unary 响应分帧修复），仍远低于内核预算 ≤ 20,000 行 / core 6,000 行。`dubbox-core/codec/transport` 仍 0 第三方运行时依赖；`dubbox-resolver-xds`、`dubbox-telemetry-otel`、`dubbox-telemetry-otel-grpc` 为可选 artifact。
- 依赖纪律：`dubbox-core/codec/transport` 仍 **0 第三方运行时依赖**；xDS 依赖只存在于可选模块 `dubbox-resolver-xds`（classpath 32 jar / 53 MB，含 33 MB 的 controlplane api 全量 envoy proto）；`dubbox-telemetry-otel` 只用 JDK `HttpClient`（0 第三方依赖）；`dubbox-telemetry-otel-grpc` 是唯一带 gRPC 依赖的模块（otel-proto 1.3.1-alpha + grpc 1.66.0 + protobuf-java 3.25.4，仅用于 OTLP 导出，不进入数据面 classpath）。
- 错误模型 0.2：新增 `DUBBOX_UNAVAILABLE`（gRPC 14 / HTTP 503 / retryable=true）；`DUBBOX_POLICY_DENIED` metadata 补 `fix_hint`。
- 错误模型 0.3：新增 `DUBBOX_MESSAGE_TOO_LARGE`（8/413，`limit_bytes`/`actual_bytes`）与 `DUBBOX_RATE_LIMITED`（8/429，`limit_qps`/`retry_after_ms`，retryable=true）。`spec/dubbox-1.md` §4.2/§4.5、`spec/schema/error-body.schema.json`、`spec/conformance/cases.json`（17 用例）、`validate.py` REGISTRY 已同步，`validate.py` 全 PASS。
- 顺带修复：`PolicyCache` / `JsonlCallLedger` / `JsonlTelemetrySink` 的 `Files.createDirectories(parent)` 在 macOS `/tmp`（指向 `/private/tmp` 的符号链接）抛 `FileAlreadyExistsException` 导致落盘静默失败，改为 `parent != null && !Files.isDirectory(parent)` 守卫。

## 4. 已知边界与下一步

1. **3 个内部服务影子流量 2 周**：需要真实业务服务与控制面；本仓库提供了可挂载的 `PolicySource` / `Resolver` / `Ledger` / `TelemetrySink` 装配点、断连演练脚本与**离线影子流量演练** `experiments/shadow-drill/`（主服务同步返回 + 同请求异步镜像到启用 `max_message_bytes=256` 策略与 Call Ledger 的影子 Dubbox 服务，统计一致率/拒绝分类/延迟分位，输出仅数字）。本机 15 s × 100 QPS 实测：1,501 请求、主全成功、影子 1,469 成功 + 32 次 `DUBBOX_MESSAGE_TOO_LARGE`、0 不一致、0 镜像错误、影子 Ledger 1,501 条（`p1-results/shadow-drill/summary.json`，详见 `P1.3-RESULTS.md`）。**2 周真实流量本身仍未进行**。
2. ~~**xDS 端点解析（EDS）**~~（P1.3 已闭环）：`XdsEndpointClient`（`dubbox-resolver-xds`）已完成 EDS/CLA → `EndpointSet` 映射与 delta 语义；
   尚未做的是与真实 Envoy 控制面（Istio 等）的联调 —— 本次用进程内 gRPC 假控制面验证协议语义（测试在 `XdsEndpointClientTest`）。
3. ~~**策略字段执行语义**~~（P1.3 已闭环）：spec 0.3 §4.5 定义判定顺序「信封校验 → 方法 deny → `max_message_bytes` → `max_qps_per_principal` → handler」；
   `DUBBOX_MESSAGE_TOO_LARGE`（8/413，`limit_bytes`/`actual_bytes`，不重试）、`DUBBOX_RATE_LIMITED`（8/429，`retryable=true`，`limit_qps`/`retry_after_ms`）。
   实现：`DubboxException` 两个工厂、`QpsLimiter`（方法 × principal 令牌桶，拒绝不排队）、`GovernedClient` 客户端同口径预检、`H2Server` 服务端执行；
   遥测新增 `rpc.dubbox.rate.limited` / `rpc.dubbox.message.too.large`。`PolicyLimitsIntegrationTest` 3 测试实测边界（64 放行 / 65 拒）、10 qps 前 10 放行第 11 拒（retry_after_ms=100）退避 150ms 后恢复、指标发射。
4. ~~**OTLP 导出**~~（P1.4 / P1.5 已闭环）：可选模块 `dubbox-telemetry-otel` 的 `OtlpHttpTelemetrySink` 实现 OTLP/HTTP JSON 导出（`/v1/metrics`，仅 JDK `HttpClient`，0 第三方依赖，有界缓冲 + 失败计数）；可选模块 `dubbox-telemetry-otel-grpc` 实现 OTLP/gRPC（`:4317`）gauge 导出与 Trace/Log 桥接（`CallTelemetryBridge`：`CallRecord` → Span/Log，traceId/spanId 确定性派生、client/server 同 trace、log 与 span 关联）。**真实 OTel Collector 端到端联调已通过**：bench-host 上 `otel/opentelemetry-collector-contrib:0.116.1` 收到 20 指标点（18 `rpc.dubbox.client.duration` + 2 `rpc.dubbox.policy.denied`）、4 spans（client OK / server ERROR `DUBBOX_RATE_LIMITED`）、4 logs，probe 报 `metrics_failed_exports=0`、`traces_failed_exports=0`；产物与复现命令 `p1-results/otlp-grpc-drill/`。剩余：与真实 Envoy/Istio 控制面联调（xDS 语义已用进程内 gRPC 假控制面验证）。
5. **P1.3 性能影响与验证边界**：服务端限额检查全部在 `policySource != null` 分支内（KernelBench 无策略源，零开销）；客户端 `GovernedClient` 只多一次 `requestBody.length > maxMessageBytes()` 比较（无分配）。本轮 bench-host 不可达，**未重跑 grpc 同轮对照**；本机 macOS Java 17 冒烟 `KernelBench` 通过（sequential n=20,000 / concurrent8 n=24,000，无错误；跨机数字不与 bench-host 对照）。
6. **P0.2 性能回归（已重跑，bench-host，Java 21 + G1GC 1g）**：治理钩子在 `ledger == NOOP && telemetry == NOOP && policySource == null` 时不解析额外信封字段/不做哈希/JSON（KernelBench 路径）。P1 构建 3 轮中位 vs grpc-java 21 同轮对照：sequential p99 **137.6 µs vs 189.3 µs（−27%）**、concurrent8 p99 **267.8 µs vs 332.7 µs（−19.5%）**，启动 2 ms，均在「≤ grpc +10%」阈值内；原始输出 `p1-results/p1-bench-bench-host.txt`。KernelBench 已适配强制 mTLS（同目录 `client.pem/client.key`，并把服务线程设为 daemon 防止异常时悬挂退出）。
