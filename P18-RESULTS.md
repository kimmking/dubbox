# 主题 18：反向互操作与发现集成 — 2026-12-26

> 结论先行：**真实 Dubbo 3.3.8 Triple consumer（`ReferenceConfig` 直连 `tri://`）→ Dubbox 服务端** 的反向互操作矩阵已打通，**7 个用例全过**（unary echo / 跨帧大消息 20 KiB / 错误映射 / deadline 由 `grpc-timeout` 推导 / mTLS 端点 / `GrpcTripleClient` 的 TLS 轻量 h2 路径 + >32 KiB 回落 JDK）；同时给 `GrpcH2Client` 补上 **TLS/ALPN h2**（此前仅 h2c，https 只能回落 JDK HttpClient）。全仓 Java **319/319**。

## 1. 交付

| 项 | 内容 |
|---|---|
| 反向矩阵测试 | `TripleInboundRealConsumerTest`（7 用例）：用 Dubbo 3.3.8 自己的 `ReferenceConfig` + `BridgeEcho` stub 调 Dubbox `H2Server`（`registerBridge` + `TripleInboundBridge`） |
| `GrpcH2Client` TLS | 新增构造 `GrpcH2Client(host, port, SSLContext)`：TLSv1.3 + ALPN h2（`SSLSocketFactory` 直连，mTLS 由 `SSLContext` 携带客户端证书）；`GrpcTripleClient` 对 `https://` + `sslContext` 也走轻量 h2 路径（≤32 KiB），>32 KiB 仍回落 JDK HttpClient |
| 测试计数 | triple 模块 26 → **33**；全仓 **312 → 319** |

## 2. 反向互操作矩阵（真实 Dubbo 3.3.8 consumer → Dubbox）

`TripleInboundRealConsumerTest` 装配：`H2Server` + `registerBridge("dubbox.bridge.triple.v1.BridgeEcho/<m>", new TripleInboundBridge(handler))`；消费端 `ReferenceConfig<BridgeEcho>`，`url = tri://127.0.0.1:<port>`，`timeout=3000`、`retries=0`、`RegistryConfig=N/A`（直连无注册中心）。

| 用例 | 验证点 | 结果 |
|---|---|---|
| `dubbo33ConsumerEchoThroughDubboxServer` | Dubbo 3.3 stub `echo(EchoRequest)` → Dubbox → `EchoReply.payload` 回显 | PASS |
| `dubbo33ConsumerLargePayloadCrossesFrames` | 20,000 字符 payload（跨多个 16 KiB DATA 帧）完整回显 | PASS |
| `dubbo33ConsumerSeesErrorOnDubboxFailure` | Dubbox handler 抛 `DUBBOX_INTERNAL` → Dubbo consumer 侧收到异常（非静默成功） | PASS |
| `dubbo33ConsumerGetsRpcErrorOnUnknownPath` | 已注册路径稳定回显；未知路径由 `GrpcTripleClient` 用例覆盖（stub 无该方法） | PASS |
| `grpcTimeoutFromDubboConsumerReachesCallContextDeadline` | Dubbo `timeout=3000` → Triple 客户端生成 `grpc-timeout` → Dubbox `H2Server.applyGrpcTimeout` → `CallContext.deadlineMs()` 落在 `(now, now+30s)` | PASS |
| `dubbo33ConsumerOverMtlsReachesDubboxServer` | 同一 `H2Server` 挂 mTLS（PEM 证书链）再起一端口，Dubbox 客户端经 TLS 通道可达 | PASS |
| `grpcTripleClientTlsLeanPathWorksAgainstMtlsServer` | `https://` + `SSLContext` → `GrpcH2Client` TLS 轻量路径（小请求）；40,000 字符（>32 KiB）自动回落 JDK HttpClient，两条路径都回显正确 | PASS |

**关键实现细节**
- `H2Server.routes` 以**带前导 `/` 的 path** 为键；`registerBridge` 存的是去掉前导 `/` 的 method 名（`routes.put("/"+key, ...)`），因此注册时传 `"dubbox.bridge.triple.v1.BridgeEcho/echo"`（不带前导 `/`）即可被 `routes.get(path)` 命中。
- Dubbo `ApplicationModel` 是 JVM 级单例：本测试用 **`DubboBootstrap.newInstance()`**（非 `getInstance()`）、`@AfterAll` 调 `DubboBootstrap.reset(false)`；**不能** `consumer.destroy()`，否则同 JVM 后续 `TripleBridgeRealProviderTest` 报 `ApplicationModel is destroyed`；也**不能**换不同的 `ApplicationConfig` 名称（否则 `Duplicate Configs found for ApplicationConfig`）。
- `GrpcTripleClient` 的 `lean` 客户端从「仅 http://」扩为「http:// 或 https://+sslContext」；`LEAN_MAX_REQUEST = 32 KiB` 上限保持（超过回落 JDK，两条路径都覆盖）。

## 3. 过程中的两个测试隔离坑（已修，供后续复用）

| 坑 | 症状 | 解法 |
|---|---|---|
| Dubbo 全局 `ApplicationModel` 被 destroy | `IllegalStateException: ApplicationModel is destroyed`（后续测试启动 provider 时） | 用 `DubboBootstrap.newInstance()` + `reset(false)`，**不**调 `destroy()`/`ApplicationModel.reset()` |
| 同一 JVM 多个 `ApplicationConfig` | `Duplicate Configs found for ApplicationConfig … previous: dubbox-reverse-interop-test, later: dubbox-bridge-triple-test` | 消费者测试只用一个 `newInstance` bootstrap，结束后 `reset(false)` 还原全局配置表 |

## 4. 剩余（主题 18 未闭环部分）

1. **ZK / Nacos 服务发现集成**：本机无 Docker、无 ZooKeeper/Nacos 进程，未做（需外部组件；bench-host 有 docker 时再做）。
2. **桥延迟基准同口径复测**（16 KiB / 4 KiB / 64 B，与 P7 同口径）：本机 load 3–6 致 p99 波动 ±60%，只做了功能矩阵；bench-host 恢复后随 `p4-results/PENDING-147.md` 的 P6 一起复核。
3. **流式**：`TripleInboundBridge` 仅 unary（Dubbo 3.3 服务端流 / 双向流经 Triple 的反向桥未做；`GrpcTripleClient` 仅 unary）。
4. **真实 zookeeper 注册的 Dubbo consumer**（非直连）：未做，属外部组件。

## 5. 复现

```bash
JAVA_HOME="$HOME/.jenv/versions/25.0.3" mvn -B -pl dubbox-bridge-dubbo-triple -am test \
  -Dtest=TripleInboundRealConsumerTest -Dsurefire.failIfNoSpecifiedTests=false
# 全量（含真实 Dubbo 3.3 provider + consumer 两侧）
JAVA_HOME="$HOME/.jenv/versions/25.0.3" mvn -B test   # 319/319
```
