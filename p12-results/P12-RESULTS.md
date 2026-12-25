# P12：规范洁净室复现实验（主题 12）结果 — 2026-12-26

> 结论先行：**隔离实现者仅读取 `spec/`（规范 + JSON Schema + registry + conformance 夹具），用 Node.js 标准库（`node:http2`/`node:net`）从零写出可互通 server；中立执行器 `runner.py` 对其 22/22 用例全过（`pass: 22, fail: 0, total: 22`），并产出 25 条规范缺口（16 已修 / 4 文档待修 / 5 需设计决策）。**
> 同步闭环：0.5 规范回写、`cases.json` reject 端点补全（GA-02）、Echo `echo.proto`/`echo.pb` 契约与可复现 descriptor、符合性矩阵 36/36 covered；发现的夹具 `runner.py` 5 字节 SETTINGS 帧缺陷已修复（GA-06）。
> 环境：本机 macOS 27.0 / arm64（Apple Silicon），Node **v25.9.0**（`node:http2` 底层 nghttp2）、Python **3.9.6**、Zulu JDK **25.0.3**、loopback 明文 h2c；bench-host 仍不可达，所有依赖它的复核项保持 pending，本文无跨机数字。
> **诚实声明**：本次「洁净室实现者」是一个被隔离的 AI 子代理（仅授予 `spec/` 读权限与 `experiments/p12-cleanroom/` 写权限，禁止读 `dubbox-*` 源码、其它实验与 git 历史），**不是真人未参与设计工程师**；P-1 退出条件中「真实人员 1 天内复现」仍待真人复验（GA-24）。

## 1. 交付物

| 文件 | 说明 |
|---|---|
| `experiments/p12-cleanroom/server.mjs` | 洁净室实现（Node 标准库，零第三方依赖）：CLI `--port <native> [--bridge-port <bridge>]`；覆盖信封校验、错误 trailers、unary/四种流式、取消/deadline、预算、限流、大消息、迁移桥 |
| `experiments/p12-cleanroom/run.sh` | 一键复跑：启动 `server.mjs` → 等待端口 → 运行 `spec/conformance/runner.py --json results.json` → 清理进程 |
| `experiments/p12-cleanroom/results.json` | `runner.py` 机读结果：`pass=22, fail=0, total=22`（逐用例 pass/detail） |
| `experiments/p12-cleanroom/GAPS-RAW.md` | 隔离实现者的原始逐条缺口/歧义记录（G01–G24，含规范引言、从夹具推断的内容与实现选择） |
| `experiments/p12-cleanroom/SPEC-GAPS.md` | 验收归并版：**25 条，分「已修 / 文档待修 / 需设计决策」三类**，编号 GA-01..GA-25 与规范/runner 引用一致 |
| `spec/dubbox-1.md` | 规范 **0.5**：固定 schema-hash 口径、Echo 契约、`DUBBOX_SIMULATED` 注册、错误 trailer 头名（`dubbox-error-fix-hint`）、`retry_after_ms` 双写、成功流 trailers、`grpc-timeout` 取更严、`actual_bytes` 原始请求体口径、Echo 演示端点与 `runner.py` 契约 |
| `spec/conformance/proto/dubbox/conformance/v1/echo.proto` + `echo.pb` + `build_echo.sh` | 唯一规范契约 descriptor set；`build_echo.sh` 可复现 5640 B、hash `a4f44c04c3d9ec5208eb34f635373dc29bebf0ae76f1021011e656ddcb8b97ff` |
| `spec/conformance/cases.json` | 22 用例补全 `endpoint`/`body_bytes`/`prime_calls`/`repeat_calls`/`grpc_timeout`/`stats_endpoint`（执行器字段，三语言测试不读取） |
| `spec/conformance/runner.py` | 仅 Python 标准库的中立执行器（HTTP/2 + HPACK/Huffman + 流控）；**修复 SETTINGS 帧为 6 字节合法载荷（GA-06）** |
| `spec/registry.json` | 登记 Echo 服务 descriptor 与 hash |
| `spec/compliance.json` + `spec/conformance/compliance_check.py` | 符合性矩阵 36/36 covered（C09 schema-hash、C33 重复方法登记均闭环） |
| `scripts/ci.sh` | 8 步门禁（含 compliance、echo.pb verify/lint/check、Go/TS conformance、wire/信封 fuzz） |

