# P9：三语言 SDK 差分测试与 wire fuzz（2026-12-25）

> 结论先行：固定种子 1000 例三语言差分 fuzz **0 差异**（`ok=645, error=355, diffs=0`）；过程中发现并修复 1 个真实边界缺陷（HTTP/2 头值控制字符/非 ASCII 一致性，Java `HttpClient` 与 TS `node:http2` 此前未与 Go `net/http` 一致拒绝）；高价值种子固化为 `cases.json` 新用例 `wire_ctrl_char_rejected`（22 用例 + 2 黄金帧）；CI 新增第 7 步 `differential fuzz (java/go/ts)`（第 6 步为 `p5-results/P5-RESULTS.md` §1–§7 的 wire fuzz，两套互补）。

## 1. 组件

| 文件 | 作用 |
|---|---|
| `spec/conformance/fuzz.py` | 固定种子生成随机用例，输出 `cases.json` / `cases.json.tsv`；覆盖合法回显、非法信封变异、服务端策略错误、>4 MiB、wire boundary（头顺序、边界 body、utf8 值、长值、CR/LF/NUL 控制字符、大写头、空 extra） |
| `spec/conformance/fuzz_diff.py` | 校验三语言输出是否符合预期且彼此一致，0 差异才退出 0 |
| `dubbox-transport-http/.../FuzzRunner.java` | Java runner，读 TSV、解析 header JSON 转义，输出 `{id, ok, body_sha256?, error_code?, grpc_code?}` |
| `sdks/go/fuzz_test.go` | Go runner，未设 `DUBBOX_FUZZ_CASES/DUBBOX_FUZZ_OUT` 时 Skip |
| `sdks/typescript/test/fuzz.test.ts` | TS runner，同上；结束时 `client.close()` 避免残留 session |
| `scripts/fuzz.sh` | 一键门禁：生成用例 → 启动 `ConformanceServer` → Java/Go/TS runner → `fuzz_diff.py`；cleanup 使用 `kill -9` |
| `scripts/ci.sh` | 第 7 步接入（第 6 步为 wire fuzz），PR 默认 50 例，nightly `DUBBOX_FUZZ_COUNT=1000` |

## 2. 发现并修复的真实边界缺陷

**症状**：1000 例首轮出现 `fz-0867`、`fz-0922` 等三方差异——Go `net/http` 拒绝头值 CR/LF，Java `HttpClient` 与 TS `node:http2` 未一致拒绝；进一步发现非 ASCII 头值三语言行为分叉（Go 拒绝、Java/TS 允许或规范化不同）。

**修复**（RFC 9113 §8.2.1 严格 ASCII 口径，仅允许 `0x09` 与 `0x20–0x7e`）：

| 语言 | 文件 | 改动 |
|---|---|---|
| Java | `HttpClientTransport.validateHeaderValues(Map)` | `send()` 前校验，拒绝 `\r`/`\n`/`\0`/非 ASCII/控制字符 |
| Go | `sdks/go/client.go` `validateHeaderValues` | `Unary` / `Stream` / `NewStreamContext` 统一调用 |
| TS | `sdks/typescript/src/index.ts` `checkHeaders` | `unary` / `stream` / `newStream` 统一调用，`/[^\x09\x20-\x7e]/` |

**回归固化**：
- `spec/conformance/cases.json` + `wire_ctrl_char_rejected`（`kind: client_reject`），`validate.py` 增加 `client_reject` 校验；
- `HeaderValidationTest`（Java 2）、`TestWireCtrlCharRejected`（Go）、`wire_ctrl_char_rejected`（TS conformance）、`sdk.test.ts` 头值校验（TS，改用本地 `http2.createServer()` 避免异步 `ECONNREFUSED`）；
- `FuzzRunner.java` 增加 `unescapeJson()` 解析 TSV 中的 `\n` 等转义；注释避免 `\uXXXX` 触发 Java 编译器 Unicode 转义。

## 3. 验证结果

| 门禁 | 结果 |
|---|---|
| 1000 例差分 fuzz | `fuzz diff: 1000 cases, ok=645, error=355, diffs=0` |
| `python3 spec/conformance/validate.py` | 22 用例 + 2 黄金帧，通过 22，`ALL PASS` |
| Java 全仓库 `mvn test` | **190 / 190**（合并两套 fuzz 与策略引擎测试后） |
| Go `go test -count=1 ./...` | 28 PASS + 1 SKIP（fuzz 未设环境变量） |
| TS `node --test test/*.test.ts` | 34 tests，33 pass，1 skipped（fuzz 未设环境变量） |
| `scripts/ci.sh --allow-skip` | **7/7 PASS**（含 wire fuzz 步骤 6 + 信封 fuzz 步骤 7） |

验收清单：1000 例 0 差异 ✔；至少修复 1 个真实边界缺陷并固化回归 ✔；CI 新增 fuzz 步骤 ✔。
