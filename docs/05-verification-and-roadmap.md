# 05 · 验证体系、阶段结论与后续路线

> 本篇回答"这些结论有多可信、还差什么才能闭环、接下来先做什么"。  
> 状态基线：2026-12-26，`main` HEAD `9f16ba5`。性能数字见 [04-performance-results.md](04-performance-results.md)。
> 机器口径：远程 Linux 测试机统一称 **bench-host**（结果文档与待办文件名保留历史编号）；未在 bench-host 复跑的验证项一律保持 `pending`。

## 5.1 验证体系：七层

| 层 | 资产 | 证明什么 | 当前状态 |
|---|---|---|---|
| ① 规范与夹具（P-1） | `spec/dubbox-1.md`（0.9）+ 2 个 JSON Schema + `cases.json`（28 用例）+ 2 黄金帧 + `budget-vectors.json` + Echo `proto/echo.pb` + `validate.py` + `compliance_check.py` + `runner.py` | 规范可执行、错误模型/信封/限额/预算验签/幂等重放契约一致、MUST 条款有实现/测试锚点 | ✅ ALL PASS；符合性矩阵 61/61 covered；`runner.py` 28/28 |
| ② Java 单元/集成测试 | 11 个子模块（+根 POM），244 个测试（`mvn -B test`；主代码 14,401 行 / 测试 7,457 行） | 内核、传输、治理、SDK、桥、WASM 的行为正确性 | ✅ 244/244，Zulu JDK 25.0.3 实跑（需显式 `JAVA_HOME`）；11 个子模块 BUILD SUCCESS |
| ③ 三语言 conformance + 中立执行器 | Java / Go / TS 共用 `cases.json`；`runner.py` 对 Java 参考实现与洁净室 Node server 各 22/22 PASS | 同一规范在不同语言行为一致，且仅凭 `spec/` 可独立实现 | ✅ |
| ④ 差分 fuzz / wire fuzz | `wire_fuzz.py`（wire 头集 1000 例）+ `fuzz.py`/`fuzz.sh`（信封 1000 例）+ H2Server 200 连接 wire fuzz | 畸形输入下三语言一致、SDK 不抛未受检异常、服务端不崩 | ✅ 两套 1000 例 0 差异 |
| ⑤ 性能基准 | `experiments/`（E2/E6/P3/P4/P5/P7/P8/P10/H2-DoS/P12）+ 各 `RESULTS.md` + 原始输出 | 性能预算与相对 Dubbo/grpc 的位置 | ✅ 已测；部分 bench-host 项 pending（见 §5.5） |
| ⑥ 真实外围联调 | grpc-java 1.66.0 / grpc-go 1.66.0；Dubbo 2.7.18 / 3.3.8 真实 provider；真实 otelcol 0.116.1；E5 Go 控制面 xDS | 不是"只在自己进程里通" | ✅ 已做（缺真实 Envoy/Istio） |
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
8. 三语言信封差分 fuzz（`scripts/fuzz.sh`；`DUBBOX_FUZZ_COUNT` PR 默认 50 / nightly 1000）

最新记录（spec 0.9 + Rust SDK + 主题 14，2026-12-26）：**Java 328/328（主代码 17,416 行 / 13 子模块）、Go 34 PASS + 1 SKIP / TS 40 pass + 1 skipped / Rust 26 pass（conformance 18 + 单元 8）、spec 0.9 28 用例 + 2 黄金帧 + 4 预算向量 + 控制面 schema 自检 ALL PASS、符合性矩阵 61/61 covered、`runner.py` 对 Java 参考实现 28/28、洁净室 Node server 0.5 时点 22/22、**CI 11/11 PASS**（含 Rust SDK、Rust 服务端、四语 fuzz 与 WASM 恶意模块 fuzz）**。

### 差分测试为什么能抓住真问题

