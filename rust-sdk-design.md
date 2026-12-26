# P19-RESULTS：Rust SDK 与四语差分（主题 19 生态，2026-12-26）

> 结论先行：**第四种语言实现 `sdks/rust` 交付并通过全部验证**——26 个测试（conformance 18 + 单元 8）全绿；两个 fuzz 执行器接入既有门禁：wire fuzz **四语 60 例 oracle 偏差 0 / 跨语言差异 0**，信封 fuzz **四语 200 例 diffs=0**；CI 由 8 步扩为 **9 步**（新增 Rust SDK），9/9 PASS。Rust 侧预算令牌验签与 `spec/conformance/golden/budget-vectors.json` **逐字节一致**。

## 1. 为什么是 Rust

| 维度 | 说明 |
|---|---|
| 生态补齐 | 现有 Java（内核）/ Go（仅标准库）/ TS（`node:http2`）三种；Rust 是云原生网关、代理（Envoy/数据面/WASM）与 CLI 工具的主流语言，与 Dubbox「0 运行时传递依赖 + 控制面外置」定位天然匹配 |
| 独立传输栈 | Rust 版直接用 `h2 0.4` 客户端（不是 hyper），显式控制 HPACK / 帧边界 / 流取消，与 Java 手写 `H2Server` 形成**两套独立实现**互证 |
| 已有 Rust 资产 | P8 的 WASM 策略模块已是真实 Rust（`experiments/wasm-policy/`，93–211 ns/判定），Rust SDK 让策略作者可直接在同一语言生态里接入 |
| 验证价值 | 第四方实现按同一 `cases.json` 28 用例 + 两套 fuzz 夹具验证，可暴露规范歧义（本轮实际暴露并修掉 3 个实现层缺陷，见 §4） |

## 2. 交付物

| 文件 | 行数 | 说明 |
|---|---:|---|
| `sdks/rust/Cargo.toml` / `Cargo.lock` | 36 / 随仓库 | 依赖：`tokio`（net/time/sync/rt）、`h2 0.4`、`http 1`、`bytes 1`、`rustls 0.23`（ring）+ `tokio-rustls 0.26` + `rustls-pemfile 2`、`hmac 0.12`、`sha2 0.10`；**不引入 serde 运行时**（fuzz runner 手写最小 JSON） |
| `sdks/rust/src/lib.rs` | 786 | 客户端（`Client::new/unary/stream/call/new_stream`）、两层错误模型（`DubboxError`/`TransportError`/`SdkError`）、§4.4 容错读取（`parse_grpc_status`/`parse_retry_after_ms`/`error_from`）、头值校验（RFC 9113 §8.2.1）、`ClientStream`（`send`/`close_send`/`recv`/`response_headers`/`grpc_code`/`cancel`/`close`） |
| `sdks/rust/src/budget.rs` | 161 | 预算令牌 v1 验签：`canonical` / `sign` / `parse`（HMAC-SHA256、30s 偏差、四个 `cause`：malformed/unknown_kid/bad_signature/expired、fail-closed） |
| `sdks/rust/src/bin/wire_diff.rs` | 63 | wire 差分 fuzz 执行器（TSV → TSV，走生产路径 `grpc_status_from`/`error_from`） |
| `sdks/rust/src/bin/fuzz_runner.rs` | 272 | 信封差分 fuzz 执行器（读 `DUBBOX_FUZZ_CASES`，输出规范化 JSONL） |
| `sdks/rust/src/bin/server.rs` | 950 | 第三种服务端实现 `dubbox-server`（`h2::server` + tokio；明文 h2c / mTLS；runner 28/28）——见 `RUST-SERVER-RESULTS.md` |
| `sdks/rust/tests/conformance_test.rs` | 626 | 18 个测试对 `spec/conformance/cases.json` **28 用例**逐字段断言（自拉 Java `ConformanceServer`，mTLS，随机端口；支持 `DUBBOX_CONFORMANCE_TARGET` 跨主机模式） |
| `sdks/rust/tests/sdk_test.rs` | 171 | 8 个单测：§4.4 容错读取、错误映射（含 413/429 分叉）、头值校验、预算令牌 golden 向量与四个负向 cause |
| `sdks/rust/README.md` | 87 | API、conformance、fuzz 执行器、边界 |

## 3. 验证结果

### 3.1 测试

| 项 | 结果 |
|---|---|
| `cargo test`（`tests/conformance_test.rs`） | **18 passed / 0 failed**（4.16 s）；覆盖 28 用例：黄金帧逐字节、unary 回显 / 幂等重放、6 个信封拒绝、`message_too_large`(5 MiB)、`rate_limited_per_principal`(GA-03 容差 1..20)、3 个服务端错误、`unknown_method`、`server_stream_ok`/`bidi_chat_ok`、`budget_calls_exhausted`（第 1–3 次成功、第 4 次起稳定拒绝）、`legacy_no_envelope`（bridge 可通/原生拒绝）、`client_stream_ok`、`full_duplex_ok`（未半关闭即收）、`cancel_stream_ok`（`StreamStats.active` 归零 ≤ `release_ms`）、`deadline_stream_ok`(grpc-timeout)、`wire_ctrl_char_rejected`、`priority_*`、`budget_invalid_signature`/`budget_expired`、`idempotent_replay_ok`/`idempotency_conflict` |
| `cargo test`（`tests/sdk_test.rs`） | **8 passed / 0 failed** |
| 四语 wire fuzz（`--langs java,go,ts,rust`，60 例） | `oracle 偏差=0 跨语言差异=0` |
| 四语信封 fuzz（`scripts/fuzz.sh`，200 例） | `ok=131, error=69, diffs=0` |
| CI | `scripts/ci.sh` **9/9 PASS**（原 8 步 + 步骤 9 `rust sdk`），含 nightly fuzz 口径 |
| 预算令牌 golden 向量 | `budget::sign(canonical(...))` 产出与 `budget-vectors.json` 的 `valid` 向量**逐字节一致** |

