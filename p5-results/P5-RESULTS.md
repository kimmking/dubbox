# P5：ROADMAP 主题 9「三语言 SDK 差分测试与 wire fuzz」结果（2026-12-24）

> 环境：本机 macOS（M4）· Java 17.0.19（测试）/ Java 25（差分 runner 也可）· Go 1.25.x · Node v24.21.0。
> **147 不可达 → 一切需要 147 的验证都记在 `p4-results/PENDING-147.md`，本文件不做 147 结论。**
> 本轮范围：主题 9（全在本机闭环）。主题 7 / 8 / 10 的「本机可做部分」见 ROADMAP 状态列。

## 0. 一句话结论

三语言 SDK 对**畸形 trailer 头**的归一化此前完全不同：固定种子 1000 例随机 wire 头集上，
Java 587 例偏差（其中 **449 例直接抛未受检 `NumberFormatException`**）、Go 434 例、TS 447 例。
本轮把「容错读取」写进规范 §4.4.1 并统一三语言实现，修复后 **1000/1000 用例 oracle 偏差 0、跨语言差异 0**；
另外用随机畸形 HTTP/2 帧对 H2Server 做了 200 条连接的 wire fuzz，**服务端未崩未挂、后续正常调用可用**。

## 1. 交付物

| 产物 | 落点 | 说明 |
|---|---|---|
| 规范 §4.4.1「客户端对 trailer 头的容错读取」 | `spec/dubbox-1.md` | 三语言同口径的**读取规则**（不是写出规则）：`grpc-status` 缺失=成功、去空白后 1–3 位十进制且 ≤16 否则 `unknown(2)`；`dubbox-error-code` 缺失/空 → `DUBBOX_INTERNAL`；`retryable` 严格小写 `true`；`retry_after_ms` 非法 → 0；`grpc-message` 缺失/空 → `"error"`；details 多值 `", "` 合并；HTTP 状态按 §4.1 + `MESSAGE_TOO_LARGE`→413 |
| 差分 fuzz 生成器 + oracle + 驱动 | `spec/conformance/wire_fuzz.py` | `gen`（固定种子随机头集，含随机头序 / 大小写 / 空白 / 畸形值 / 噪声头）与 `run`（调三语言执行器 → 与独立 oracle 比对 + 两两差分；`--allow-missing` 缺工具记 SKIP；`--report` 落 JSON） |
| Java 执行器 | `dubbox-transport-http/src/test/java/dev/dubbox/transport/WireDiffRunner.java` | 走生产路径 `HttpClientTransport.parseGrpcStatus` / `wireError`（无 JUnit 依赖，由 python 以 `java -cp test-classes…` 调） |
| Java 生产改动 | `dubbox-transport-http/src/main/java/dev/dubbox/transport/HttpClientTransport.java` | 把 `send()` 内联错误映射抽成 `parseGrpcStatus` / `parseRetryAfterMs` / `wireError` 三个包级静态方法（§4.4.1 容错） |
| Go 生产改动 + 执行器 | `sdks/go/client.go`、`sdks/go/cmd/fuzzdiff/main.go` | `ParseGrpcStatus` / `GrpcStatusFrom` / `parseRetryAfterMs`；Unary / Stream / ClientStream 统一用 `GrpcStatusFrom`；执行器走 `GrpcStatusFrom` + `ErrorFrom` |
| TS 生产改动 + 执行器 | `sdks/typescript/src/index.ts`、`sdks/typescript/tools/wire_diff.ts` | `parseGrpcStatus` / `grpcStatusFrom` / `parseRetryAfterMs`；`unary` / `stream` / `ClientStream.finish` 统一用 `grpcStatusFrom`；`errorFrom` 空串回落；执行器走 `grpcStatusFrom` + `errorFrom` |
| 单测（锁死口径） | Java `WireErrorParseTest`（3）、Go `wire_parse_test.go`（4）、TS `sdk.test.ts`（+3） | 合法/非法/越界 `grpc-status`、`retry-after` 容错、默认值、严格 `retryable`、413 与 details |
| 服务端 wire fuzz | `dubbox-transport-http/src/test/java/dev/dubbox/transport/WireFuzzTest.java`（5 测试） | 坏前言 / 前言后随机字节 / 随机帧（type 0–9、任意 flags/streamId/payload）/ 随机 HPACK 头块 / 前言后立即断开，各 40（断开 20）条连接；断言「服务端还活着 + Echo 仍可用」 |
| CI 门禁 | `scripts/ci.sh` 步骤 6 | `WIRE_FUZZ_N=50`（PR 档）/ `WIRE_FUZZ_N=1000`（nightly）；缺 go/node 时 `--allow-missing` 记 SKIP |

## 2. 修复前的三语言偏差（固定种子 20261224，n=1000，逐字段 vs oracle）

做法：把 `HEAD`（`092a68c`）的三套 SDK 映射逻辑原样搬出来，对同一份 `/tmp/cases1000.tsv` 跑一遍。

