# P11：HTTP/2 攻击面与资源耗尽（主题 11）+ 规范↔实现符合性矩阵（主题 13）结果 — 2026-12-25

> 结论先行：**主题 11 全部 8 类攻击序列在修改前均无有效拦截（无 GOAWAY / 无 RST / 无上限），修改后全部按规范限额拒绝或封闭，正常探针 60/60 通过、p50 0.07–0.11 ms（loopback，无回归）；本阶段 Java 全量 229/229 通过（+11 `H2HardeningTest`；合并 P12 后当前全仓 230/230，`dubbox-transport-http` 68 用例）。**
> **主题 13：`spec/compliance.json` 36 条 MUST/MUST NOT 条款 → 实现 → 测试矩阵落地（34 covered / 1 partial / 1 gap），`compliance_check.py` + `scripts/ci.sh` 门禁上线；本轮顺带关闭 F1/F2/F3/F5，F4（schema-hash 口径）partial、C33（重复方法登记）gap 保留。**
> **后续更新（2026-12-26）**：C09（schema-hash 口径）与 C33（重复方法登记）已随主题 12/13 闭环，矩阵现为 36/36 covered、规范 0.5；见 `p12-results/P12-RESULTS.md` 与 `experiments/p12-cleanroom/SPEC-GAPS.md`。
> 环境：本机 Apple M4 aarch64 / Zulu JDK 25.0.3（`UseAES=true`）/ loopback 明文；bench-host 不可达，其复核项仍记 pending。

## 1. 交付物

| 文件 | 说明 |
|---|---|
| `dubbox-transport-http/src/main/java/dev/dubbox/transport/H2Server.java` | 抗 DoS 限额：SETTINGS 宣告（`MAX_CONCURRENT_STREAMS=100`、`MAX_HEADER_LIST_SIZE=16384`）、并发流超限 `RST_STREAM(REFUSED_STREAM)`、`CONTINUATION` 重组、头块/头数量/头块字节上限、`RST_STREAM`/`PING` 每秒 100 帧限流、默认 4 MiB 单消息上限（不依赖 `PolicySource`）、连接级请求体累积 8 MiB、全双工入站队列 256 条、`H2Violation` → GOAWAY（含优雅半关闭 + 排空，避免 RST 吞掉 GOAWAY） |
| `dubbox-transport-http/src/main/java/dev/dubbox/transport/Hpack.java` | 解码越界校验（`readInt`/`readString` 对 `end` 检查，截断/整数溢出直接 `IllegalArgumentException` → `GOAWAY(COMPRESSION_ERROR)`，不再读 payload 残留字节） |
| `dubbox-transport-http/src/test/java/dev/dubbox/transport/H2HardeningTest.java` | 11 个集成测试（真实 `H2Server` + `RawH2Client`，见 §3） |
| `dubbox-transport-http/src/test/java/dev/dubbox/transport/RawH2Client.java` | 测试客户端扩展：记录服务端 SETTINGS / GOAWAY（码 + debug）、任意帧发送、头块编码复用 |
| `experiments/h2-dos/src/DosServer.java` | 度量用明文 `H2Server`（Echo + SlowDuplex 慢消费者），每 20 ms 写 heap/threads/active_streams 采样 |
| `experiments/h2-dos/attack.py` | 8 类攻击序列 + 正常探针（仅标准库原始 socket；HPACK 字面量编码、帧工具、GOAWAY/RST/DATA 解析） |
| `experiments/h2-dos/run.sh` | 一键复现：编内核 → 起 DosServer → 攻击 → `../results/h2-dos-<label>.jsonl`（`BASELINE_CLASSES` 可指向旧构建做 before/after 对照） |
| `spec/dubbox-1.md` | **0.4**：§2 规则 4 补全（4 MiB 不依赖策略源 + 并发流服务端强制）；新增 §2 规则 5 抗 DoS 默认限额；§4.5 规则 4 消除矛盾；§8 用例数 14→22 |
| `spec/compliance.json` | 主题 13 矩阵（36 entry：34 covered / 1 partial / 1 gap） |
| `spec/conformance/compliance_check.py` | 矩阵门禁：quote 必须在规范正文、impl/tests 路径必须存在、含 MUST 的规范行必须被覆盖、§8 用例数必须与夹具一致 |
| `scripts/ci.sh` | 新增步骤 2「spec compliance matrix」；原步骤 2–7 顺延为 3–8 |
| `p11-results/h2-dos-before.jsonl` / `h2-dos-after.jsonl` | 攻击序列原始度量（before = `69cbc62` worktree 构建；after = 本次） |