- **信封 fuzz（P9）**：1000 例首轮发现 `fz-0867`/`fz-0922` 差异——Go `net/http` 拒绝头值 CR/LF，Java `HttpClient` 与 TS `node:http2` 未一致拒绝；进一步发现非 ASCII 头值三语言分叉。修复：统一 RFC 9113 §8.2.1 严格 ASCII（仅 `0x09` 与 `0x20–0x7e`），三语言在 `send` 前校验；固化 `cases.json` 第 22 用例 `wire_ctrl_char_rejected`。
- **wire fuzz（P5 §1–§7）**：修复前 Java 587/1000 偏差（449 例 `NumberFormatException`）、Go 434/1000（360 例 fail-open，把坏 `grpc-status` 当成功）、TS 447/1000；修复后 1000/1000 oracle 偏差 0、跨语言差异 0。规范新增 §4.4.1 客户端容错读取；H2Server 200 条畸形连接 fuzz 不崩不挂（明文 prior-knowledge 形态；TLS 与流式畸形输入未覆盖）。

## 5.2 阶段退出条件对照

| 阶段 | 退出条件 | 实测 / 状态 |
|---|---|---|
| **E1–E6 先行实验** | 用最小程序验证 5+1 个关键假设 | ✅ E1 50/50、E2 通过（含根因修复）、E3 有条件通过、E4 通过、E5 通过、E6 建立对照 |
| **P-1 规范 0.9** | 规范 + Schema + 夹具可执行；未参与设计的工程师 1 天能写出互通 server | 规范/Schema/夹具 ✅（28 用例 + 2 黄金帧 + 4 预算向量，0.6 关闭 A 组设计决策）；隔离代理洁净室（仅读 `spec/`）Node 标准库 server 在 0.5 时点 22/22 ✅、规范缺口清单 `experiments/p12-cleanroom/SPEC-GAPS.md`；**真实未参与工程师复验（GA-24）仍待做** |
| **P0 内核 Alpha** | 内核 ≤20,000 行；core 0 运行时依赖；测试 ≤3 分钟；启动 ≤200 ms；单路与 8 路并发 p99 ≤ grpc-java +10% | ✅ 1,644 行；32 测试约 5 s；启动 2–3 ms；seq p99 141.2 vs 192.8 µs；conc8 p99 282.1 vs 293.6 µs（默认 pool=4） |
| **P1 生产就绪** | mTLS/SPIFFE、RetryBudget、PolicyCache LKG、Call Ledger、OTel、xDS delta + EDS、策略限额执行、OTLP 导出、影子演练；3 个内部服务 2 周影子流量 | 除「2 周真实影子流量」外 ✅：xDS v1→v2→stale NACK→LKG 重启→kill -9 fail-static；EDS v1→v2→stale→removed；策略 413/429 边界实测；OTLP HTTP/gRPC + 真实 otelcol 联调；离线影子 1,501 请求 0 不一致。**2 周真实流量未执行**；真实 Envoy/Istio 未联调 |
| **P2 生态** | 三语言 conformance 全绿；agent（MCP/A2A）；schema registry + CI；流式；迁移桥；WASM 原型 | ✅ TS/Go conformance 17→19→21→22 用例逐步全绿；`dubbox-agent` 37 测试；registry 8 测试 + CI；流式 4 个原 N/A 用例转绿；2.7 迁移桥 8 测试；WASM 原型 |
| **P3 内核深水区** | 主题 1/2/3 验收 | 主题 2/3 全达标；**主题 1 两项未达标**（256 KiB seq mean 451.7 vs 418.1 µs +8.0%；p99 −15.4% 未达 −20%）→ 归因见 04 §4.3.6，随后由 P4 同 TLS 公平口径闭环（0.1 ms RTT 256 KiB seq −31.8% vs Dubbo mTLS） |
| **P4 主题 4/5** | RTT 曲线 + TLS 公平 + 逐因素归因；治理逐项成本 + 全开 p99 ≤5% | ✅ bench-host netem + 同 CA mTLS 216 行；`all-async` sequential p99 −3.3% / −1.6% 达 ≤5%；`all-async` 64 B concurrent8 +10.5% 列为观察项 |
| **P5 主题 9** | 三语言 1000 例 0 差异；发现并修复真实缺陷；CI 新增 fuzz 门禁 | ✅ 两套 fuzz 0 差异；修复 6+1 类真实缺陷；CI 步骤 7/8（原 6/7，P13 在步骤 2 插入 compliance） |
| **P7 主题 7** | 真实 Dubbo 3.3.8 Triple provider 直连；错误码矩阵 100%；延迟相对 2.7 泛化下降 ≥30% | ✅ 直连通过；16 条错误矩阵 ✅；延迟 **部分达成**（16 KiB p50 −32.3% / 复测 −31.2%，mean −24.2% / −26.1%；4 KiB −21%；64 B 持平）；bench-host 复核 pending |
| **P8 主题 8** | 真实 Rust 策略模块互操作；单次判定 <1 µs；死循环截断；新增 10+ 测试 | ✅ 2 个 Rust 模块（322 B / 575 B）；75.8–211.3 ns；燃料 100k 步 + 深度 64；新增 14 测试（模块 21） |
| **P10 主题 10** | 三形态对比；native-image 启动 <50 ms 且 p99 退化 ≤20% | 三形态对比 ✅；启动 30 ms ✅；64 B p99 −53%，**256 KiB p99 +330% 不达标** → 负结论：mTLS + 大包不建议 native-image |
| **P11 主题 11** | 8 类 HTTP/2 DoS 攻击 before/after 有界拒绝；新增 >10 测试；正常探针无回归 | ✅ before 全部无拦截 / after 全部 GOAWAY 或 RST 合规拒绝；新增 `H2HardeningTest` 11 用例；正常探针 60/60；规范 0.4 §2 规则 5；bench-host 复核 pending |
| **P12 主题 12** | 仅凭 `spec/` 24 h 内 ≥22 用例全过；规范缺口 ≥10 条分三类 | ✅ 隔离代理 Node 标准库 server 22/22；`SPEC-GAPS.md` 25 条（16 已修 / 4 文档待修 / 5 需设计决策）；spec 0.5；Echo `echo.proto`/`echo.pb`；**真实未参与工程师复验仍待做（GA-24）** |
| **P13 主题 13** | 符合性矩阵覆盖 100%（gap 显式标注并排期）；CI 门禁上线 | ✅ `spec/compliance.json` 36 条；P11 阶段 34 covered / 1 partial / 1 gap，P12 后 **36/36 covered**；spec 0.8 扩至 **61 条 / 61/61 covered**（C37–C48，主题 16 加 C53–C61）；`compliance_check.py` + `ci.sh` 步骤 2 门禁上线 |

