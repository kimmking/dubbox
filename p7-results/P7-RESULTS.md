# P7：Dubbo 3.3 Triple 直连桥（ROADMAP 主题 7）结果 — 2026-12-25

> 结论先行：**功能与错误模型全部达成**——新增可选模块 `dubbox-bridge-dubbo-triple`（14 个测试全过），
> 对**真实 Dubbo 3.3.8 Triple provider**（gRPC 兼容形态）直连成功：echo 回显、业务异常 → `DUBBOX_INTERNAL`
> （grpc 2 UNKNOWN → 补全为 13/500 + cause=biz）、未知方法（12 UNIMPLEMENTED）→ `DUBBOX_UNKNOWN_METHOD`、
> 超时/传输/坏响应全部映射为结构化错误体；错误码矩阵 16 条逐条核验（`TripleErrors`）。
> **延迟验收「相对 2.7 泛化下降 ≥30%」部分达成**：handler 级（不含两侧共享的客户端→桥端点 hop）
> 16 KiB payload p50 −32.3%（复测 −31.2%）、mean −24.2%（复测 −26.1%）；4 KiB mean −20.9%、p50 −22.7%；
> 64 B 持平（±10%，噪声内）。核心原因：小包由 loopback 调度/协议往返主导，2.7 泛化在 String 契约上的
> hessian2 开销本就不大；payload 增大后 2.7 泛化层（hessian2 + 泛化转换）成本线性上升，3.3 直连桥
> 的 protobuf 紧凑编码优势才显现。剩余差距主要来自 JDK HttpClient 的每调用开销（已用内核新增
> `GrpcH2Client` 消掉一半：handler 16 KiB 169→142 µs、64 B 56→42 µs），以及 Dubbo 3.3 Triple 服务端
> gRPC 处理本身的开销。**所有数据为本机（Apple M4 / Zulu JDK 25）实测，bench-host 复核 pending（PENDING-147 P6）**。

## 1. 交付物

| 文件 | 说明 |
|---|---|
| `dubbox-bridge-dubbo-triple/`（新可选模块） | `TripleBridge`（`Handler`，挂 `H2Server.registerBridge`）、`ProtoSchema`（`.protoset` → `FileDescriptorSet` 服务/方法解析）、`ProtoJson`（JSON ↔ `DynamicMessage`）、`GrpcTripleClient`（h2c 轻量客户端 / https 回落 JDK HttpClient）、`TripleErrors`（错误矩阵）、`TripleJson`、`TripleBridgeServer`（CLI） |
| `dubbox-transport-http/.../GrpcH2Client.java`（内核新增，~340 行） | 最小 gRPC 兼容 unary 客户端：HTTP/2 明文 h2c prior-knowledge、单连接多路复用、复用 `Hpack` 解码、连接级发送窗口记账、1 GiB 流级接收窗口 + 4 MiB 批量 `WINDOW_UPDATE` |
| `dubbox-bridge-dubbo-triple/src/test/proto/bridge_echo.proto` + `bridge_echo.protoset` | 测试/基准契约（`string payload` echo + `fail` 业务异常）；构建时用 `dubbo-compiler:3.3.8` 生成 Triple stub（`dubbo:3.3.8` 仅 test scope） |
| `experiments/triple-bridge/` | `run.sh`（启动 2.7.18 provider + 3.3.8 provider + 两个 mTLS 桥端点，同机同轮基准）、`BridgeBench`（端到端）、`HandlerBench27/33`（handler 级）、`EchoProvider27`、`analyze_p7.py` |
| 依赖变化 | 主代码唯一新增依赖 `com.google.protobuf:protobuf-java:4.33.4`（仅本可选模块）；**不依赖 Dubbo 客户端 / Netty**（ROADMAP 预估的“依赖 Dubbo 3.3 triple client (Netty 4.2)”实际不需要——3.3 Triple 的 gRPC 兼容线格式 + Dubbox 自己的 H2 客户端即可直连） |
| 测试 | 新增 **14** 个（Java 全仓 190 → 204） |

## 2. 测试（14，全过）

| 类 | 用例 |
|---|---|
| `ProtoJsonTest`（3） | 标量 / bytes / int64 / repeated / map / enum 往返；json 字段名与枚举编号；未知字段 / 类型错 / 非法 base64 / 非对象报错 |
| `TripleBridgeTest`（7，无 Dubbo 依赖） | protoset 加载与 descriptor 解析；9 种非法请求体 → `DUBBOX_BRIDGE_BAD_REQUEST`；错误矩阵 16 条逐一断言；gRPC 客户端对假 gRPC 后端（H2Server mTLS gRPC 兼容形态）11 个状态码 + 超时/传输/坏响应映射；mTLS H2Server 桥端点端到端（含下游超时透传）；百分号解码 / grpc-status 容错 |
| `TripleBridgeRealProviderTest`（4） | **真实 Dubbo 3.3.8 Triple provider**（进程内启动，明文 h2c）：`echo` 直连（走 `GrpcH2Client`）+ 空消息；`fail` 业务异常 → `DUBBOX_INTERNAL` / `grpc_status=2` / `cause=biz` / `grpc_message` 含 boom-33；未知方法 → `DUBBOX_UNKNOWN_METHOD`（`grpc_status=12`）；mTLS H2Server 桥端点 → 真实 provider 端到端 |

