# 05 · 验证体系、阶段结论与后续路线

> 本篇回答"这些结论有多可信、还差什么才能闭环、接下来先做什么"。  
> 状态基线：2026-12-26，`main`（主题 14–19 与 bench-host 复核收尾；最近提交 `bb39794`）。性能数字见 [04-performance-results.md](04-performance-results.md)。
> 机器口径：远程 Linux 测试机统一称 **bench-host**（结果文档与待办文件名保留历史编号）；未在 bench-host 复跑的验证项一律保持 `pending`。bench-host 已于 2026-12-26 恢复并完成全部复核（`../P20-RESULTS.md`、`../P21-RESULTS.md`）。

## 5.1 验证体系：七层

| 层 | 资产 | 证明什么 | 当前状态 |
|---|---|---|---|
| ① 规范与夹具（P-1） | `spec/dubbox-1.md`（0.9）+ 2 个 JSON Schema + `cases.json`（28 用例）+ 2 黄金帧 + `budget-vectors.json` + Echo `proto/echo.pb` + `validate.py` + `compliance_check.py` + `runner.py` | 规范可执行、错误模型/信封/限额/预算验签/幂等重放契约一致、MUST 条款有实现/测试锚点 | ✅ ALL PASS；符合性矩阵 61/61 covered；`runner.py` 28/28 |
| ② Java 单元/集成测试 | 14 个子模块（+根 POM），364 个测试（`mvn -B test`；主代码 18,953 行 / 119 文件，测试 11,205 行 / 73 文件） | 内核、传输、治理、SDK、桥、WASM、控制面、发现的正确性 | ✅ 364/364，Zulu JDK 25.0.3 实跑（需显式 `JAVA_HOME`）；14 个子模块 BUILD SUCCESS（本地 3 个真实 ZK/Nacos 用例 skip） |
| ③ 多语言 conformance + 中立执行器 | Java / Go / TS / Rust 共用 `cases.json`（28 用例）；`runner.py` 对 Java 参考实现 28/28、对 Rust 服务端 28/28、对洁净室 Node server（0.5 时点）22/22 PASS | 同一规范在不同语言行为一致，且仅凭 `spec/` 可独立实现 | ✅ |
| ④ 差分 fuzz / wire fuzz | `wire_fuzz.py`（wire 头集 1000 例）+ `fuzz.py`/`fuzz.sh`（信封 1000 例）+ H2Server 200 连接 wire fuzz + WASM 恶意模块 fuzz | 畸形输入下四语言一致、SDK 不抛未受检异常、服务端不崩、WASM 失败关闭 | ✅ 两套 1000 例 0 差异；WASM fuzz 20,000 例通过 |
| ⑤ 性能基准 | `experiments/`（E2/E6/P3/P4/P5/P7/P8/P10/H2-DoS/P12/TripleBridge/Istio）+ 各 `RESULTS.md` + 原始输出 | 性能预算与相对 Dubbo/grpc 的位置 | ✅ 本机 + bench-host 双路径已完成；仅真实影子流量（P9/P10）未做 |
| ⑥ 真实外围联调 | grpc-java 1.66.0 / grpc-go 1.66.0；Dubbo 2.7.18 / 3.3.8 真实 provider 与 consumer；真实 otelcol 0.116.1；E5 Go 控制面 xDS；真实 Istio 1.24.2（istiod delta ADS/EDS）；官方 MCP TS SDK 1.32.3 / 官方 A2A JS SDK 1.3.0 | 不是"只在自己进程里通" | ✅ 全部已做 |
| ⑦ 离线影子演练 | `experiments/shadow-drill/`（15 s × 100 QPS，1,501 请求，0 不一致） | 镜像对比、策略拒绝分类、Ledger 记录可用 | ✅ 离线等效；真实 2 周流量未做 |

### 门禁脚本（一条命令）

```bash
./scripts/ci.sh            # 11 步门禁（含 Rust SDK、Rust 服务端与 WASM fuzz）
./scripts/ci.sh --allow-skip  # 缺 Go/Node/工具时记 SKIP 而非 FAIL
```

`scripts/ci.sh` 步骤：

1. spec 夹具自检（`spec/conformance/validate.py`）
2. 规范↔实现符合性矩阵（`spec/conformance/compliance_check.py`，主题 13）
3. Java 全量测试（`mvn -B test`）
4. schema registry 门禁：`verify` / `lint` / `check`（`spec/registry.json` ↔ descriptor，含 `spec/conformance/echo.pb`）
5. Go conformance（`sdks/go`）
6. TS conformance（`sdks/typescript`）
7. wire 差分 fuzz（`spec/conformance/wire_fuzz.py`；`WIRE_FUZZ_N` PR 默认 50 / nightly 1000）
8. 四语言信封差分 fuzz（`scripts/fuzz.sh`；`DUBBOX_FUZZ_COUNT` PR 默认 50 / nightly 1000）
9. Rust SDK（`sdks/rust`；conformance 18 + 单元 8）
10. Rust 服务端（`scripts/rust_server_check.sh`；`dubbox-server` × `runner.py` 28 用例）
11. WASM 恶意模块 fuzz（`WasmFuzzTest`；`DUBBOX_WASM_FUZZ` 默认 300 / nightly 20000）