## 5.3 真实外围联调记录

| 联调对象 | 结果 | 产物 |
|---|---|---|
| gRPC 生态（E1） | connect-go 客户端加信封头调用 grpc-go 与 connect-go 服务端，四种模式 50/50 断言 | `../experiments/e1-interop/results/` |
| Dubbo 3.3.8 Triple（E3） | connect-go 零改码加 7 个信封头调用成功；不带信封头同样可调；JSON 200；`fail` 返回 trailers-only grpc 2 | `../experiments/e3-migration/results/` |
| Dubbo 3.3 控制面/策略（E5） | delta xDS v1→v2 热更新、stale NACK、SIGKILL 后 60/60 fail-static、磁盘 LKG 重启恢复 | `../experiments/e5-xds/results/` |
| 本地 LLM（E4） | bench-host Qwen4-35B-A3B 完成 MCP tools/call；预算超限被正确理解并停止重试 | `../experiments/e4-agent/results/` |
| 自写 Go xDS 控制面（P1.3） | EDS v1 三端点 → v2 单端点 → stale NACK → removed 清空；驱动 `GovernedClient` 自动切端点 | `../p1-results/eds-drill/`、`xds-drill/`、`xds-kill-drill/` |
| 真实 otelcol 0.116.1（P1.5） | 收到 20 指标点 / 4 spans / 4 logs，`metrics_failed_exports=0`、`traces_failed_exports=0` | `../p1-results/otlp-grpc-drill/` |
| gRPC-Java 1.66.0 / gRPC-Go 1.66.0（P3） | 256 KiB / 1 MiB / 4 MiB × 4 形态 + deadline 全 PASS | `../p3-results/interop-java.txt`、`interop-go.txt` |
| 真实 Dubbo 3.3.8 Triple provider（P7） | echo / 业务异常 / 未知方法 / mTLS 桥端点直连通过；16 条错误矩阵 | `../p7-results/` |
| 真实 Dubbo 2.7.18 provider（P2.8） | JSON → `GenericService.$invoke` 直连 8 测试 | `dubbox-bridge-dubbo` 测试 |
| 离线影子演练 | 15 s × 100 QPS，1,501 请求，主全成功，影子 1,469 OK + 32×413，0 不一致 | `../p1-results/shadow-drill/summary.json` |

