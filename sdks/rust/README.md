# dubbox (Rust SDK)

Dubbox/1 第四种语言实现（`sdks/rust`，主题 19 生态）：HTTP/2 + mTLS 上的调用信封（spec 0.8）、
两层错误模型、预算令牌验签、流式调用，以及跨语言 conformance 与差分 fuzz 的两个执行器。

- 传输：`h2 0.4`（HTTP/2 客户端）+ `tokio` + `rustls 0.23`（ring provider，TLS1.2/1.3 + mTLS）
- 运行时依赖只在 SDK 侧（`Cargo.toml`）；不引入 serde（fuzz runner 手写最小 JSON 解析）
- 与 Go / TS SDK 同口径：头值校验（RFC 9113 §8.2.1）、trailers-only 错误归一化（spec §4.4）、
  错误 HTTP 映射（413 语义覆盖 / 429）、`DUBBOX_*` 语义 reason + gRPC 基础码

## 快速开始

```rust
use dubbox::{Client, ClientOptions, CallOptions};

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let client = Client::new(ClientOptions {
        address: "https://127.0.0.1:9446".into(),
        ca_file: Some("certs/ca.pem".into()),
        cert_file: Some("certs/client.pem".into()),
        key_file: Some("certs/client.key".into()),
        timeout_ms: 10_000,
    })?;
    let body = client.call(
        "dubbox.conformance.v1.Echo/Echo",
        b"hello",
        &CallOptions { schema_hash: "<descriptor sha-256>".into(), deadline_ms: 1799999999000, ..Default::default() },
    ).await?;
    println!("{}", body.len());
    Ok(())
}
```

三证书全缺省时退化为明文 `http://`（仅测试 / loopback，与 Go SDK 同口径）。

## API

| 目标 | 方法 |
|---|---|
| 信封调用（自动补 `dubbox-version` / `deadline` / `schema-hash` / 可选幂等键/预算） | `Client::call(method, body, &CallOptions)` |
| 原始 unary（头集原样发送，夹具断言用） | `Client::unary(method, &headers, body)` |
| 流式（server-stream / bidi 一次性发帧） | `Client::stream(method, &headers, &[frames])` |
| 全双工 / 客户端流 | `Client::new_stream(...)` → `send` / `close_send` / `recv` / `response_headers` / `grpc_code` / `cancel` / `close` |

错误类型 `SdkError::{Dubbox(DubboxError), Transport(TransportError)}`：
`DubboxError { code, grpc, grpc_code, http_status, retryable, retry_after_ms, fix_hint, details }`。
预算令牌验签：`dubbox::budget::parse(token, &keys, now_epoch_sec)`（`keys: kid → 密钥字节`，与
`spec/conformance/golden/budget-vectors.json` 逐字节一致）。

## 跨语言 conformance

```bash
# 先构建 Java 内核（ConformanceServer），再跑 Rust 测试
JAVA_HOME="$HOME/.jenv/versions/25.0.3" mvn -B -q -pl dubbox-transport-http -am package -DskipTests
cd sdks/rust && JAVA_HOME="$HOME/.jenv/versions/25.0.3" cargo test
```

- `tests/conformance_test.rs`（**18 个测试**）：自行拉起 Java `ConformanceServer`（mTLS，随机端口），
  覆盖 `spec/conformance/cases.json` 28 用例——黄金帧逐字节、unary 回显 / 幂等重放、6 个信封拒绝、
  `message_too_large`(5 MiB)、`rate_limited_per_principal`(GA-03 容差 1..20)、服务端三类错误、
  `unknown_method`、`server_stream_ok` / `bidi_chat_ok`、`budget_calls_exhausted`（第 1–3 次成功、第 4 次起稳定拒绝）、
  `legacy_no_envelope`（bridge 端点可通、原生端点拒绝）、`client_stream_ok`、`full_duplex_ok`（未半关闭即收）、
  `cancel_stream_ok`（`cancel` 后 `StreamStats.active` 归零 ≤ `release_ms`）、`deadline_stream_ok`（grpc-timeout）、
  `wire_ctrl_char_rejected`、`priority_*`、`budget_invalid_signature` / `budget_expired`、
  `idempotent_replay_ok` / `idempotency_conflict`。
- `tests/sdk_test.rs`（**8 个测试**）：错误归一化（§4.4 容错读取）、预算令牌（golden 向量逐字节 / 四个负向 cause）、
  头值校验（RFC 9113 §8.2.1）。
- 环境变量 `DUBBOX_CONFORMANCE_TARGET=https://host:port` 可指向外部服务端（跨主机集成验证）。

## 差分 fuzz 执行器

| 二进制 | 用途 | 调用方 |
|---|---|---|
| `dubbox-wire-diff <cases.tsv>` | wire 头集 → 归一化错误（`grpc_status_from` / `error_from` 生产路径） | `spec/conformance/wire_fuzz.py --langs java,go,ts,rust` |
| `dubbox-fuzz-runner` | 读 `DUBBOX_FUZZ_CASES`，逐条发原始 unary，输出规范化 JSONL 到 `DUBBOX_FUZZ_OUT` | `scripts/fuzz.sh` |

`spec/conformance/wire_fuzz.py` 默认语言集已含 `rust`；`scripts/fuzz.sh` 在 `cargo` 可用时自动追加
`--rust` 参与 `fuzz_diff.py` 的多方一致性比对（缺 cargo 时跳过并打印提示）。

## 边界与已知限制

- `h2` 流控：请求体一次交给 `h2` 缓冲（与 Go/TS 缓冲整包同口径），不手动等待窗口；超过 4 MiB 的请求由
  服务端 `DUBBOX_MESSAGE_TOO_LARGE` 拒绝（5 MiB 用例已覆盖）。
- `cancel` 发 `RST_STREAM(CANCEL)`；服务端流资源释放由 `ConformanceServer` 的 `StreamStats` 观测（≤100 ms 验收通过）。
- 未实现：HTTP/3、`ClientStream` 的多 writer 并发（单 writer / 单 reader 语义，与 Go/TS 一致）。
- `Cargo.lock` 随仓库提交，便于离线可复现构建；`target/` 忽略。