最新记录（spec 0.9 + 四语言 SDK + 主题 14–19 + P22 残余收尾，2026-12-26）：**Java 364/364（主代码 18,953 行 / 14 子模块）、Go 34 PASS + 1 SKIP / TS 40 pass + 1 skipped / Rust 26 pass（conformance 18 + 单元 8）、spec 0.9 28 用例 + 2 黄金帧 + 4 预算向量 + 控制面 schema 自检 ALL PASS、符合性矩阵 61/61 covered、`runner.py` 对 Java 参考实现 28/28、洁净室 Node server 0.5 时点 22/22、CI 11/11 PASS（含 Rust SDK、Rust 服务端、四语 fuzz 与 WASM 恶意模块 fuzz）**。

### 差分测试为什么能抓住真问题

- **信封 fuzz（P9）**：1000 例首轮发现 `fz-0867`/`fz-0922` 差异——Go `net/http` 拒绝头值 CR/LF，Java `HttpClient` 与 TS `node:http2` 未一致拒绝；进一步发现非 ASCII 头值三语言分叉。修复：统一 RFC 9113 §8.2.1 严格 ASCII（仅 `0x09` 与 `0x20–0x7e`），三语言在 `send` 前校验；固化 `cases.json` 第 22 用例 `wire_ctrl_char_rejected`。
- **wire fuzz（P5 §1–§7）**：修复前 Java 587/1000 偏差（449 例 `NumberFormatException`）、Go 434/1000（360 例 fail-open，把坏 `grpc-status` 当成功）、TS 447/1000；修复后 1000/1000 oracle 偏差 0、跨语言差异 0。规范新增 §4.4.1 客户端容错读取；H2Server 200 条畸形连接 fuzz 不崩不挂（明文 prior-knowledge 形态；TLS 与流式畸形输入未覆盖）。
- **WASM 恶意模块 fuzz（主题 17）**：随机/骨架变异模块 → 只能"解析成功且调用受控"或受控的 `IllegalArgumentException`，绝不允许 `ArrayIndexOutOfBoundsException` 等未受检异常；经 `WasmInterceptor.load(...).onRequest(...)` 只能放行 / `DUBBOX_POLICY_DENIED` / `DUBBOX_INTERNAL`。

## 5.2 阶段退出条件对照