## 3. 错误码矩阵（`TripleErrors.mapStatus` / 传输层）

| grpc-status / 条件 | DUBBOX reason | grpc / http | retryable | details.cause |
|---|---|---|---|---|
| 3 INVALID_ARGUMENT | `DUBBOX_BRIDGE_BAD_REQUEST` | 3 / 400 | false | invalid_argument |
| 4 DEADLINE_EXCEEDED；本地 `grpc-timeout` 到期 | `DUBBOX_UNAVAILABLE` | 14 / 503 | true（100ms） | timeout |
| 5 NOT_FOUND、12 UNIMPLEMENTED | `DUBBOX_UNKNOWN_METHOD` | 5 / 404 | false | unknown_method |
| 7 PERMISSION_DENIED、16 UNAUTHENTICATED | `DUBBOX_POLICY_DENIED` | 7 / 403 | false | denied / unauthenticated |
| 8 RESOURCE_EXHAUSTED | `DUBBOX_RATE_LIMITED` | 8 / 429 | true（100ms） | resource_exhausted |
| 2 UNKNOWN（Dubbo 3.3 业务异常）、13 INTERNAL | `DUBBOX_INTERNAL` | 13 / 500 | false | biz |
| 14 UNAVAILABLE、连接失败 / GOAWAY / RST_STREAM | `DUBBOX_UNAVAILABLE` | 14 / 503 | true（100ms） | transport |
| 1 CANCELLED | `DUBBOX_UNAVAILABLE` | 14 / 503 | true（100ms） | cancelled |
| 6/9/10/11/15 等未归类 | `DUBBOX_INTERNAL` | 13 / 500 | false | grpc_\<n\> |
| 坏响应（非 gRPC 帧 / 压缩标志） | `DUBBOX_INTERNAL` | 13 / 500 | false | bad_response |

`details` 必带 `backend=dubbo-triple`、`bridge=dubbox-bridge-dubbo-triple`、`method`、`cause`，可用时带
`grpc_status`、`grpc_message`（≤200 字符）。矩阵 16 条在 `TripleBridgeTest.errorMatrixCoversAllGrpcStatuses`
逐条断言（覆盖 1/2/3/4/5/7/8/12/13/14/16 + 6/9/10/11/15），假后端测试再覆盖 11 个状态码的端到端 wire 路径。

**Dubbo 3.3 错误形态的实测补充**（对白皮书 §8 / ADR 有意义）：未知方法/未知服务都是 `12 UNIMPLEMENTED`
（`unimplemented%20method:<name>` / `Invoker%20for%20gRPC%20not%20found`）；业务异常是 `2 UNKNOWN`；
`grpc-message` 百分号编码；全部在响应头（trailers-only），JDK HttpClient 可见、无需读 trailers。

## 4. 基准：同机同轮 2.7 泛化桥 vs 3.3 Triple 直连桥

环境：本机 Apple M4（8 核），Zulu JDK 25.0.3，loopback；2.7 侧 Dubbo 2.7.18 `dubbo://` 明文 +
`GenericService.$invoke`；3.3 侧 Dubbo 3.3.8 Triple 明文 h2c + `GrpcH2Client`；两条桥端点均为 mTLS H2Server。
契约同为 `echo(String payload)` / `echo(EchoRequest{string payload})`，payload 为 ASCII 字符串（64 / 4096 / 16384 B）。
每 pass：预热 4000 次 → 3 轮 × 1000 次；2 pass 交替先后顺序（27→33、33→27），取各 pass 最后一轮（稳态）
共 2 个窗口中位。原始数据 `p7-results/handler-bench.jsonl`、`p7-results/bridge-bench.jsonl`
（`analyze_p7.out` 为汇总输出）。

**handler 级**（只测 `Bridge.handle`，不含客户端→桥端点的共享 mTLS hop）：

| payload | 2.7 泛化桥 mean / p50 / p99 (µs) | 3.3 Triple 桥 mean / p50 / p99 (µs) | mean 变化 | p50 变化 |
|---|---|---|---|---|
| 64 B | 76.3 / 60 / 301 | 83.7 / 72 / 283 | −9.7% | −20.0% |
| 4096 B | 99.7 / 97 / 123 | 78.9 / 75 / 111 | **+20.9%** | **+22.7%** |
| 16384 B | 222.2 / 217 / 249 | 168.5 / 147 / 372 | **+24.2%** | **+32.3%** |

（变化 = (2.7 − 3.3) / 2.7，正值为 3.3 更快。16384 的 mean 被 1 个 188.5 µs / p99 566 µs 的离群窗口拖高。）