## 2. 主题 11：攻击序列 before/after 实测（本机 loopback，JDK 25.0.3）

before = HEAD `69cbc62`（worktree `/tmp/dubbox-base` 只编三模块 classes）；after = 本次工作区。
每行均为一次独立连接；`heap_*` 为 DosServer 进程内 Java heap 采样（20 ms 间隔，峰值 − 基线），`threads_peak` 为 `ThreadMXBean` 平台线程数（Java 25 虚拟线程不计入，故流线程数看 `stream_flood` 的 RST/状态而非线程数）。

| 攻击 | 修改前（`69cbc62`） | 修改后 | 判定 |
|---|---|---|---|
| `rapid_reset`（HEADERS+END_STREAM 后立刻 RST(CANCEL) 连发 1000 次） | **无 GOAWAY**，1000 流耗时 1742 ms 才发完，heap 峰值 +2,113 KB，连接保持 | **GOAWAY 11（ENHANCE_YOUR_CALM，"too many RST_STREAM"）**，2.3 ms 内断开，heap +0 | ✔ 拦截 |
| `ping_flood`（1000 次非 ACK PING） | **无 GOAWAY**，全部 ACK，heap +984 KB | **GOAWAY 11（"too many PING"）** | ✔ 拦截 |
| `continuation_flood`（HEADERS 无 END_HEADERS + 连续 CONTINUATION 8 KiB） | 发到第 17 帧（139,519 B）后连接被**静默断开（无 GOAWAY）**（旧代码 `case 0x09 → return`） | **GOAWAY 11（"header block too large"）**（16 KiB 头块上限） | ✔ 合规拒绝 + 重组支持 |
| `header_list_bomb`（2000 个自定义头，块 23,145 B） | **接受并解码**，返回 1 个错误响应（无头数量/大小上限） | **GOAWAY 11**，responded_headers=0 | ✔ 拦截 |
| `oversized_block`（单头块 65,536 B） | **接受并响应**（无上限） | **GOAWAY 11** | ✔ 拦截 |
| `stream_flood`（一次连接 300 条只发 HEADERS 的半开流） | **0 个拒绝**，300 条全部接受（pending 累积），heap +1,216 KB | **200 个 `RST_STREAM(REFUSED_STREAM)`，仅前 100 条接受**，heap +768 KB | ✔ 限额 100 生效 |
| `body_over_limit`（5 MiB 请求体，默认上限 4 MiB） | 整包累积（heap 峰值 **+31,080 KB**）并开始回显（回 65,535 B 后停在流控窗口，未结束） | **响应立即结束、0 字节回显**（`DUBBOX_MESSAGE_TOO_LARGE`），heap +14,336 KB（≈4 MiB 上限 + JVM 波动） | ✔ 拦截 |
| `duplex_queue_base`（SlowDuplex 灌 2000 条消息，handler 永不消费） | **无 RST**，入站队列无界增长（heap +2,601 KB） | **`RST_STREAM(ENHANCE_YOUR_CALM)`**（队列 256 条上限）+ 流取消 | ✔ 拦截 |
| 正常探针（60 个 unary Echo，同一连接顺序请求） | 60/60，p50 0.108 ms / p99 2.685 ms（首请求含连接建立） | 60/60，p50 0.072 ms / p99 0.111 ms；每类攻击后 10 连探针 10/10 | ✔ 无回归 |