| 阶段 | 退出条件 | 实测 / 状态 |
|---|---|---|
| **E1–E6 先行实验** | 用最小程序验证 5+1 个关键假设 | ✅ E1 50/50、E2 通过（含根因修复）、E3 有条件通过、E4 通过、E5 通过、E6 建立对照 |
| **P-1 规范 0.9** | 规范 + Schema + 夹具可执行；未参与设计的工程师 1 天能写出互通 server | 规范/Schema/夹具 ✅（28 用例 + 2 黄金帧 + 4 预算向量，0.6 关闭 A 组设计决策）；隔离代理洁净室（仅读 `spec/`）Node 标准库 server 在 0.5 时点 22/22 ✅、规范缺口清单 `experiments/p12-cleanroom/SPEC-GAPS.md`；**真实未参与工程师复验（GA-24）仍待做** |
| **P0 内核 Alpha** | 内核 ≤20,000 行；core 0 运行时依赖；测试 ≤3 分钟；启动 ≤200 ms；单路与 8 路并发 p99 ≤ grpc-java +10% | ✅ 1,644 行起（现内核三模块 8,913 行）；32 测试约 5 s；启动 2–3 ms；seq p99 141.2 vs 192.8 µs；conc8 p99 282.1 vs 293.6 µs（默认 pool=4） |
| **P1 生产就绪** | mTLS/SPIFFE、RetryBudget、PolicyCache LKG、Call Ledger、OTel、xDS delta + EDS、策略限额执行、OTLP 导出、影子演练；3 个内部服务 2 周影子流量 | 除「2 周真实影子流量」外 ✅：xDS v1→v2→stale NACK→LKG 重启→kill -9 fail-static；EDS v1→v2→stale→removed；策略 413/429 边界实测；OTLP HTTP/gRPC + 真实 otelcol 联调；离线影子 1,501 请求 0 不一致；**真实 Istio 1.24.2 联调完成**（`../P21-RESULTS.md`：EDS 下发 + 修 2 处口径 + 结论「Istio 不能下发自定义 `DubboxPolicy`」）。**2 周真实流量未执行** |
| **P2 生态** | 四语言 conformance 全绿；agent（MCP/A2A）；schema registry + CI；流式；迁移桥；WASM 原型 | ✅ 四语言 conformance 28 用例全绿（Java/Go/TS/Rust）；**官方 MCP TS SDK / A2A JS SDK 对端互操作各 7/7**（修 Agent Card `preferredTransport` 缺陷，`../P19-RESULTS.md` §3）；`dubbox-agent` 38 测试；registry 9 测试 + CI；流式；2.7 迁移桥；WASM 生产化 |
| **P3 内核深水区** | 主题 1/2/3 验收 | 主题 2/3 全达标；主题 1 两项未达标（256 KiB seq mean 451.7 vs 418.1 µs +8.0%；p99 −15.4% 未达 −20%）→ 已由 P4 同 TLS 公平口径闭环（0.1 ms RTT 256 KiB seq −31.8% vs Dubbo mTLS），**P20 E6 v2 刷新为 −30.0%**、主题 14 `H2TlsClient` 进一步把 bench-host 256 KiB seq mean 降到 348.3 µs |
| **P4 主题 4/5** | RTT 曲线 + TLS 公平 + 逐因素归因；治理逐项成本 + 全开 p99 ≤5% | ✅ bench-host netem + 同 CA mTLS 216 行；`all-async` sequential p99 −3.3% / −1.6% 达 ≤5%；`all-async` 64 B concurrent8 p99 +9.8%（P20 复核，同机跨轮 ±9.8% 无判别力，记为残留） |
| **P5 主题 9** | 多语言 1000 例 0 差异；发现并修复真实缺陷；CI 新增 fuzz 门禁 | ✅ 两套 fuzz 0 差异（现四语）；修复 6+1 类真实缺陷；CI 步骤 7/8 |
| **P7 主题 7** | 真实 Dubbo 3.3.8 Triple provider 直连；错误码矩阵 100%；延迟相对 2.7 泛化下降 ≥30% | ✅ 直连通过 + 反向（真实 Dubbo 3.3 consumer → Dubbox，`../P18-RESULTS.md` 7 用例）；16 条错误矩阵 ✅；**bench-host 复核达标**（`../P20-RESULTS.md` §4：handler 16 KiB mean −33.7% / p50 −34.4%，4 KiB mean −31.1%） |
| **P8 主题 8** | 真实 Rust 策略模块互操作；单次判定 <1 µs；死循环截断；新增 10+ 测试 | ✅ 2 个 Rust 模块（322 B / 575 B）；75.8–211.3 ns；燃料 100k 步 + 深度 64；主题 17 补 9 处恶意模块失败关闭 + 矩阵 13 + fuzz 2（共 36 测试），`allow-all onRequest p50 42 ns` |
| **P10 主题 10** | 三形态对比；native-image 启动 <50 ms 且 p99 退化 ≤20% | 本机 macOS aarch64：启动 30 ms ✅，256 KiB p99 +330%（无 AES-GCM 硬件加速）→ 负结论；**bench-host Linux/x86 复核**（`../P20-RESULTS.md` §5）：默认 `-march=compatibility` 同样退化 +713%，**`-march=native` 后 968 µs 与 JVM 829 µs 持平**、启动 9.9 ms、RSS 99.7 MB → 根因是构建参数不是 native 本身 |
| **P11 主题 11** | 8 类 HTTP/2 DoS 攻击 before/after 有界拒绝；新增 >10 测试；正常探针无回归 | ✅ before 全部无拦截 / after 全部 GOAWAY 或 RST 合规拒绝；新增 `H2HardeningTest` 11 用例；正常探针 60/60；规范 0.4 §2 规则 5；bench-host 复核完成（P13 4 MiB 帧前缀回归已修） |
| **P12 主题 12** | 仅凭 `spec/` 24 h 内 ≥22 用例全过；规范缺口 ≥10 条分三类 | ✅ 隔离代理 Node 标准库 server 22/22；`SPEC-GAPS.md` 25 条（16 已修 / 4 文档待修 / 5 需设计决策）；spec 0.5；Echo `echo.proto`/`echo.pb`；**真实未参与工程师复验仍待做（GA-24）** |
| **P13 主题 13** | 符合性矩阵覆盖 100%（gap 显式标注并排期）；CI 门禁上线 | ✅ `spec/compliance.json` 36 条；P11 阶段 34 covered / 1 partial / 1 gap，P12 后 **36/36 covered**；spec 0.8 扩至 **61 条 / 61/61 covered**（C37–C48，主题 16 加 C53–C61）；`compliance_check.py` + `ci.sh` 步骤 2 门禁上线 |

