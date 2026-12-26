# dubbox-bridge-dubbo-triple

Dubbo 3.3 Triple 直连桥（可选 artifact，ROADMAP 主题 7）：把 Dubbox/1 的 JSON 桥请求直接转成对
**真实 Dubbo 3.3 Triple provider（gRPC 兼容形态）** 的 unary 调用——不经过 Dubbo 2.7 泛化层，
桥自身也**不依赖 Dubbo 客户端 / Netty**（只用 JDK HttpClient + 内核新增的 h2c 轻量客户端
`GrpcH2Client`）。唯一新增依赖是 `protobuf-java`（DynamicMessage，用于 schema 驱动 JSON↔protobuf）。

## 请求/响应

`POST` 到桥端点（`H2Server.registerBridge`，跳过信封校验，spec §7.3）：

```json
{"method":"echo","message":{"payload":"hello"},"service":"可选（多服务 schema 时必填）","timeout_ms":3000}
```

- `method` 必填：在 `ProtoSchema`（`FileDescriptorSet` / `.protoset`）里按名字查找，路径自动生成为
  `/<package.Service>/<method>`。
- `message` 可选：protobuf JSON 映射的最小子集（字段名接受 proto 名或 json 名；bytes = 标准 base64；
  enum = 名称或编号；repeated = 数组；map = 对象；64 位整数接受数字或字符串）。缺省为空消息。
- `timeout_ms` 可选（默认 3000）：写 `grpc-timeout: <ms>m` 并作为本地等待上限；信封 deadline 更紧时以 deadline 为准。
- 响应体：`{"result":{<protobuf JSON 映射>}}`。
- 请求体非法 / 未知方法 / 字段不匹配 → `DUBBOX_BRIDGE_BAD_REQUEST`（3/400，retryable=false）。

装配：

```java
ProtoSchema schema = ProtoSchema.load(Path.of("service.protoset"));
TripleBridge bridge = new TripleBridge(schema, new GrpcTripleClient("http://127.0.0.1:50072"),
        "dubbox.bridge.triple.v1.BridgeEcho");
H2Server server = new H2Server(9448, null, serverCtx, null, null, null);
server.registerBridge(TripleBridge.DEFAULT_PATH, bridge);
```

CLI：

```bash
java -cp ... dev.dubbox.bridge.triple.TripleBridgeServer \
  9448 certs/server.pem certs/server.key certs/ca.pem \
  http://127.0.0.1:50072 bridge_echo.protoset dubbox.bridge.triple.v1.BridgeEcho
# READY dubbox-bridge-dubbo-triple port=9448 service=... triUrl=...
```

`triUrl` 支持 `http://`（h2c，走 `GrpcH2Client`）与 `https://`（此时用 serverCert 同目录的
`client.pem`/`client.key` + caPem 作 mTLS 客户端，走 JDK HttpClient）。

## 错误码矩阵（`TripleErrors`）

实测依据（E3 与本模块真实 3.3.8 provider）：Dubbo Triple 的错误是 **trailers-only**（`grpc-status` /
`grpc-message` 在响应头；`grpc-message` 百分号编码）；业务方法抛出的异常被 Dubbo 映射为
`grpc-status: 2 (UNKNOWN)`；未知方法 / 未知服务均为 `12 UNIMPLEMENTED`。桥补全为完整 `DUBBOX_*`：

| grpc-status | 触发 | DUBBOX reason | grpc / http | retryable | details.cause |
|---|---|---|---|---|---|
| 3 INVALID_ARGUMENT | 后端参数校验失败 | `DUBBOX_BRIDGE_BAD_REQUEST` | 3 / 400 | false | invalid_argument |
| 4 DEADLINE_EXCEEDED | 后端超时（或本地 `grpc-timeout` 到期） | `DUBBOX_UNAVAILABLE` | 14 / 503 | true（100ms） | timeout |
| 5 NOT_FOUND / 12 UNIMPLEMENTED | 方法/服务不存在 | `DUBBOX_UNKNOWN_METHOD` | 5 / 404 | false | unknown_method |
| 7 PERMISSION_DENIED / 16 UNAUTHENTICATED | 后端拒绝 | `DUBBOX_POLICY_DENIED` | 7 / 403 | false | denied / unauthenticated |
| 8 RESOURCE_EXHAUSTED | 后端过载 / 限流 | `DUBBOX_RATE_LIMITED` | 8 / 429 | true（100ms） | resource_exhausted |
| 2 UNKNOWN（Dubbo 业务异常）/ 13 INTERNAL | 业务错误 | `DUBBOX_INTERNAL` | 13 / 500 | false | biz |
| 14 UNAVAILABLE | 后端不可用 | `DUBBOX_UNAVAILABLE` | 14 / 503 | true（100ms） | transport |
| 1 CANCELLED | 后端取消 | `DUBBOX_UNAVAILABLE` | 14 / 503 | true（100ms） | cancelled |
| 其它（6/9/10/11/15…） | 未归类 | `DUBBOX_INTERNAL` | 13 / 500 | false | grpc_\<n\> |
| 连接失败 / 建连被拒 / GOAWAY / RST | 传输层 | `DUBBOX_UNAVAILABLE` | 14 / 503 | true（100ms） | transport |
| 响应非 gRPC 帧 / 压缩标志不支持 | 协议层 | `DUBBOX_INTERNAL` | 13 / 500 | false | bad_response |

