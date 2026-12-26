# Rust 服务端实现（第二种服务端语言）结果 — 2026-12-26

> 结论先行：**`sdks/rust/src/bin/server.rs`（`dubbox-server`）用 `h2::server` + `tokio` 实现 `cases.json` 28 用例的全部端点与错误语义，中立执行器 `runner.py` 实测 28/28 PASS；Rust 客户端对其 mTLS 跑完 18 项 Rust conformance 全过。** 这是继 Java `H2Server`、Node 洁净室（`experiments/p12-cleanroom/server.mjs`）之后的**第三套独立服务端实现**，用于交叉验证规范可复现性。CI 扩为 **10 步**（步骤 10 `rust server conformance (runner.py)`）。

## 1. 交付物

| 文件 | 说明 |
|---|---|
| `sdks/rust/src/bin/server.rs` | Rust 服务端：`dubbox-server --port <p> [--bridge-port <b>] [--host 127.0.0.1] [--tls-cert c --tls-key k --tls-ca a]`；明文 h2c（prior knowledge）或 mTLS（needClientAuth + ALPN h2） |
| `scripts/rust_server_check.sh` | 编译 `dubbox-server` → 随机空闲端口启动 → `runner.py --port --bridge-port` → 28/28 才退出 0；CI 步骤 10 |
| `sdks/rust/README.md` | 服务端用法与能力范围 |

覆盖端点（与 `cases.json` 对齐）：`Echo` / `Create` / `TooLarge` / `Budget` / `BudgetCalls` / `Deny` / `Passthrough` / `RateLimit`(50 qps) / `StreamStats` / `StreamN` / `Chat` / `Collect` / `Slow` / `ChatDuplex`(增量回显) / `Hang`(取消计数)；信封校验（§3 规则 5 固定优先级：principal → 未知头 → version → deadline → schema-hash）、预算令牌验签（§5，`budget::parse`）、幂等重放/冲突（§6.1，进程内存储）、4 MiB 上限、未知方法与未知路径 → 404/`DUBBOX_UNKNOWN_METHOD`、`bridge` 端口（跳过信封校验，无信封可通）。

## 2. 验证结果

| 验证 | 结果 |
|---|---|
| `bash scripts/rust_server_check.sh`（明文 h2c，中立 `runner.py`） | **28/28 PASS**（`conformance runner: 28/28 PASS`，exit 0） |
| Rust 客户端 → Rust 服务端 mTLS（`DUBBOX_CONFORMANCE_TARGET` + `DUBBOX_CONFORMANCE_BRIDGE_TARGET`） | **18/18 passed**（`cargo test --test conformance_test`，0.41–0.43s，连跑 3 次稳定） |
| Rust 客户端 → Java `ConformanceServer` mTLS（既有路径回归） | **18/18 passed** |
| CI | `scripts/ci.sh` **10/10 PASS**（fuzz=50 验证） |

## 3. 口径差异与修复（实现层，均对照规范/Java 服务端）

| # | 现象 | 根因 | 修复 |
|---|---|---|---|
| 1 | `runner.py` 首轮 8/28 PASS：大量 `stream not ended; :status=None` | `send_response` 的响应构造里带了 `:status` 伪头（`http::Response::builder()` 会自行生成，不能手写伪头） | 去掉伪头，只用 `StatusCode::OK` |
| 2 | `IdempotentWrite` 回显多一层 gRPC 帧 | 存的是整帧请求体而非首条消息 | 存/回 `first_msg`（按请求形态取消息） |
| 3 | `ChatDuplex` 无增量回显 | 先缓冲完整请求体再处理，客户端永远等不到回显 | 在处理其它端点前早退，边收帧边 `send_data` 回显，结束时 `send_trailers(grpc-status: 0)` |
| 4 | `cancel_stream_ok` 未计 `cancelled` | `recv.data()` 收到 RST 报错走的是 `dl_task` 分支 | 在 `dl_task` 结束路径按 `cancelled_flag` 增加 `stats.cancelled` |
| 5 | 客户端 → Rust 服务端大量 grpc 13 | Rust/Go/TS 客户端发的是 `content-type: application/dubbox+proto`（Binary 形态，不加 gRPC 帧），而服务端按 gRPC 帧解析 | 引入 `classify_body`（Framed/Raw）与 `is_grpc(content-type)`：gRPC 形态始终加帧；Binary 形态按请求形态原样回显 |
| 6 | 成功响应缺 `grpc-status: 0` → runner FAIL | `send_ok` 曾用 DATA+END_STREAM 结束 | 统一 `send_with_trailers(..., true)`：成功响应以 trailing HEADERS(`grpc-status:0`) 结束（spec §4.4 GA-14，Java 服务端同） |
| 7 | `fix_hint` 断言不符 | Rust 服务端把 `message` 填进了 `grpc-message`；Java 服务端把 **`fixHint`** 填进 `grpc-message` | 对齐 Java：`grpc-message = fixHint`；并把 `DUBBOX_VERSION_REQUIRED` 的 fix_hint 改为 `"Add dubbox-version: 1 to the request headers."`（与 `cases.json` 一致） |
| 8 | bridge 端口 TLS 下不通 | TLS 分支没有处理 `bridge_listener` | 统一主监听与 bridge 共用一个 `TlsAcceptor`（无 TLS 时走明文） |
| 9 | 首次跨实现测试 1/18 flaky | Java `ConformanceServer` 刚 spawn 即跑测试（端口就绪但未完成首轮初始化） | 外部目标模式改用等待 + 重跑；连续 3 次稳定 18/18 |

## 4. 复现

```bash
cd /Users/kimmking/git/apache/dubbox
# 1) 明文 h2c + 中立 runner（28/28）
bash scripts/rust_server_check.sh
# 2) Rust 服务端 mTLS + Rust 客户端 conformance（18/18）
bash -c '
set -e
CERT=dubbox-transport-http/certs
./sdks/rust/target/debug/dubbox-server --port 19690 --bridge-port 19691 \
  --tls-cert $CERT/server.pem --tls-key $CERT/server.key --tls-ca $CERT/ca.pem &
SRV=$!; sleep 1
trap "kill $SRV" EXIT
cd sdks/rust && DUBBOX_CONFORMANCE_TARGET=https://127.0.0.1:19690 \
  DUBBOX_CONFORMANCE_BRIDGE_TARGET=https://127.0.0.1:19691 \
  DUBBOX_CONFORMANCE_CERTS=../../$CERT cargo test --test conformance_test
'
# 3) 完整 10 步 CI
JAVA_HOME="$HOME/.jenv/versions/25.0.3" PATH="$JAVA_HOME/bin:/opt/homebrew/bin:$PATH" \
  PYTHONPATH="/opt/homebrew/Cellar/glances/4.5.8/libexec/lib/python3.15/site-packages" bash scripts/ci.sh
```

## 5. 边界

- 仅覆盖 conformance 演示端点与规范错误路径；不含治理链（Resolver/Balancer/策略引擎/账本/遥测），不含 `dubbox-transport-h3` 形态。
- 幂等存储/预算计数/限流桶均为进程内（与 Node 洁净室同口径）；跨副本共享不在本实现范围。
- `StreamStats` 统计「活跃流/取消流」；`Hang` 的取消计数依赖客户端 RST_STREAM(CANCEL)。
- 明文 h2c 仅用于 `runner.py` 与本地测试（spec §2 规则 6：明文仅 loopback + 显式 plaintext）；TLS 模式强制 mTLS（needClientAuth）。