## 5.3 真实外围联调记录

| 联调对象 | 结果 | 产物 |
|---|---|---|
| gRPC 生态（E1） | connect-go 客户端加信封头调用 grpc-go 与 connect-go 服务端，四种模式 50/50 断言 | `../experiments/e1-interop/results/` |
| Dubbo 3.3.8 Triple（E3） | connect-go 零改码加 7 个信封头调用成功；不带信封头同样可调；JSON 200；`fail` 返回 trailers-only grpc 2 | `../experiments/e3-migration/results/` |
| Dubbo 3.3 控制面/策略（E5） | delta xDS v1→v2 热更新、stale NACK、SIGKILL 后 60/60 fail-static、磁盘 LKG 重启恢复（bench-host 上 2026-12-26 重跑：`result.json` checks 全 true、`static-restart.json pass=true`） | `../experiments/e5-xds/results/`、`../p20-results/p8/` |
| 本地 LLM（E4） | bench-host Qwen4-35B-A3B 完成 MCP tools/call；预算超限被正确理解并停止重试 | `../experiments/e4-agent/results/` |
| 自写 Go xDS 控制面（P1.3） | EDS v1 三端点 → v2 单端点 → stale NACK → removed 清空；驱动 `GovernedClient` 自动切端点 | `../p1-results/eds-drill/`、`xds-drill/`、`xds-kill-drill/` |
| 真实 otelcol 0.116.1（P1.5） | 收到 20 指标点 / 4 spans / 4 logs，`metrics_failed_exports=0`、`traces_failed_exports=0` | `../p1-results/otlp-grpc-drill/` |
| gRPC-Java 1.66.0 / gRPC-Go 1.66.0（P3 / P13） | 256 KiB / 1 MiB / **4 MiB** × 4 形态 + deadline 全 PASS（bench-host 2026-12-26 复核） | `../p3-results/interop-java.txt`、`interop-go.txt`、`../p20-results/p13-interop.txt` |
| 真实 Dubbo 3.3.8 Triple provider（P7） | echo / 业务异常 / 未知方法 / mTLS 桥端点直连通过；16 条错误矩阵；bench-host 上 Dubbo 2.7.18 vs 3.3.8 handler 16 KiB mean −33.7% | `../p7-results/`、`../p20-results/p6-*.jsonl` |
| 真实 Dubbo 3.3.8 Triple consumer → Dubbox（主题 18） | `ReferenceConfig<BridgeEcho>` 经 `tri://` 直连 Dubbox `H2Server`：echo / 20k 字符跨帧 / 错误映射 / `grpc-timeout`→`deadlineMs` / mTLS / `GrpcTripleClient` TLS 轻量路径与 40 KiB 回落 | `../P18-RESULTS.md` |
| 真实 Dubbo 2.7.18 provider（P2.8） | JSON → `GenericService.$invoke` 直连 8 测试 | `dubbox-bridge-dubbo` 测试 |
| 真实 Istio 1.24.2（主题 6 / P8） | bench-host 上 kind + istioctl minimal：`XdsEndpointClient` 连真实 istiod（delta ADS :15010）拿到 EDS 端点 `https://10.244.0.6:8080`（`acks=1 nacks=0`）；修 2 处真实口径（EDS 资源名=Istio cluster 名、`system_version_info` 非数字时间戳串）；删 EndpointSlice → 空 localities（1→0→1）；**Istio 不能下发自定义 `DubboxPolicy`**（回 `removed=[default]`，客户端保 LKG） | `../P21-RESULTS.md`、`../p20-results/p8/`、`../experiments/istio-xds/` |
| 官方 MCP TS SDK 1.32.3 → `McpHttpServer` | 7/7：initialize+session、tools/list(3)、读/写 tools/call、失败调用机器可读错误体、未知工具、DELETE 关闭 | `../experiments/official-agent-interop/results/` |
| 官方 A2A JS SDK 1.3.0（v0.3 兼容层）→ `A2aServer` | 7/7：卡片发现+翻译、按卡片自动选 JSONRPC 传输、getAgentCard、message/send 成功/失败、tasks/get、终态 tasks/cancel 被拒；**修 Agent Card `preferredTransport` 缺陷** | `../experiments/official-agent-interop/results/`、`../P19-RESULTS.md` §3 |
| 离线影子演练 | 15 s × 100 QPS，1,501 请求，主全成功，影子 1,469 OK + 32×413，0 不一致 | `../p1-results/shadow-drill/summary.json` |

## 5.4 全量回归结果