所有错误 `details` 至少含：`backend=dubbo-triple`、`bridge=dubbox-bridge-dubbo-triple`、`method`、
`cause`，可用时带 `grpc_status`、`grpc_message`（截断 200 字符）。`TripleBridgeTest.errorMatrixCoversAllGrpcStatuses`
逐条核对该矩阵。

## gRPC 客户端（`GrpcTripleClient`）

- `http://` 且请求消息 ≤ 32 KiB：走内核 `dev.dubbox.transport.GrpcH2Client`（HTTP/2 明文 h2c
  prior-knowledge、单连接多路复用、复用内核 `Hpack` 解码响应头；连接级发送窗口记账；1 GiB 流级接收
  窗口 + 4 MiB 批量连接级 `WINDOW_UPDATE`）。
- 否则（`https://` 或 > 32 KiB 请求）：走 JDK `HttpClient`（HTTP/2，支持 mTLS），响应解析口径相同。
- JDK HttpClient 不暴露 HTTP/2 trailers，因此只从响应头读 `grpc-status`（与 Dubbo 3.3 Triple 实测的
  trailers-only 行为一致）；`GrpcH2Client` 则合并 initial + trailers 头。
- `grpc-message` 按 gRPC 规范百分号解码；`grpc-status` 容错读取与 spec §4.4 同口径（1–3 位数字 ≤16，否则 unknown=2）。

## 测试（33）

- `ProtoJsonTest`（3）：标量/bytes/int64/repeated/map/enum 往返 + json 名/枚举编号 + 非法字段/类型/base64 报错。
- `TripleBridgeTest`（7，无 Dubbo 依赖，假 gRPC 后端 = H2Server gRPC 兼容形态 + mTLS）：
  protoset 加载与 descriptor 解析、9 种非法请求体、错误矩阵 16 条全覆盖、gRPC 客户端对 11 个状态码 +
  超时/传输/坏响应映射、mTLS H2Server 桥端点端到端（含透传下游超时）、百分号解码与 status 容错。
- `TripleBridgeRealProviderTest`（4，**真实 Dubbo 3.3.8 Triple provider**，进程内启动）：
  echo 直连（基准路径 h2c 轻量客户端）、空消息、业务异常 → `DUBBOX_INTERNAL` / grpc 2 UNKNOWN、
  未知方法 → `DUBBOX_UNKNOWN_METHOD`（12 UNIMPLEMENTED）、mTLS H2Server 桥端点端到端。
- 测试契约 `src/test/proto/bridge_echo.proto` 在构建时由 `dubbo-compiler:3.3.8` 生成 Triple stub
  （`dubbo:3.3.8` 仅 test scope；主代码不依赖 Dubbo / Netty）。

## 基准（`experiments/triple-bridge/`）

`run.sh` 同机同轮对比「2.7 泛化桥（Dubbo 2.7.18 `GenericService.$invoke`）」与「3.3 Triple 直连桥」：

```bash
cd experiments/triple-bridge && ./run.sh results 1000 3 4000 "64 4096 16384"
python3 analyze_p7.py results
```

- handler 级（`mode=handler`）：只测 `Bridge.handle`（不含客户端→桥端点的共享 mTLS hop）。
- 端到端（`mode=bridge`）：客户端 → mTLS H2Server 桥端点 → provider → 返回。
- 本机注意：JDK 带了系统代理系统属性（`http.proxyHost`/`socksProxyHost=127.0.0.1`），会把 Dubbo 2.7
  `NettyClient` 的直连劫持到代理——`run.sh` 用 `-Dhttp.proxyHost= -DsocksProxyHost=` 显式清空。

## 边界

- 仅 unary；不做 stream / 服务端推送；`GrpcH2Client` 支持明文 h2c 与 TLS（`SSLContext`，ALPN h2 + mTLS）；不实现 CONTINUATION。
- 响应单消息 ≤ 1 GiB（流级窗口）；发送单请求 > 32 KiB 回落 JDK HttpClient。
- JSON↔protobuf 只覆盖 proto3 常规字段（无 Any/oneof 特判、无 proto2 扩展/group）。
- 三方框架/真实跨机（bench-host）复核已完成（2026-12-26，`P20-RESULTS.md` §4：handler 级 16 KiB mean −33.7% / p50 −34.4% 达标）。
## 反向桥（B8：`TripleInboundBridge`）

Dubbo 3.3 Triple / gRPC 兼容消费端 → Dubbox 服务端：`TripleInboundBridge.install(port, schemaHash, sslContext, methods)`
把一组 Dubbox `Handler` 经 `H2Server.registerBridge` 注册为无信封 gRPC 端点，跳过信封校验但保留
4 MiB 上限、并发流/帧率抗 DoS 限额、mTLS 与服务端错误 trailers 映射；请求剥离 5 字节 gRPC 帧后交给
delegate，响应重新加帧；`grpc-timeout` 由 H2Server 合并为 `CallContext.deadlineMs()`。

测试：`TripleInboundBridgeTest`（5 用例：echo、多帧 30 KiB、策略拒绝 → grpc 7、grpc-timeout → deadline、非法帧拒绝）。

边界：仅 unary；`GrpcTripleClient` 在明文 h2c 且请求 >32 KiB 时回落 JDK HttpClient（需要 `Upgrade: h2c`，
本 H2Server 不支持，故 reverse 桥的 h2c 大包走真实 Dubbo Triple 客户端验证）；真实 Dubbo 3.3 consumer
进程全矩阵互操作已由 `TripleInboundRealConsumerTest`（7 用例，见 `P18-RESULTS.md`）覆盖。