### 3.2 CI 变更

- `scripts/ci.sh`：新增步骤 9 `cd sdks/rust && JAVA_HOME=... cargo test --quiet`（缺 `cargo` 记 SKIP，`--allow-skip` 语义不变）；步骤 7/8 名称与语言集更新为 `java/go/ts/rust`。
- `spec/conformance/wire_fuzz.py`：新增 `run_rust`（`DUBBOX_RUST_BUILD=0` 可跳过 `cargo build` 复用已有二进制）；`--langs` 默认改为 `java,go,ts,rust`。
- `scripts/fuzz.sh`：`cargo` 可用时自动追加 `--rust` 参与 `fuzz_diff.py` 多方比对，失败/缺失时打印提示并继续。
- `spec/conformance/fuzz_diff.py`：`--rust` 可选参数，参与逐 id 预期与三方→多方一致性比对。

## 4. 实现层缺陷与修复（本轮实际暴露）

| # | 现象 | 根因 | 修复 |
|---|---|---|---|
| 1 | 全部 TLS 测试 panic：`Could not automatically determine the process-level CryptoProvider` | rustls 0.23 启用 `ring` 特性后仍需显式安装 provider | `dubbox::init_crypto_provider()`（`Once` 安装 `ring` provider，`Client::new` 自动调用） |
| 2 | 4 MiB 级请求使 fuzz runner 挂死 | `send_all` 按 `poll_capacity` 等窗口，而服务端 `TooLarge` 已拒绝不再消耗数据 → 死锁；Go/TS 是整包缓冲 | 改为 `send_data` 整包交给 h2 缓冲（与 Go/TS 同口径），并给发送加超时 |
| 3 | 200 例 fuzz runner 挂死（连首行日志都不出） | `fuzz_runner.rs` 的 JSON 解析在遇到顶层 `}` 时未递进 → 死循环 | 恢复 `p.i += 1`（清理告警时误删） |
| 4 | 200 例 runner 超时（解析耗时）| `string()` 对非 ASCII 字节做「剩余全文」UTF-8 校验 → 63 MB 输入 O(n²) | 按首字节推长度局部解码 |

> 说明：#2/#3/#4 只在「大 body 用例」路径触发，小样本（12/60 例）不暴露；这也说明**多语言差分 + 大样本**对发现实现缺陷是必要的。

## 5. 复现

```bash
cd /Users/kimmking/git/apache/dubbox
# 1) Java 内核（供 conformance_test 自拉 ConformanceServer）
JAVA_HOME="$HOME/.jenv/versions/25.0.3" PATH="$JAVA_HOME/bin:/opt/homebrew/bin:$PATH" \
  mvn -B -q -pl dubbox-transport-http -am package -DskipTests
# 2) Rust 26 测试
cd sdks/rust && JAVA_HOME="$HOME/.jenv/versions/25.0.3" cargo test
# 3) wire fuzz 四语
cd ../.. && python3 spec/conformance/wire_fuzz.py run --seed 20261224 --n 60 --langs java,go,ts,rust
# 4) 信封 fuzz 四语（需 Go/Node/cargo）
JAVA_HOME="$HOME/.jenv/versions/25.0.3" PATH="$JAVA_HOME/bin:/opt/homebrew/bin:$PATH" bash scripts/fuzz.sh 200 20261225
# 5) 完整 CI 9 步
PYTHONPATH="/opt/homebrew/Cellar/glances/4.5.8/libexec/lib/python3.15/site-packages" \
  JAVA_HOME="$HOME/.jenv/versions/25.0.3" PATH="$JAVA_HOME/bin:/opt/homebrew/bin:$PATH" bash scripts/ci.sh
```

## 6. 边界与未做

- Rust SDK 的依赖（`h2`/`tokio`/`rustls` 等）属 SDK 侧；**内核（Java 三模块）仍 0 第三方运行时依赖**，两者口径不冲突。
- `h2` 库自身流量控制（SETTINGS/PING/GOAWAY）由库处理；Rust SDK 不做额外重连与连接池（单连接多路复用，与 TS 一致）。
- 未实现：HTTP/3、`ClientStream` 多 writer 并发、Rust 侧 schema-hash 计算（复用 Java 产物或外部工具）。
- 主题 19 其余项：② 四语能力对等表已补（`SDK-PARITY.md`，并关闭 Go/TS 预算验签缺口：+2 Go 测试、+3 TS 测试）；① ProtoJson 官方用例对照 与 ③ 官方 MCP/A2A 客户端互操作仍待。