| 项 | 结果 |
|---|---|
| Java | **364 / 364**，14 个 Maven 子模块（+根 POM）BUILD SUCCESS；主代码 18,953 行 / 119 文件，测试 11,205 行 / 73 文件；内核三模块 9,467 行 ≤ 20,000 |
| Go / TS / Rust | Go 34 PASS + 1 SKIP、TS 40 pass + 1 skipped、Rust 26 pass；conformance 共用 28 用例夹具 PASS；**预算令牌验签四语对等**（golden 向量逐字节 + 4 类 cause） |
| spec conformance | 28 用例 + 2 黄金帧 + 4 预算向量 ALL PASS；符合性矩阵 61/61 covered PASS；`runner.py` 28/28 PASS |
| 洁净室 | 隔离代理 Node 标准库 server 22/22 PASS（`runner.py --port … --bridge-port …`）；Java 参考实现同 runner 22/22 PASS |
| CI | `scripts/ci.sh` **11/11 PASS**（spec、compliance、Java、registry、Go、TS、wire fuzz 四语、信封 fuzz 四语、Rust SDK 18+8、Rust 服务端 runner 28、WASM 恶意模块 fuzz） |
| 官方 SDK 互操作 | `experiments/official-agent-interop/run.sh` → `summary.json pass=true`（MCP 7/7、A2A 7/7） |
| 已知环境性失败 | `dubbox-bridge-dubbo` 的 `DubboProviderDirectTest` 在主机网卡变为 169.254.30.74 时超时（Dubbo 2.7 导出到该地址）；改动前 HEAD 用 `git worktree` 同样复现，属环境问题，与本轮改动无关。本机跑 CI 需显式 `JAVA_HOME="$HOME/.jenv/versions/25.0.3"` 与 `PYTHONPATH=.../glances/.../python3.15/site-packages`（提供 `jsonschema`） |
| 已知历史不稳定点 | `XdsEndpointClientTest` 末两条 ACK/NACK 记录竞态断言已改 `await(...)`，连续 3 次通过；`FlowControlTest` 连接窗口用例改为「初始流窗口 0 + 单帧 SETTINGS 释放两条流」，5/5 稳定 |

## 5.5 未闭环、阻塞与残留清单

### 规则

**bench-host 上没跑的项一律记为 pending，不得当作已通过。** bench-host 已于 2026-12-26 恢复，全部原 pending 项已复核（`../P20-RESULTS.md`、`../P21-RESULTS.md`）；当前仅真实影子流量（需业务侧）与若干外部依赖项仍开放。

> 命名提醒：本节待办编号 `P1–P13` 是 **`p4-results/PENDING-147.md` 的条目号**，与阶段/主题编号 `P11 / P12 / P13` 不是同一套编号，引用时请带上下文。

### 清单（来源：`../p4-results/PENDING-147.md`，文件名保留历史编号）

| # | 主题 | 验证项 | 当前状态 |
|---|---|---|---|
| P1 | 主题 4 | RTT 扫描跨机核对（`tc netem`） | ✅ 2026-12-25，`../p4-results/P4-RESULTS.md` §4 |
| P2 | 主题 4 / 主题 1 | 256 KiB / 64 B 同 TLS 公平对照在 bench-host 复跑 | ✅ 已完成（0.1 ms 256 KiB 594.4 vs 871.2；64 B 208.2 vs 418.1） |
| P3 | 主题 1 | P3 未达标项用 bench-host 的 49 µs 基线重测 | ✅ 2026-12-26，`../P20-RESULTS.md` §3（64 B seq p99 三轮 146.2–149.9 µs，波动 2.5% <3%） |
| P4 / P5 | 主题 5 | 治理 8 档开关 bench-host 矩阵 + 优化复测 | ✅ 2026-12-25（`../p5-results/P5-RESULTS.md` §8）+ 2026-12-26 复核（`../P20-RESULTS.md` §2：96 行 + 5 轮交替 + split） |
| P6 | 主题 7 | `TripleBridge` 在 bench-host 上与 Dubbo 3.3 实机对照 | ✅ 2026-12-26，`../P20-RESULTS.md` §4（3.3.8 release / JDK 21；handler 16 KiB mean −33.7% / p50 −34.4% 达标） |
| P7 | 主题 10 | GraalVM native-image / jlink 在 bench-host（Linux/x86）构建与度量 | ✅ 2026-12-26，`../P20-RESULTS.md` §5（默认 compat 退化 +713%，`-march=native` 968 µs 持平 JVM；启动 9.9 ms、RSS 99.7 MB） |
| P8 | 主题 6 | 真实 Envoy/Istio 控制面联调（kind/k3s + Istio，自定义 xDS type URL） | ✅ 2026-12-26，`../P21-RESULTS.md`（kind + istio 1.24.2 minimal；EDS 通、修 2 处口径、Istio 不下发 `DubboxPolicy`；E5 四项演练 Go 控制面全通过） |
| P9 | 主题 6 | 影子流量自动化接 nightly（3 服务、24h、差异率 0） | **阻塞**：需真实服务样本（脚手架 `shadow/` + `scripts/nightly.sh` 就绪，`--dry-run` 自测 PASS） |
| P10 | P1 退出条件 | 3 个内部服务真实影子流量 2 周 | **未执行**：需业务环境 |
| P11 | P2 遗留 | Go/TS 跨主机 conformance 在 bench-host 复跑 | ✅ 2026-12-26，`../P20-RESULTS.md` §6（Go 34 PASS + 1 SKIP；TS 27/28 → 修 `conformance.test.ts` 桥客户端证书路径 → 28/28） |
| P12 | E6 | E6 v2 四档 payload 数表在 P3/P4 之后刷新（含 TLS 两档） | ✅ 2026-12-26，`../P20-RESULTS.md` §7（72 行；256 KiB 同 TLS Dubbox 445.4 vs Dubbo TLS 636.2，−30.0%） |
| P13 | P3-3 | 流式吞吐与取消释放时延在 bench-host 复测 | ✅ 2026-12-26，`../P20-RESULTS.md` §8（gRPC-Java/Go 含 4 MiB 全 PASS；吞吐 95.2% / 97.2% / 89.4%；修 4 MiB 帧前缀回归） |