## 5.4 全量回归结果

| 项 | 结果 |
|---|---|
| Java | **244 / 244**，11 个 Maven 子模块（+根 POM）BUILD SUCCESS（0.6 新增 `BudgetTest` 负向量、`EnvelopeValidatorTest` 优先级、`IdempotencyStoreTest`、`SchemaRegistryTest` 写方法注解）；主代码 14,401 行 / 测试 7,457 行 |
| Go / TS / Rust | Go 34 PASS + 1 SKIP、TS 40 pass + 1 skipped、Rust 26 pass；conformance 共用 28 用例夹具 PASS；**预算令牌验签四语对等**（golden 向量逐字节 + 4 类 cause） |
| spec conformance | 28 用例 + 2 黄金帧 + 4 预算向量 ALL PASS；符合性矩阵 61/61 covered PASS；`runner.py` 28/28 PASS |
| 洁净室 | 隔离代理 Node 标准库 server 22/22 PASS（`runner.py --port … --bridge-port …`）；Java 参考实现同 runner 22/22 PASS |
| CI | `scripts/ci.sh` **11/11 PASS**（spec、compliance、Java、registry、Go、TS、wire fuzz 四语、信封 fuzz 四语、Rust SDK 18+8、Rust 服务端 runner 28、WASM 恶意模块 fuzz） |
| 已知环境性失败 | `dubbox-bridge-dubbo` 的 `DubboProviderDirectTest` 在主机网卡变为 169.254.30.74 时超时（Dubbo 2.7 导出到该地址）；改动前 HEAD 用 `git worktree` 同样复现，属环境问题，与本轮改动无关 |
| 已知历史不稳定点 | `XdsEndpointClientTest` 末两条 ACK/NACK 记录竞态断言已改 `await(...)`，连续 3 次通过；`FlowControlTest` 连接窗口用例改为「初始流窗口 0 + 单帧 SETTINGS 释放两条流」，5/5 稳定 |

## 5.5 未闭环、阻塞与 bench-host pending

### 规则

**bench-host 上没跑的项一律记为 pending，不得当作已通过。** 当前 bench-host 不可达（2026-12-24 晚起 ping/ssh 超时）；能在本机完成的照常推进。

> 命名提醒：本节待办编号 `P1–P13` 是 **`p4-results/PENDING-147.md` 的条目号**，与阶段/主题编号 `P11 / P12 / P13` 不是同一套编号，引用时请带上下文。

### 清单（来源：`../p4-results/PENDING-147.md`，文件名保留历史编号）

| # | 主题 | 待验证项 | 当前状态 |
|---|---|---|---|
| P1 | 主题 4 | RTT 扫描跨机核对（`tc netem`） | ✅ 已完成（2026-12-25，`../p4-results/P4-RESULTS.md` §4） |
| P2 | 主题 4 / 主题 1 | 256 KiB / 64 B 同 TLS 公平对照在 bench-host 复跑 | ✅ 已完成（0.1 ms 256 KiB 594.4 vs 871.2；64 B 208.2 vs 418.1） |
| P3 | 主题 1 | P3 未达标项用 bench-host 的 49 µs 基线重测 | 待 bench-host |
| P4 / P5 | 主题 5 | 治理 8 档开关 bench-host 矩阵 + 优化复测 | ✅ 已完成（`../p5-results/P5-RESULTS.md` §8） |
| P6 | 主题 7 | `TripleBridge` 与 bench-host 上 Dubbo 3.3 分支 `3.3.8-SNAPSHOT`（JDK 21）实机对照 | **pending**（本机 M4/JDK 25/3.3.8 release 已测：16 KiB p50 −32%、mean −26%） |
| P7 | 主题 10 | GraalVM native-image / jlink 在 bench-host（Linux/x86）构建与度量 | **pending**（本机 macOS aarch64 已测，大包 +330%） |
| P8 | 主题 6 | 真实 Envoy/Istio 控制面联调（kind/k3s + Istio，自定义 xDS type URL）四项 | **阻塞**：需 bench-host Docker/k8s 环境 |
| P9 | 主题 6 | 影子流量自动化接 nightly（3 服务、24h、差异率 0） | **阻塞**：需真实服务样本 |
| P10 | P1 退出条件 | 3 个内部服务真实影子流量 2 周 | **未执行**：需业务环境 |
| P11 | P2 遗留 | Go/TS 跨主机 conformance 在 bench-host 复跑 | **pending** |
| P12 | E6 | E6 v2 四档 payload 数表在 P3/P4 之后刷新（含 TLS 两档） | **pending** |
| P13 | P3-3 | 流式吞吐与取消释放时延在 bench-host 复测 | **pending**（已有 bench-host P3 结果，此处为回归复核） |