原始数据：`p11-results/h2-dos-before.jsonl`、`p11-results/h2-dos-after.jsonl`（每行含攻击名、序列计数、GOAWAY 码与 debug、RST、heap/threads）。

### 2.1 新增测试（`H2HardeningTest`，11 个；本阶段 Java 全量 229/229，合并 P12 后当前 230/230）

1. `settingsAdvertiseHardeningDefaults`：SETTINGS 宣告 `MAX_CONCURRENT_STREAMS=100` / `MAX_HEADER_LIST_SIZE=16384` / `INITIAL_WINDOW_SIZE=1 MiB`。
2. `concurrentStreamsOverLimitRefusedAndNormalStreamStillWorks`：占满 100 条流后第 101 条收到 `RST_STREAM(REFUSED_STREAM)`，已接受流正常返回。
3. `continuationHeaderBlockIsReassembled`：HEADERS(无 END_HEADERS) + CONTINUATION(END_HEADERS) 半字节切分后请求正常处理、无 GOAWAY。
4. `tooManyHeadersRejectedWithEnhanceYourCalm`：头数量 >128 → GOAWAY(11)，请求不被正常处理。
5. `oversizedHeaderBlockAcrossContinuationRejected`：HEADERS 16,384 B + CONTINUATION 1 B → GOAWAY(11)。
6. `bodyOverDefault4MiBRejectedWithMessageTooLarge`：4 MiB+16 KiB 请求体（无 `PolicySource`）→ 响应 `dubbox-error-code = DUBBOX_MESSAGE_TOO_LARGE`。
7. `rapidResetFloodRejectedWithGoaway`：HEADERS+RST 200 连发 → GOAWAY(11)。
8. `pingFloodRejectedWithGoaway`：150 个 PING → GOAWAY(11)，debug 含 PING。
9. `duplexInboundQueueOverflowRstAndCancel`：SlowDuplex 发 400 条 → `RST_STREAM(11)` 且 `activeStreams` 回落 0。
10. `malformedHeaderBlockYieldsCompressionErrorGoaway`：截断 HPACK 字面量 → GOAWAY(9, COMPRESSION_ERROR)（不泄漏未受检异常、不静默断连）。
11. `duplicateStreamIdYieldsProtocolErrorGoaway`：同流 ID 重复 HEADERS → GOAWAY(1, PROTOCOL_ERROR)。

回归：`mvn -B test` 11 个 Maven 子模块（+根 POM）全 SUCCESS（本阶段 `dubbox-transport-http` 67 = 原 56 + 11、全仓 229/229=原 218+11；合并 P12 后当前 `dubbox-transport-http` 68、全仓 230/230）；`spec/conformance/validate.py` 22 用例 + 2 黄金帧 ALL PASS。

### 2.2 残余边界（未在本次闭合，显式登记）

- **全双工入站队列按条数（256）限、未按字节限**：单条 gRPC 消息最大 4 MiB → 理论最坏 256 × 4 MiB ≈ 1 GiB/流；下一批改为「条数 + 字节」双上限。
- 每连接最坏流级接收窗口 100 流 × 1 MiB（连接总接收窗口 1 MiB，已由 `MAX_CONN_BODY_BYTES=8 MiB` 的累积上限挡住未完成请求体）；连接/进程级连接数、总线程数无上限（部署侧承担）。
- 被拒绝/丢弃流上的 `WINDOW_UPDATE` 仍会随 DATA 到达补发（带宽洪泛可继续，内存有界）；如需严格「拒绝流不再补窗」需读循环区分流状态补窗。
- `Hpack` 动态表固定 4096，不随对端 `SETTINGS_HEADER_TABLE_SIZE` 调整（F6 仍部分）；头名合法性（RFC 9113 禁止大写/连接相关头等）未新增全量校验（既有信封校验只覆盖 `dubbox-*` 语义）。
- bench-host 复核 pending：本机 loopback 数字不可冒充跨机结果。