## 2. 实验方法与隔离边界

1. **最小信息集先行**：在 `spec/conformance/` 补齐 `echo.proto`/`echo.pb`/`build_echo.sh`、在 `cases.json` 补齐执行字段与全部 reject 用例的 `endpoint`；schema-hash 在规范 §3 固定为「整份 FileDescriptorSet 字节 SHA-256」。
2. **隔离约束**：实现子代理仅能读取 `spec/` 与写入 `experiments/p12-cleanroom/`；禁止读取 `dubbox-*` 源码、其它实验与 git 历史。其上下文只有任务说明（CLI 契约与允许目录）与 `spec/` 文件。
3. **执行**：`python3 spec/conformance/runner.py --port 19588 --bridge-port 19589 --json results.json`，22 条逐用例记录 pass/detail。
4. **记录卡点**：实现者把每条需要从 fixture/runner 推断或规范未定义的点写入 `GAPS-RAW.md`（G01–G24）；随后按验收要求归并为 `SPEC-GAPS.md` 三类。
5. **回写与修复**：可判定的规范/夹具缺口回写 `spec/dubbox-1.md` 0.5 并实现修复（runner SETTINGS 帧）；真正需要协议负责人拍板的保留在「需设计决策」。

## 3. 结果

### 3.1 用例结果

- 洁净室 Node server：**22/22 PASS**（`experiments/p12-cleanroom/results.json`，退出码 0；重复运行稳定）。
- Java 参考实现（`ConformanceServer 19590 plaintext-dev x x 19591` + 修复后的 `runner.py`）：**22/22 PASS**，确认 runner 修改未破坏参考实现互认。
- 工具链回归：`scripts/ci.sh` **8/8 PASS**（spec validate、compliance 矩阵、Java 全量 **230/230**、schema registry verify/lint/check、Go conformance、TS conformance、wire fuzz、信封差分 fuzz）。

### 3.2 规范缺口归类（详见 `experiments/p12-cleanroom/SPEC-GAPS.md`）

| 类别 | 数量 | 代表条目 |
|---|---:|---|
| 已修（0.5 规范/夹具/runner 已闭环） | 16 | **GA-06** runner 发送 5 字节 SETTINGS 载荷（违反 RFC 9113 §6.5，Node/nghttp2 直接 `GOAWAY(FRAME_SIZE_ERROR)`）→ 修为 6 字节 `struct.pack(">HI", ...)`；**GA-04** `actual_bytes` 按 HTTP 原始请求体计（不扣 5 字节 gRPC 前缀）；**GA-09** `DUBBOX_SIMULATED` 注册进 §4.2；**GA-07/08** `dubbox-error-fix-hint` 头名与 `retry_after_ms` 双写；**GA-13** `grpc-timeout` 与 `dubbox-deadline` 取更早者；**GA-10/11/12/20** Echo 演示端点、`StreamStats`、`Collect` 字节口径、匿名限流键；**GA-02** reject 用例 `endpoint`；**GA-05** 幂等键错误 `method` 无前导 `/`；**GA-14** 成功流 trailing HEADERS `grpc-status: 0`；**GA-15/17** 预算夹具 `policy_id`/计数作用域；**GA-18** 迁移桥 CLI/metadata 契约 |
| 文档待修（已知限制，不阻塞 22 用例） | 4 | **GA-01** runner 仅覆盖 gRPC binary h2c，Binary/JSON/Connect/gRPC-Web 矩阵未由中立执行器验证；**GA-03** 限流 header 容差 `1..20` 与 details 精确 `20` 双重标准待统一；**GA-24** 真实未参与工程师复验未做；**GA-25** mTLS/`plaintext-dev` 与 §2 抗 DoS 限额不在 22 用例执行器覆盖范围 |
| 需设计决策（协议/控制面拍板） | 5 | **GA-16** 预算 HMAC 密钥分发/规范序列化/测试向量与验签失败 reason（主题 16）；**GA-19** 写方法 descriptor 注解缺失、`x-dubbox-method-kind` 夹具头矛盾；**GA-21** gRPC 错误 `:status`（200 vs HTTP 映射）；**GA-22** 多违规同时出现的判定优先级；**GA-23** 幂等重放缓存作用域/TTL/冲突语义 |