| 语言 | 偏差例数 | 主要形态 |
|---|---|---|
| Java（修复前） | **587 / 1000** | **449 例 `NumberFormatException`**（`grpc-status=abc` / ` 8` / `""`；`retry-after=abc` 等）；`Boolean.parseBoolean("TRUE")` → true（与 Go/TS 不一致）；`" 8"` 解析失败 |
| Go（修复前） | **434 / 1000** | `atoiOrZero("abc")=0` → **把坏掉的 grpc-status 当成功（fail-open）**（360 例）；`retry-after=" 100 "` → 0；`grpc-status="008"` → 解析差异 |
| TS（修复前） | **447 / 1000** | `Number("abc")=NaN` → `grpc_code=NaN`、`grpc=unknown`；`retry_after_ms=NaN`；空 `dubbox-error-code` / 空 `grpc-message` 不回落默认值（Java/Go 回落） |

代表性例子：

- **w0004**（`grpc-status=13`、`dubbox-error-retry-after-ms=1e3`、`dubbox-error-retryable=yes`、`dubbox-error-code=dubbox_deadline_expired`）：
  修复前 Java → `{"crash":"NumberFormatException"}`（`Long.parseLong("1e3")`）；修复前 TS → `retry_after_ms=NaN`；
  oracle → `retry_after_ms=0`、`retryable=false`、`grpc_code=13`。
- **w0001**（`grpc-status=+3`）：修复前 Java `Integer.parseInt("+3")=3`、TS `Number("+3")=3`（都把它当合法码），oracle 规定 1–3 位**十进制数字**（不含 `+`）→ `unknown(2)`；Go `atoiOrZero("+3")=0` → 误判成功。

## 3. 修复后（seeded 20261224，n=1000）

```
wire_fuzz: seed=20261224 n=1000 langs=go,java,ts  ok采用例=257  oracle 偏差=0  跨语言差异=0
```

- 成功（`grpc-status` 缺失或解析为 0）257 / 1000；错误 743 / 1000，三语言两两逐字段全等。
- 复现：
  ```bash
  export PATH=/opt/homebrew/bin:$PATH
  mvn -B -q -DskipTests test-compile            # Java runner 在 test-classes
  (cd sdks/go && go build ./...)
  python3 spec/conformance/wire_fuzz.py run --seed 20261224 --n 1000
  ```

## 4. 服务端 wire fuzz（H2Server）

`WireFuzzTest`（明文 prior-knowledge，种子 20261224）：5 类畸形输入共 200 条连接 → 全部通过（0.72 s）：
坏前言 40、前言后随机字节 40、随机帧 40、随机 HPACK 头块 40、前言后立即断开 20。
每条之后重建 `RawH2Client` 做一次真实 Echo（带信封头），断言回显一致且服务端未挂。**本轮未发现服务端崩溃/挂死**（此前 P3 已修 >16 KiB unary 未分帧的缺陷）。

边界：只覆盖明文 prior-knowledge 形态的帧/HPACK fuzz；TLS 形态与流式（`END_STREAM` 后/取消后）畸形输入未覆盖（P2 遗留）。

## 5. 验收对照（ROADMAP 主题 9）

| 验收项 | 结果 |
|---|---|
| 三语言在 1000 随机用例上 0 差异 | **达标**：oracle 偏差 0、跨语言差异 0（seed 20261224） |
| 至少发现并修复 1 个真实边界缺陷 | **达标**：6 类真实缺陷（Java 449/1000 未受检异常、Go fail-open 等），已修复并加单测 |
| CI 新增 fuzz 步骤 | **达标**：`scripts/ci.sh` 步骤 6（PR=50 例 / nightly=1000 例） |
| 高价值种子固化进 `cases.json` | **未做（有意）**：`cases.json` 是服务端行为夹具（二十余用例），本轮差分对象是**客户端归一化**，故以「规范 §4.4.1 + wire_fuzz 固定种子 + 三语言单测」固化，不污染服务端夹具 |

## 6. 改动文件

- 规范：`spec/dubbox-1.md`（§4.4.1 + 变更记录）
- 内核/传输：`dubbox-transport-http/.../HttpClientTransport.java`
- SDK：`sdks/go/client.go` + `sdks/go/cmd/fuzzdiff/main.go` + `sdks/go/wire_parse_test.go`；`sdks/typescript/src/index.ts` + `sdks/typescript/tools/wire_diff.ts` + `sdks/typescript/test/sdk.test.ts`
- 测试：`WireErrorParseTest.java`、`WireFuzzTest.java`、`WireDiffRunner.java`
- 工具/门禁：`spec/conformance/wire_fuzz.py`、`scripts/ci.sh`
- 文档：本文件、`p4-results/PENDING-147.md`、`ROADMAP.md` 状态

## 7. 回归结果（本机，2026-12-24）

- Java：`mvn -B test -pl '!dubbox-bridge-dubbo'` → **173/173 通过**（新增 8 个）；`dubbox-bridge-dubbo` 的 `DubboProviderDirectTest` 仍是环境问题（本机主机地址为 169.254.30.74，`HEAD` 上同样失败，与本轮无关）
- Go：`go test -count=1 ./...` → **ok**（含新增 4 个单测 + 23 conformance）
- TS：`node --test test/conformance.test.ts` 23/23、`test/sdk.test.ts` 8/8
- 规范夹具：`python3 spec/conformance/validate.py` → 21 用例 + 2 黄金帧 ALL PASS