### 其他未定项

- **P-1 退出条件**：隔离代理洁净室（仅授予 `spec/`，Node 标准库）已 22/22 通过并产出规范缺口清单；"真实未参与设计的工程师 1 天内依据规范写出互通 server"仍待真实人员验证（GA-24）；
- **需设计决策 5 项（P12 暴露）**：GA-16 预算 HMAC 密钥分发/序列化/测试向量与验签失败 reason（主题 16 优先）、GA-19 写方法 descriptor 注解缺失与 `x-dubbox-method-kind` 夹具头矛盾、GA-21 gRPC 错误 `:status`（200 vs HTTP 映射）、GA-22 多违规同时出现的判定优先级、GA-23 幂等重放缓存作用域/TTL/冲突语义；覆盖边界 GA-01/GA-25 与限流 header 容差 GA-03 见 `../experiments/p12-cleanroom/SPEC-GAPS.md`；
- **规范未定**：HTTP/3 信封头细节；`dubbox-budget` HMAC 参数在 0.2 已定语法，控制面签发端点与 HMAC 参数属控制面规范，未定；
- **P3 主题 1 原始验收**：`256 KiB seq mean ≤417 µs` 与 `p99 ≤ −20%` 仍未按原验收口径达成（451.7 µs / −15.4%）；已按主题 4 修正为同 TLS 公平口径并反超（见 04 §4.3.5）；
- **主题 5 观察项**：`all-async` 64 B concurrent8 p99 +10.5%；
- **主题 4 观察项**：bench-host 10 ms netem concurrent8 Dubbox p99 67–134 ms 尖刺，需真实跨机复核。

## 5.6 ROADMAP 10 个主题状态

| # | 主题 | 优先级 | 状态 | 一句话结果 |
|---|---|---|---|---|
| 1 | 大包响应拷贝路径优化 | P0 | **已处理（两项未达标）** | 服务端分片直写 + 客户端精确分配；256 KiB seq mean 487.2→451.7（+8.0% vs Dubbo 明文）；p99 −15.4%；64 B 无回归；归因客户端 TLS + 口径不对称 |
| 2 | HTTP/2 发送流控与多路复用公平性 | P0 | **已处理** | 连接/流级窗口 + 轮转调度；gRPC-Java/Go 1.66.0 对端全 PASS；`FlowControlTest` 4 用例 |
| 3 | 全双工流式与取消/超时语义 | P0 | **已处理** | `DuplexStreamHandler` + RST_STREAM(CANCEL)/grpc-timeout；cases 21；吞吐 92–103% grpc-java；取消释放 1.9–3 ms |
| 4 | 跨机 RTT 与 TLS 公平基准 | P1 | **已处理** | bench-host netem + 同 CA mTLS；同 TLS 下全面领先；10 ms concurrent8 尖刺观察项 |
| 5 | 治理热路径开销与策略评估点 | P1 | **已处理** | bench-host 96 行开关矩阵；`all-async` sequential p99 −3.3%/−1.6% 达 ≤5%；PolicyEngine SPI + 本地 YAML/OPA/Cedar |
| 6 | 真实控制面（Envoy/Istio）与影子自动化 | P1 | **阻塞** | 仅离线等效演练与自写控制面；需 Docker/k8s 与真实流量 |
| 7 | Dubbo 3.3 Triple 直连桥 | P1 | **已处理（部分达成）** | 新模块不依赖 Dubbo/Netty；真实 3.3.8 provider 直连；错误矩阵 16 条；16 KiB p50 −32% / mean −26%；bench-host pending |
| 8 | WASM 策略沙箱生产化 | P2 | **已处理** | 1240→1379 行零依赖；Rust 互操作；单次判定 76–211 ns；燃料/深度限制 |
| 9 | 三语言 SDK 差分测试与 wire fuzz | P2 | **已处理** | 两套 1000 例 0 差异；修复 7 类真实缺陷；CI 步骤 7/8 |
| 10 | 冷启动 / 体积 / 内存与 native-image | P2 | **已处理（负结论）** | native-image 启动 30 ms / RSS 99 MB / 64 B p99 −53%，但 256 KiB p99 +330% → 大包场景不建议；jlink 只省体积 |

