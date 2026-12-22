# E1 互通：结论

**通过。** 未改造的 connect-go 客户端（gRPC / Connect+JSON / gRPC-Web 三种协议）只加 Dubbox 信封头，即可调用 grpc-go 与 connect-go 两个服务端；50 个断言全部通过（含 unary、server-stream、bidi、8 类信封违规与 3 类错误映射）。

## 测了什么

| 项 | 内容 |
|---|---|
| 契约 | `proto/orders/v1/orders.proto`（`shop.v1.OrderService`：GetOrder / CreateOrder / WatchOrders / Chat / Fail） |
| 服务端 A | `grpc-go` `:50051`（参考 gRPC 实现，只讲 gRPC 协议） |
| 服务端 B | `connect-go` handler `:50052`（同一服务同时讲 gRPC / Connect / gRPC-Web） |
| 客户端 | `connect-go` 生成的 `OrderServiceClient`，仅通过 `Request.Header()` 加信封头；**未改客户端库** |
| 运行 | `./run.sh` → `results/probe-output.json`、`results/probe-table.md`、`results/server.log` |

## 结果矩阵（4 个客户端 × 12–13 个用例，合计 50/50）

| 客户端 → 服务端 | 协议 | 用例数 | 通过 |
|---|---|---|---|
| connect-go → grpc-go(:50051) | gRPC (h2c) | 13（含 bidi） | 13 |
| connect-go → connect-go(:50052) | gRPC (h2c) | 13（含 bidi） | 13 |
| connect-go → connect-go(:50052) | Connect + JSON (h2) | 12（无 bidi） | 12 |
| connect-go → connect-go(:50052) | gRPC-Web | 12（无 bidi） | 12 |

全部用例：`unary_get_ok`、`unary_create_idempotent`、`missing_deadline`、`expired_deadline`、`unknown_dubbox_header`、`client_supplied_principal`、`schema_hash_mismatch`、`write_missing_idempotency_key`、`error_policy_denied`、`error_budget_exhausted`、`error_grpc_code_passthrough`、`server_stream_ok`、`bidi_chat_ok`。

## 通过标准对照（白皮书 8.1）

| 通过标准 | 实测 |
|---|---|
| 无需改造即可完成调用与流式 | connect-go 客户端仅 `RequestHeader().Set(...)` / `req.Header().Set(...)`；unary、server-stream、bidi 全部成功；server 日志记录到 `dubbox-deadline` 换算的剩余毫秒（如 `deadline_in_ms=4997`） |
| gRPC 生态不因信封头报错 | grpc-go 对 9 个 `dubbox-*` 自定义 metadata 全部接受；错误体通过 gRPC trailer 的 `grpc-status-details-bin` 携带 `google.rpc.ErrorInfo`，connect-go 客户端可解析出 `reason` 与 `metadata` |

## 关键观察

1. **信封头就是 HTTP 头**：gRPC、Connect+JSON、gRPC-Web 三种协议上同一份 `envelope.Validate` 逻辑生效，返回同构错误 `ErrorInfo{reason, metadata}`。
2. **未知 `dubbox-*` 头直接拒绝**：`dubbox-routing-hint` → `INVALID_ARGUMENT / DUBBOX_UNKNOWN_HEADER`（安全默认：不静默忽略）。
3. **身份头不可伪造**：客户端自带 `dubbox-principal` → `PERMISSION_DENIED / DUBBOX_PRINCIPAL_CLIENT_SUPPLIED`（生产由 mTLS 层注入）。
4. **缺 deadline 拒绝、过期 deadline 拒绝**：分别为 `INVALID_ARGUMENT / DUBBOX_DEADLINE_REQUIRED` 与 `DEADLINE_EXCEEDED / DUBBOX_DEADLINE_EXPIRED`，不同于 gRPC 默认无限等待。
5. **schema-hash 漂移立刻失败**：`INVALID_ARGUMENT / DUBBOX_SCHEMA_MISMATCH`，metadata 带 `expected_hash` 与 `actual_hash`（实测 `f68924144f6a6112…`）。
6. **幂等键在信封里**：写方法无 `dubbox-idempotency-key` → `DUBBOX_IDEMPOTENCY_KEY_REQUIRED`；同键两次创建返回同一对象。
7. **扩展码映射**：`DUBBOX_POLICY_DENIED`→`PERMISSION_DENIED`(7)、`DUBBOX_BUDGET_EXHAUSTED`→`RESOURCE_EXHAUSTED`(8)，并带 `policy_id` / `scope` / `retry_after_ms` / `limit`。

## 边界与未验证项

- 明文 h2c 测试，未包含 mTLS 与 `principal` 传输层注入的真实链路（留待 P1）。
- schema-hash 在本实验中由客户端启动时从编译进二进制的 descriptor 计算（语义等价于 codegen 写入）。
- Connect+JSON 与 gRPC-Web 不支持双向流，bidi 用例仅跑在 gRPC 协议上。
- 未测 grpc-java 客户端（E2/E3 中会引入 grpc-java 与 Dubbo Triple，形成第二个生态实现交叉验证）。
