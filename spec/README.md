# Dubbox 规范（spec/）

> P-1 阶段产出。规范先行于实现：任何语言的实现都以这里的文档 + Schema + 夹具为唯一真相源。

## 目录

| 文件 | 内容 |
|---|---|
| [`dubbox-1.md`](dubbox-1.md) | Dubbox/1 线上协议规范 0.3：术语、线格式、调用信封、错误模型（含 `DUBBOX_UNAVAILABLE`、`DUBBOX_MESSAGE_TOO_LARGE`、`DUBBOX_RATE_LIMITED`）、预算令牌、策略限额执行语义、默认值 |
| [`schema/envelope-headers.schema.json`](schema/envelope-headers.schema.json) | 信封头集 JSON Schema（draft 2020-12） |
| [`schema/error-body.schema.json`](schema/error-body.schema.json) | 错误体 JSON Schema（reason ↔ 基础码 ↔ HTTP 联动） |
| [`conformance/cases.json`](conformance/cases.json) | 一致性用例 0.3：17 个用例（E1 13 用例 + E4 预算超限 + E3 迁移桥 + 0.3 策略限额 2 用例） |
| [`conformance/golden/`](conformance/golden/) | 黄金帧：68 字节消息的 unary gRPC 帧逐字节比对 |
| [`conformance/validate.py`](conformance/validate.py) | 夹具自检：`python3 validate.py`，17 用例 + 2 黄金帧全过（需 jsonschema ≥ 4） |
| [`registry.json`](registry.json) | schema registry：descriptor → `schema-hash` 注册表（`dubbox-schema-registry` CLI 注册/校验；含方法签名），CI 门禁校验 |
| [`../scripts/ci.sh`](../scripts/ci.sh) | CI 门禁：spec 夹具 → Java 全量测试 → schema registry（verify/lint/check）→ Go/TS conformance，一条命令 |
| [`../sdks/typescript/`](../sdks/typescript/) | TypeScript SDK + 跨语言 conformance（P2）：`bash run.sh` 拉起 Java `ConformanceServer`，17 用例全执行（另加 `unknown_method`，共 19 测试、0 N/A），读本目录同一夹具断言 |
| [`../sdks/go/`](../sdks/go/) | Go SDK + 跨语言 conformance（P2，零第三方依赖）：`go test ./...` 拉起同一 `ConformanceServer`，同一夹具 17 用例全执行（另加 `unknown_method`，共 19 测试、0 Skip）；`DUBBOX_CONFORMANCE_TARGET` 可指向外部服务端做跨主机验证 |

## 0.2 的边界

- **吸收实测**：E1 50/50 断言的错误码体系（两层：`DUBBOX_*` reason + 基础 gRPC 码）、E3 的迁移桥端点与 `ErrorInfo` 要求、E4 预算超限的 `scope/limit/retry_after_ms` 字段与 429 语义、E2 的 `TCP_NODELAY=true` 默认值。
- **0.2（2026-12-22）**：新增 `DUBBOX_UNAVAILABLE`（14/503，retryable=true，客户端无健康端点/建连失败），`DUBBOX_POLICY_DENIED` metadata 补 `fix_hint`，明确 mTLS principal 由传输层从对端证书 SPIFFE SAN URI 注入。
- **0.3（2026-12-23）**：新增 `DUBBOX_MESSAGE_TOO_LARGE`（8/413，`limit_bytes`/`actual_bytes`）与 `DUBBOX_RATE_LIMITED`（8/429，retryable=true，`limit_qps`/`retry_after_ms`）；新增 §4.5 策略限额（`max_message_bytes` / `max_qps_per_principal`）的数据面执行语义与判定顺序。
- **未定事项**：HTTP/3 形态的信封头细节、`dubbox-budget` 的 HMAC 算法参数（在 0.2 定稿）、预算令牌的签发端点（属控制面规范，不在 Dubbox/1）。
- 0.1 的用例与 Schema **可执行**：改任何一条规则后跑 `validate.py`，不一致立刻暴露。