### 3.3 关键观察

- **规范可复现性**：干净实现者能仅凭 `spec/` 通过全部 22 用例；真正卡住实现的是**执行器夹具缺陷（GA-06）**与**错误/trailer 与演示端点的隐含口径（GA-07..GA-20）**，后者已在 0.5 明文固化。
- **夹具缺陷已暴露并修**：`runner.py` 只有 5 字节 SETTINGS 帧能通过 Java `H2Server`（实现较宽容），却在 Node/nghttp2 上被严格拒绝；修复后两种服务端均 22/22。洁净室原始 `server.mjs` 的 loopback 修复前端按隔离产物保留，对合法 6 字节帧透明。
- **设计决策不偷跑**：预算签名（GA-16）、写方法注解（GA-19）、gRPC `:status`（GA-21）、多违规优先级（GA-22）、幂等缓存语义（GA-23）未擅自定论，留在清单等待拍板。

## 4. 复现

```bash
cd /Users/kimmking/git/apache/dubbox

# 1) 洁净室 Node server + 中立执行器（22/22）
bash experiments/p12-cleanroom/run.sh

# 2) 重新生成 Echo descriptor 并核对 hash
bash spec/conformance/build_echo.sh
shasum -a 256 spec/conformance/echo.pb

# 3) Java 参考实现 + 同一 runner（22/22）
CP="dubbox-transport-http/target/classes:dubbox-core/target/classes:dubbox-codec-proto/target/classes"
JAVA_HOME="$HOME/.jenv/versions/25.0.3" PATH="$HOME/.jenv/versions/25.0.3/bin:$PATH" mvn -B -q test-compile
"$HOME/.jenv/versions/25.0.3/bin/java" -cp "$CP" dev.dubbox.transport.ConformanceServer 19590 plaintext-dev x x 19591 &
python3 spec/conformance/runner.py --port 19590 --bridge-port 19591

# 4) 规范与门禁
python3 spec/conformance/compliance_check.py --list
PYTHONPATH=/opt/homebrew/Cellar/glances/4.5.8/libexec/lib/python3.15/site-packages \
  /opt/homebrew/bin/python3.15 spec/conformance/validate.py
JAVA_HOME="$HOME/.jenv/versions/25.0.3" PATH="$HOME/.jenv/versions/25.0.3/bin:/opt/homebrew/bin:$PATH" bash scripts/ci.sh
```

> 本机 `validate.py` 依赖 `jsonschema`；系统 Python 3.9 无该包且无网络安装，上面的 `PYTHONPATH` 借用本机已装 glances 的 Python 3.15 site-packages（jsonschema 4.26.0）。CI 在有 `jsonschema` 的环境直接执行。

## 5. 未闭环与边界

- **真实人员复验（GA-24）**：隔离代理缩短了实验循环并暴露了文档缺口，但不能替代「未参与设计的真人工程师」验证；P-1 退出条件仍标为待真人复验。
- **覆盖边界（GA-01/GA-25）**：中立 `runner.py` 只跑 gRPC binary 形态的 h2c loopback；Binary/JSON/Connect/gRPC-Web 形态、mTLS、§2 抗 DoS 帧率限额由各实现测试与 P11 实验覆盖。
- **需设计决策 5 项**：见 `SPEC-GAPS.md` 第三节；主题 16（控制面与预算签发）应优先关闭 GA-16。
- **bench-host 复核**：仍不可达，所有依赖它的复核项保持 pending，本文不含跨机结果。

内容由AI生成

---
AIGC:
  Label: "1"
  ContentProducer: 001191340100MA8QP9WJ5400000
  ProduceID: b9267d14-dd27-41a7-875d-d2b1bff97505:p12-cleanroom-2026-12-26
  ReservedCode1: ""
  ContentPropagator: 001191340100MA8QP9WJ5400000
  PropagateID: b9267d14-dd27-41a7-875d-d2b1bff97505:p12-cleanroom-2026-12-26
  ReservedCode2: ""
---