### 其他未定 / 残留项

- **P-1 退出条件**：隔离代理洁净室（仅授予 `spec/`，Node 标准库）已 22/22 通过并产出规范缺口清单；"真实未参与设计的工程师 1 天内依据规范写出互通 server"仍待真实人员验证（GA-24）；
- **真实影子流量（P9/P10）**：`shadow/` 脚手架与 `scripts/nightly.sh` 已就绪，缺 3 个内部服务接入与 14 天窗口；
- **主题 14 残余（已关闭）**：非阻塞 `SSLEngine` 管线经 JFR 量化后不改（`../P22-RESULTS.md` §3）：`H2TlsClient` 已无 JDK HttpClient 分配热点、单连接 1.7–2.5× JDK；
- **主题 15 残留（已收口）**：`../P22-RESULTS.md` §1–§2：同 JVM 配对归因 conc8 p99 **+1.8%**（≤5%）；客户端治理热路径每调用分配削减（`all-async` 301.7→235.8 ns/call），8 档开关 `all-async` seq p99 −11.5% / conc p99 −1.3%；10 ms netem 尖刺根因=连接池懒建连（TLS 握手落在测量窗口），`preConnect()` 后 conc8 p99 65–76 ms → 10.4–10.6 ms。独立进程矩阵仍有 ±10% 轮间噪声（64 B conc8 +3.8% / 4096 B conc8 +11.5%）不再据此改内核；
- **主题 16 残余（已交付，见 `../P22-RESULTS.md` §4）**：`BudgetStore` SPI + `InMemoryBudgetStore` + `RedisBudgetStore`（JDK Socket RESP + Lua 原子扣减，真实 Redis 7.4 验证）、`H2Server.budgetStore`/`budgetConsumeBilling`、`KmsEnvelope`（AES-256-GCM 封装 kid 密钥，落盘无明文）、`ControlPlaneServer.auditFile`、可选 TLS、每路由限流；**仍开放**：跨副本扣减未接入签发侧（签发无状态；扣减在数据面）、KMS/HSM 只到 AES 信封参考实现（未接云 KMS）；
- **主题 17 残余（部分，见 `../P22-RESULTS.md` §5）**：有状态模块隔离已交付（`WasmModule.newInstance()` 克隆 memory/globals）；**OPA 0.70 wasm 不兼容**（真实 `opa build -t wasm` 139 KB：f64/f32 + bulk-memory + OPA 宿主 ABI）→ 记为支持边界；TinyGo 未验证（镜像未拉到）；
- **主题 18 残余（已交付，见 `../P22-RESULTS.md` §6）**：流式反向桥（`H2Server.registerStreamBridge` + `TripleInboundStreamBridge`；真实 Dubbo 3.3.8 server-stream consumer 收 3 条消息）；新可选模块 `dubbox-resolver-discovery`（`NacosResolver` + `ZooKeeperResolver`，真实 Nacos 2.4.3 / ZooKeeper 3.9 验证；经 ZK 注册表发现的 Dubbo 3.3.8 consumer 调用 Dubbox 通过）；**仍开放**：双向流反向桥未做、Nacos 为轮询（默认 1s，非长轮询）；
- **主题 19 残余**：Go/TS 第三服务端（Rust 已覆盖第二服务端语言）；
- **主题 6 边界**：Istio 只承载 Envoy 原生 xDS 类型，`DubboxPolicy` 需独立控制面；SotW xDS 未测（设计只选 delta）；
- **P3 主题 1 原始验收**：`256 KiB seq mean ≤417 µs` 与 `p99 ≤ −20%` 未按原口径达成（451.7 µs / −15.4%）；已按主题 4 同 TLS 公平口径闭环，主题 14 `H2TlsClient` 进一步降到 348.3 µs（bench-host）。