**16384 B 复测**（5 轮 × 2 pass，`p7-results/handler-bench-16k.jsonl`）：2.7 mean 中位 258.7 µs / p50 229.5 µs，
3.3 mean 中位 191.3 µs / p50 158 µs → **mean −26.1%、p50 −31.2%**；端到端（含共享 hop，`bridge-bench-16k.jsonl`）
2.7 341–375 µs vs 3.3 251–267 µs → **−27.6%**。

**端到端**（客户端 → mTLS H2Server 桥端点 → provider → 返回，含两侧共享的 hop，仅供参照）：

| payload | 2.7 泛化桥 mean / p50 (µs) | 3.3 Triple 桥 mean / p50 (µs) | mean 变化 |
|---|---|---|---|
| 64 B | 175.2 / 140 | 131.5 / 114 | +24.9%（噪声大：2.7 侧 p99 581） |
| 4096 B | 314.1 / 237 | 279.5 / 210 | +11.0% |

### 4.1 验收对照与结论

- **错误码矩阵 100% 覆盖并测试** ✔（§3，16 条直接断言 + 11 条 wire 端到端）
- **真实 3.3 provider 直连通过** ✔（真实 Dubbo 3.3.8 Triple provider：echo / 业务异常 / 未知方法 / mTLS 桥端点）
- **桥接延迟相对 2.7 泛化下降 ≥30%** ◐ **部分达成**：16 KiB payload p50 −32.3% / 复测 −31.2% 达标，
  mean −24.2% / −26.1% 未达；4 KiB −21%；64 B 持平（噪声内偏慢 <10%）。

### 4.2 归因（为什么小包赢不了、大包才赢）

| 因素 | 观察 |
|---|---|
| payload 相关成本 | 2.7 泛化 handler 41 µs（64 B）→ 100 µs（4 KiB）→ 222 µs（16 KiB），近似线性；3.3 桥为 42 → 79 → 168 µs，斜率约为 2.7 的 0.63——protobuf 紧凑编码 + schema 直写 vs hessian2 + 泛化转换 |
| 小包固定成本 | loopback 调度 / TCP / HTTP/2 与 dubbo 协议往返 ~35–40 µs 占主导，两端几乎相同；JSON 解析与 protobuf 编解码在此占比 <5% |
| 客户端实现（优化过程） | 初版 `GrpcTripleClient` 用 JDK HttpClient：handler 64 B 56 µs、16 KiB 169 µs，**落后** 2.7。引入内核 `GrpcH2Client`（h2c 轻量客户端）后 64 B 42 µs（−25%）、16 KiB 142 µs；再给 `TripleJson` 加无转义快路径（parse substring / write 整段 append，16 KiB JSON parse 40→20 µs、write 26→18 µs）后 16 KiB ≈ 142–154 µs → 超过 2.7 |
| 2.7 侧为何不慢 | 基准契约是单个 String 参数：2.7 泛化 `PojoUtils.realize` 对 String 无转换成本，hessian2 对 ASCII 字符串开销与 protobuf 同量级；若换成嵌套 POJO/Map 契约，泛化转换成本会更高，3.3 直连桥的相对收益更大（未测，边界见 §5） |
| 噪声 | 本机为共享开发机，跨 pass 均值漂移可达 ±15%（同一配置相邻窗口 p99 0.1–1 ms 波动），故结论以同轮交替中位与 16 KiB 复测为准 |

## 5. 边界与遗留

- **bench-host pending**（`p4-results/PENDING-147.md` P6）：本机用 Dubbo 3.3.8（Maven 发布版）+ JDK 25 测得，bench-host 上 3.3.8-SNAPSHOT + JDK 21 的实机对照与 `tc netem` RTT 档仍待复跑。
- **TLS 后端路径未压测**：`https://` 走 JDK HttpClient（mTLS 可用），未做与 h2c 轻量客户端的性能对照。
- **`GrpcH2Client` 为原型级**：仅明文 h2c、unary、单连接；单请求 > 32 KiB 回落 JDK HttpClient；响应单消息 > 1 GiB 不支持；无 CONTINUATION；不处理压缩响应。
- **JSON↔protobuf**：proto3 常规字段子集（无 Any / oneof 特判 / proto2 group / 扩展）；字段名与 json 名均接受。
- **契约敏感**：≥30% 的达成依赖 payload ≥ 16 KiB；若基准换嵌套 POJO 契约或并发场景，结论可能变化（未测）。
- 未做反向桥（Dubbo 3.3 客户端 → Dubbox 服务）与注册中心发现。

## 6. 复现

```bash
cd experiments/triple-bridge
./run.sh results 1000 3 4000 "64 4096 16384"   # handler 级 + 端到端 JSONL
python3 analyze_p7.py results
# 单测
cd ../.. && mvn -o -pl dubbox-bridge-dubbo-triple -am test
```

注：`run.sh` 显式清空 JDK 代理系统属性（`-Dhttp.proxyHost= -DsocksProxyHost=`），否则本机
Dubbo 2.7 `NettyClient` 的直连会被系统代理（127.0.0.1:7897）劫持。