### ROADMAP-NEXT 主题 11–19 状态（见 `../ROADMAP-NEXT.md`）

| # | 主题 | 状态（2026-12-26） |
|---|---|---|
| 11 | HTTP/2 攻击面与资源耗尽评估 | ✅ 已处理（2026-12-25）：8 类攻击 before/after、`H2HardeningTest` 11、规范 0.4；bench-host 复核 pending |
| 12 | 规范洁净室复现实验 | ✅ 已处理（2026-12-26）：隔离代理 Node server 22/22、`SPEC-GAPS.md` 25 条、规范 0.5；真人复验 GA-24 待做 |
| 13 | 规范↔实现符合性矩阵 | ✅ 已处理（2026-12-25）：`compliance_check.py` + CI 步骤 2；spec 0.8 后 **61 条 / 61/61 covered**（MUST 行 52/52） |
| 14 | 客户端 `H2TlsClient` 与服务端 TLS 写合并 | ⏳ 未开始（P1；本机等效可闭环） |
| 15 | 尾延迟收敛（concurrent8 +10.5% / 10 ms RTT 尖刺） | ⏳ 未开始（P1；本机 DelayProxy + bench-host 复核） |
| 16 | 控制面规范与预算令牌签发 | ✅ 已处理（2026-12-26，spec 0.8）：§5.1 签发端点 + §5.2 密钥轮换，`dubbox-controlplane` 参考实现 16 测试 + 端到端轮换演练；残余跨副本扣减/KMS 分发见 `P16-RESULTS.md` §6 |
| 17 | WASM 拦截器主路径接入与恶意模块健壮性 | ⏳ 未开始（P2） |
| 18 | 反向互操作与发现集成（Dubbo→Dubbox、ZK/Nacos） | ⏳ 未开始（P2） |
| 19 | 生态一致性（ProtoJson conformance、三语言对等、MCP/A2A 官方对端） | ⏳ 未开始（P2） |

## 5.7 下一步：bench-host 复核与本机可先行顺序

1. **本机可先做**（不依赖 bench-host）：**主题 15（尾延迟收敛）→ 主题 14（客户端 `H2TlsClient`）**；主题 16 已随 spec 0.8 闭环；GA-24 真人复验与 C1 真实影子流量待协调。
2. **bench-host 恢复后先补 pending 复核**：P6（TripleBridge 对照）→ P7（native-image Linux/x86 AES 加速）→ P11（Go/TS 跨主机 conformance）→ P12（E6 v2 四档刷新）→ P13（流式吞吐复测）→ P3（256 KiB 基线复测）；注意这里的 P11/P12/P13 是待办编号，不是已完成的主题 11/12/13。
3. **主题 6 解阻**：在 bench-host 上起 kind/k3s + Istio，注册自定义 xDS type URL，跑四项验收（v1→v2 热更新 / stale NACK / removed 清空 / 控制面 `kill -9` fail-static）；把 `experiments/shadow-drill/run.sh` 接 nightly。
4. **按需推进的工程优化**（已写入 `P3-PERF-ANALYSIS.md` §4，尚未全部实施）：
   - 客户端 `H2TlsClient`（`SSLEngine` 直连 + 流式解析）替代 JDK HttpClient 传输层，主攻 256 KiB 差距（主题 14）；
   - 服务端帧头 + 首段载荷合并为一次 TLS record 写（主题 14）；
   - 治理异步账本队列 MPSC 无锁化，收敛 concurrent8 p99 +10.5%（主题 15）；
   - 真实跨机复核 10 ms RTT concurrent8 尖刺（主题 15）。
5. **验证剩余退出条件**：真实人员 1 天写出互通 server（P-1 退出条件，GA-24）；3 个内部服务 2 周真实影子流量（P1）。
6. **文档同步**：任何数字刷新后，更新对应 `*-RESULTS.md` 与 `docs/04-performance-results.md` 的口径/结论，保持"数字必须带口径"的约定。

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
