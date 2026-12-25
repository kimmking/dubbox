# Dubbox 规范（spec/）

> P-1 阶段产出。规范先行于实现：任何语言的实现都以这里的文档 + Schema + 夹具为唯一真相源。

## 目录

| 文件 | 内容 |
|---|---|
| [`dubbox-1.md`](dubbox-1.md) | Dubbox/1 线上协议规范 0.5：术语、线格式、调用信封、错误模型（含 `DUBBOX_UNAVAILABLE`、`DUBBOX_MESSAGE_TOO_LARGE`、`DUBBOX_RATE_LIMITED`）、预算令牌、策略限额执行语义、§2 抗 DoS 默认限额（主题 11）、§8 洁净室契约（Echo proto/descriptor + 中立执行器）、默认值 |
| [`schema/envelope-headers.schema.json`](schema/envelope-headers.schema.json) | 信封头集 JSON Schema（draft 2020-12） |
| [`schema/error-body.schema.json`](schema/error-body.schema.json) | 错误体 JSON Schema（reason ↔ 基础码 ↔ HTTP 联动） |
| [`conformance/cases.json`](conformance/cases.json) | 一致性用例 0.5：22 个用例（E1 信封/错误模型 + E4 预算超限 + E3 迁移桥 + 0.3 策略限额 2 用例 + P2 流式 + P3 取消/超时 + fuzz 回归），含执行器字段 `endpoint`/`body_bytes`/`prime_calls`/`repeat_calls`/`grpc_timeout`/`stats_endpoint`；用例数由 `compliance_check.py` 与规范对齐 |
| [`conformance/proto/dubbox/conformance/v1/echo.proto`](conformance/proto/dubbox/conformance/v1/echo.proto) + [`echo.pb`](conformance/echo.pb) | 一致性契约 descriptor set（`build_echo.sh` 复现，schema-hash `a4f44c04…`，已注册 `registry.json`） |
| [`conformance/golden/`](conformance/golden/) | 黄金帧：68 字节消息的 unary gRPC 帧逐字节比对 |
| [`conformance/validate.py`](conformance/validate.py) | 夹具自检：`python3 validate.py`，22 用例 + 2 黄金帧全过（需 jsonschema ≥ 4） |
| [`conformance/runner.py`](conformance/runner.py) | 中立一致性执行器（仅 Python 标准库；HTTP/2 + HPACK/Huffman + 流控）：对任意按规范实现的服务端跑 22 用例，洁净室验收与第三方互认 |
| [`registry.json`](registry.json) | schema registry：descriptor → `schema-hash` 注册表（`dubbox-schema-registry` CLI 注册/校验；含方法签名），CI 门禁校验 |
| [`../scripts/ci.sh`](../scripts/ci.sh) | CI 门禁：spec 夹具 → compliance 矩阵 → Java 全量测试 → schema registry（verify/lint/check）→ Go/TS conformance → wire/信封差分 fuzz，一条命令 |
| [`compliance.json`](compliance.json) | **主题 13：规范 ↔ 实现符合性矩阵**（36 条 MUST/MUST NOT 条款 → 实现位置 → 测试/夹具；36 covered / 0 partial / 0 gap），由 [`conformance/compliance_check.py`](conformance/compliance_check.py) 门禁校验 |
| [`../experiments/p12-cleanroom/`](../experiments/p12-cleanroom/) | **主题 12：洁净室复现**（Node 标准库 server + 中立 runner 22/22 + 规范缺口清单 [`SPEC-GAPS.md`](../experiments/p12-cleanroom/SPEC-GAPS.md)） |
| [`../sdks/typescript/`](../sdks/typescript/) | TypeScript SDK + 跨语言 conformance（P2）：`bash run.sh` 拉起 Java `ConformanceServer`，22 用例全执行（另加 `unknown_method`），读本目录同一夹具断言 |
| [`../sdks/go/`](../sdks/go/) | Go SDK + 跨语言 conformance（P2，零第三方依赖）：`go test ./...` 拉起同一 `ConformanceServer`，同一夹具 22 用例全执行（另加 `unknown_method`）；`DUBBOX_CONFORMANCE_TARGET` 可指向外部服务端做跨主机验证 |

## 0.2 的边界

- **吸收实测**：E1 50/50 断言的错误码体系（两层：`DUBBOX_*` reason + 基础 gRPC 码）、E3 的迁移桥端点与 `ErrorInfo` 要求、E4 预算超限的 `scope/limit/retry_after_ms` 字段与 429 语义、E2 的 `TCP_NODELAY=true` 默认值。
- **0.2（2026-12-22）**：新增 `DUBBOX_UNAVAILABLE`（14/503，retryable=true，客户端无健康端点/建连失败），`DUBBOX_POLICY_DENIED` metadata 补 `fix_hint`，明确 mTLS principal 由传输层从对端证书 SPIFFE SAN URI 注入。
- **0.3（2026-12-23）**：新增 `DUBBOX_MESSAGE_TOO_LARGE`（8/413，`limit_bytes`/`actual_bytes`）与 `DUBBOX_RATE_LIMITED`（8/429，retryable=true，`limit_qps`/`retry_after_ms`）；新增 §4.5 策略限额（`max_message_bytes` / `max_qps_per_principal`）的数据面执行语义与判定顺序。
- **0.4（2026-12-25）**：主题 11——§2 规则 4 明确默认 4 MiB 不依赖策略源、并发流上限服务端强制（`RST_STREAM(REFUSED_STREAM)`）；新增 §2 规则 5 抗 DoS 默认限额（`SETTINGS_MAX_HEADER_LIST_SIZE=16384` / 头数量 128 / 压缩头块 16 KiB / `CONTINUATION` 重组 / `RST_STREAM` 与 `PING` 每秒 100 帧 / 连接级请求体累积 8 MiB / 全双工入站队列 256）；§4.5 规则 4 消除与默认上限的矛盾；§8 用例数 14 → 22 与夹具对齐。
- **0.5（2026-12-26）**：主题 12 洁净室——固定 `dubbox-schema-hash` 口径（整份 FileDescriptorSet 字节 SHA-256）并补齐 Echo `echo.proto`/`echo.pb` 契约与 `build_echo.sh`；`cases.json` 补全执行字段与 reject 目标 `endpoint`；新增 `runner.py` 中立执行器；明确 gRPC 错误 trailers 头名映射、`grpc-timeout` 与 `dubbox-deadline` 取更严、`message_too_large` 的 `actual_bytes` 计数口径、`DUBBOX_SIMULATED` 一致性夹具语义、Echo 演示端点策略参数与无 principal 的匿名计数键；缺口与处置见 `experiments/p12-cleanroom/SPEC-GAPS.md`。
- **未定事项 / 设计决策**：HTTP/3 形态的信封头细节、`dubbox-budget` 的 HMAC 算法参数与密钥分发（GA-16，属主题 16 控制面规范）、写方法 descriptor 注解（GA-19）、gRPC 错误 `:status`（GA-21）、多违规判定优先级（GA-22）、幂等重放缓存语义（GA-23）；完整清单见 `experiments/p12-cleanroom/SPEC-GAPS.md`。
- 0.1 的用例与 Schema **可执行**：改任何一条规则后跑 `validate.py`，不一致立刻暴露。