## 5.6 ROADMAP 10 个主题状态

| # | 主题 | 优先级 | 状态 | 一句话结果 |
|---|---|---|---|---|
| 1 | 大包响应拷贝路径优化 | P0 | **已处理（原口径两项未达标）** | 服务端分片直写 + 客户端精确分配；256 KiB seq mean 487.2→451.7（+8.0% vs Dubbo 明文）；p99 −15.4%；64 B 无回归；同 TLS 口径 −30% |
| 2 | HTTP/2 发送流控与多路复用公平性 | P0 | **已处理** | 连接/流级窗口 + 轮转调度；gRPC-Java/Go 1.66.0 对端全 PASS；`FlowControlTest` 4 用例 |
| 3 | 全双工流式与取消/超时语义 | P0 | **已处理** | `DuplexStreamHandler` + RST_STREAM(CANCEL)/grpc-timeout；cases 28；吞吐 89–97% grpc-java（bench-host）；取消释放 1.9–3 ms |
| 4 | 跨机 RTT 与 TLS 公平基准 | P1 | **已处理** | bench-host netem + 同 CA mTLS；同 TLS 下全面领先；10 ms concurrent8 尖刺观察项 |
| 5 | 治理热路径开销与策略评估点 | P1 | **已处理（一处残留）** | bench-host 96 行开关矩阵；`all-async` sequential p99 −3.3%/−1.6% 达 ≤5%；P20 复核 seq +3.0% 达标、conc8 +9.8% 残留；PolicyEngine SPI + 本地 YAML/OPA/Cedar |
| 6 | 真实控制面（Envoy/Istio）与影子自动化 | P1 | **联调已完成；影子待样本** | 真实 istiod delta ADS/EDS 通、修 2 处口径、Istio 不下发 `DubboxPolicy`（`../P21-RESULTS.md`）；影子脚手架就绪，真实 14 天未做 |
| 7 | Dubbo 3.3 Triple 直连桥 | P1 | **已处理** | 新模块不依赖 Dubbo/Netty；真实 3.3.8 provider 直连 + 真实 consumer 反向；错误矩阵 16 条；bench-host handler 16 KiB mean −33.7% 达标 |
| 8 | WASM 策略沙箱生产化 | P2 | **已处理** | 零依赖解释器；Rust 互操作；单次判定 76–211 ns；主题 17 补 9 处失败关闭 + 矩阵 13 + fuzz 20k；spec 0.9 附录 B |
| 9 | 多语言 SDK 差分测试与 wire fuzz | P2 | **已处理** | 四语两套 1000 例 0 差异；修复 7 类真实缺陷；CI 步骤 7/8 |
| 10 | 冷启动 / 体积 / 内存与 native-image | P2 | **已处理（负结论已归因）** | 本机：启动 30 ms / RSS 99 MB / 64 B p99 −53%、大包 +330%；bench-host 复核根因是默认 `-march=compatibility` 关 AES-NI → `-march=native` 968 µs 持平 JVM、启动 9.9 ms |

### ROADMAP-NEXT 主题 11–19 状态（见 `../ROADMAP-NEXT.md`）