## 3. 主题 13：规范 ↔ 实现符合性矩阵

- **`spec/compliance.json`**：36 条 entry（C01–C36），覆盖规范中每一行含 MUST/MUST NOT 的条款（33 行，RFC 2119 说明行除外）；字段：`id / section / level / spec_quote / requirement / impl[] / tests[] / status / note`。
- **状态**：`covered 34 / partial 1 / gap 1`。
  - `partial C09`：`dubbox-schema-hash` 规范写「服务 descriptor 的 SHA-256」，实现为「整个 descriptor set 字节」（`SchemaRegistry.java:84`），夹具 Echo 服务无 proto/descriptor 集（F4，属主题 12 洁净室先补的最小信息集；已在 spec 0.5 决策为整份 FileDescriptorSet 字节 SHA-256，见 `p12-results/P12-RESULTS.md`）。
  - `gap C33`：『descriptor 生成的多形态端点禁止同一方法重复登记映射』当前 `H2Server.register*` 为后写覆盖、无显式拒绝与测试（排下一批）。
- **`spec/conformance/compliance_check.py`**：5 条规则（quote 逐字出现在规范正文、impl/tests 路径存在、covered 必须有 tests / gap 必须写 note、含 MUST 的规范行必须被 quote 覆盖、§8 用例数与 `cases.json` 一致）；`--list` 打印矩阵摘要；当前输出 `compliance: entries=36 covered=34 partial=1 gap=1 must_lines_covered=33` → **PASS**。
- **`scripts/ci.sh`**：新增步骤 2（`spec compliance matrix`），后续步骤顺延；`docs`/README 索引更新见下。
- **本轮顺带关闭的 F 项**：F1（并发流 100 未实现→已实现）、F2（CONTINUATION 直接断连→已重组/合规 GOAWAY）、F3（4 MiB 默认不生效→无条件生效）、F5（§8 写 14 用例实际 22→规范 0.4 对齐 + `compliance_check.py` 门禁）。

## 4. 复现

```bash
# 本机（macOS / 任意有 JDK 17+）：before/after
cd /Users/kimmking/git/apache/dubbox
git worktree add /tmp/dubbox-base 69cbc62
( cd /tmp/dubbox-base && PATH=/opt/homebrew/bin:$PATH mvn -o -q -pl dubbox-core,dubbox-codec-proto,dubbox-transport-http -am compile -DskipTests )
BASELINE_CLASSES="/tmp/dubbox-base/dubbox-core/target/classes:/tmp/dubbox-base/dubbox-codec-proto/target/classes:/tmp/dubbox-base/dubbox-transport-http/target/classes" \
  bash experiments/h2-dos/run.sh experiments/h2-dos/results before
bash experiments/h2-dos/run.sh experiments/h2-dos/results after

# Java hardening 测试 + 全量
PATH=/opt/homebrew/bin:$PATH mvn -q -pl dubbox-transport-http test -Dtest=H2HardeningTest
PATH=/opt/homebrew/bin:$PATH mvn -B test

# 规范符合性矩阵（CI 步骤 2）+ 夹具自检
python3 spec/conformance/compliance_check.py --list
python3 spec/conformance/validate.py
```

内容由AI生成

---
AIGC:
  Label: "1"
  ContentProducer: 001191340100MA8QP9WJ5400000
  ProduceID: a3aef624-7ddb-4a2f-bc30-b39d0f79412c:7b2caedc-84d9-40bd-88d4-c2c9cff5a518
  ReservedCode1: ""
  ContentPropagator: 001191340100MA8QP9WJ5400000
  PropagateID: a3aef624-7ddb-4a2f-bc30-b39d0f79412c:7b2caedc-84d9-40bd-88d4-c2c9cff5a518
  ReservedCode2: ""
---