| # | 主题 | 状态（2026-12-26） |
|---|---|---|
| 11 | HTTP/2 攻击面与资源耗尽评估 | ✅ 已处理：8 类攻击 before/after、`H2HardeningTest` 11、规范 0.4；bench-host 复核完成（修 gRPC 4 MiB 帧前缀回归） |
| 12 | 规范洁净室复现实验 | ✅ 已处理：隔离代理 Node server 22/22、`SPEC-GAPS.md` 25 条、规范 0.5；真人复验 GA-24 待做 |
| 13 | 规范↔实现符合性矩阵 | ✅ 已处理：`compliance_check.py` + CI 步骤 2；**61 条 / 61/61 covered**（MUST 行 52/52） |
| 14 | 客户端 `H2TlsClient` 与服务端 TLS 写合并 | ✅ 已处理（`../P14-RESULTS.md` + `../P20-RESULTS.md` §1 + `../P22-RESULTS.md` §3）：4 场景全胜；`preConnect()` 预热池连接；非阻塞 SSLEngine 管线经 JFR 量化后不改（已无分配热点、单连接 1.7–2.5× JDK） |
| 15 | 尾延迟收敛 | ✅ 已处理（`../P15-RESULTS.md` + `../P20-RESULTS.md` §2 + `../P22-RESULTS.md` §1–§2）：每线程 64 条批量入队；热路径每调用分配削减（all-async 301.7→235.8 ns/call）；同 JVM 配对 conc8 p99 **+1.8%** 达标；10 ms netem 尖刺归因=连接池懒建连，`preConnect()` 后 p99 65–76 ms → 10.4–10.6 ms |
| 16 | 控制面规范与预算令牌签发 | ✅ 已处理（spec 0.8，`../P16-RESULTS.md`；残余见 `../P22-RESULTS.md` §4）：§5.1 签发端点 + §5.2 密钥轮换；`BudgetStore`+`RedisBudgetStore` 跨副本扣减、`KmsEnvelope`、审计落盘、控制面 TLS/限流 |
| 17 | WASM 拦截器主路径接入与恶意模块健壮性 | ✅ 已处理（`../P17-RESULTS.md`，spec 0.9 附录 B；残余见 `../P22-RESULTS.md` §5）：9 处缺陷失败关闭 + 矩阵 13 + fuzz 20k + CI 步骤 11；`newInstance()` 有状态隔离；OPA wasm 记为不支持边界（f64/bulk-memory/宿主 ABI） |
| 18 | 反向互操作与发现集成 | ✅ 已处理（`../P18-RESULTS.md` + `../P22-RESULTS.md` §6）：直连 7 用例 + 真实 Dubbo 3.3.8 server-stream 反向桥；`dubbox-resolver-discovery`（Nacos/ZooKeeper，真实组件验证）；经 ZK 注册表发现的 Dubbo 3.3.8 consumer 通过；双向流反向桥未做 |
| 19 | 生态一致性 | ◐ 大部分已处理（`../P19-RESULTS.md`、`SDK-PARITY.md`）：Rust SDK + Rust 服务端、ProtoJson 官方对照 7 用例、四语对等表、**官方 MCP TS SDK / A2A JS SDK 互操作各 7/7**；剩 Go/TS 第三服务端 |

## 5.7 下一步：仅剩外部条件项

1. **等人 / 等日历（GA 门槛）**：GA-24 真人洁净室复验（P-1 退出条件）；C1 三个内部服务 × 14 天真实影子流量（P1 退出条件，脚手架已就绪）。
2. **已收口的机制残余（2026-12-26 夜，`../P22-RESULTS.md`）**：主题 16（Redis 跨副本扣减/KMS 信封/审计落盘/控制面 TLS+限流）、主题 17（WASM 实例隔离；OPA wasm 记为边界）、主题 18（server-stream 反向桥/ZK+Nacos 发现/注册中心 consumer）。**仍外部条件**：主题 19 Go/TS 第三服务端；主题 17 TinyGo 互操作；主题 18 双向流反向桥。
3. **性能/机制残余已收口（2026-12-26 夜，`../P22-RESULTS.md`）**：主题 15 同 JVM 配对 conc8 p99 +1.8%（≤5%）；10 ms netem 尖刺根因=连接池懒建连，`preConnect()` 修复；主题 14 非阻塞管线量化后不改；主题 16/17/18 残余（预算共享存储/KMS/审计/TLS/限流、WASM 实例隔离、流式反向桥、ZK/Nacos 发现、注册中心 consumer）已交付。**仍开放**（外部条件）：GA-24 真人复验、P9/P10 真实影子流量、主题 19 Go/TS 第三服务端、OPA/TinyGo wasm 互操作（记为边界）、主题 18 双向流反向桥。
4. **文档同步**：任何数字刷新后，更新对应 `*-RESULTS.md` 与 `docs/04-performance-results.md` 的口径/结论，保持"数字必须带口径"的约定；`docs/index.html` 由 `docs/*.md` 重新生成。

## 5.8 如何维护这套文档

- **单一事实来源**：每次实验/阶段结束写对应 `P*-RESULTS.md` 或 `p*-results/*.md` 并保留原始输出；`docs/` 只做汇总与索引，不替代原始记录。
- **数字变更**：先改结果文档与原始输出，再改 04 文档对应表格；引用处同步（README / ROADMAP / docs）。
- **状态口径**：bench-host 未跑的验证项一律写 `pending`；负结论与未达标项必须保留，不改写成"达成"。
- **验证命令**：文档中每条可复现命令应来自对应 `RESULTS.md` 的「复现」节，不写未经执行的命令。

内容由AI生成

---
AIGC:
  Label: "1"
  ContentProducer: 001191340100MA8QP9WJ5400000
  ProduceID: 741809d9-b0da-4747-9907-f3fd0203e4e7:7fa9131c-b86e-4323-9d08-cb621b8f974b
  ReservedCode1: ""
  ContentPropagator: 001191340100MA8QP9WJ5400000
  PropagateID: 741809d9-b0da-4747-9907-f3fd0203e4e7:7fa9131c-b86e-4323-9d08-cb621b8f974b
  ReservedCode2: ""
---
