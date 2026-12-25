# @dubbox/ts-sdk

Dubbox/1 TypeScript SDK（P2 生态，零依赖）：仅用 Node 内建模块（`node:http2`）实现
HTTP/2 + mTLS 上的调用信封（spec/dubbox-1.md 0.3）。运行时要求 Node ≥ 22（类型剥离原生执行，
无需 tsc 编译步骤）。

## API

```ts
import { DubboxClient, DubboxError } from './src/index.ts'

const client = new DubboxClient({
  address: 'https://127.0.0.1:9446',
  ca:   fs.readFileSync('certs/ca.pem'),      // 服务端 CA（校验服务端证书）
  cert: fs.readFileSync('certs/client.pem'),  // mTLS 客户端证书（服务端 needClientAuth）
  key:  fs.readFileSync('certs/client.key'),
})

// 信封调用：自动补 dubbox-version / dubbox-deadline / dubbox-schema-hash（写方法可带幂等键）
const body = await client.call('dubbox.conformance.v1.Echo/Echo', payload, {
  schemaHash: '<descriptor sha-256 hex>',
  deadlineMs: Date.now() + 60_000,
  idempotencyKey: 'ord-8f3c2a', // 可选
})

// 流式调用（server-stream / bidi 客户端流）：多条消息帧一次写出，读回全部消息帧
const sr = await client.stream('dubbox.conformance.v1.Echo/StreamN', {
  'dubbox-version': '1', 'dubbox-deadline': '1799999999000', 'dubbox-schema-hash': schemaHash,
}, [payload])
sr.grpcCode     // 0
sr.messages     // Buffer[]（>= 3 条）
if (sr.grpcCode !== 0) errorFrom({ wireStatus: sr.wireStatus, headers: sr.headers, body: Buffer.alloc(0), grpcCode: sr.grpcCode })

// 全双工 / 客户端流（P3）：newStream 逐条 send，end 半关闭，recv 逐条读回，cancel 发 RST_STREAM(CANCEL)
const cs = client.newStream('dubbox.conformance.v1.Echo/ChatDuplex', {
  'dubbox-version': '1', 'dubbox-deadline': '1799999999000', 'dubbox-schema-hash': schemaHash,
})
cs.send(payload)
const echo = await cs.recv() // 未 end 即可收到回显
await cs.end()
cs.cancel()                  // 取消：发送 RST_STREAM(CANCEL)，服务端释放流资源

try {
  await client.call('dubbox.conformance.v1.Echo/Create', payload, { schemaHash, deadlineMs: 0 })
} catch (e) {
  if (e instanceof DubboxError) {
    e.code          // DUBBOX_* 语义 reason（spec §4.2）
    e.grpc          // 基础码语义名（invalid_argument / resource_exhausted / …）
    e.grpcCode      // gRPC 状态码（0–16，gRPC 生态兼容）
    e.httpStatus    // HTTP 形态状态码（§4.1；同一码 8 下按 reason 区分 413/429）
    e.retryable     // 是否可重试（配合 retryAfterMs 退避）
    e.fixHint       // 人/模型可读的下一步建议（grpc-message）
    e.details       // ErrorInfo metadata（expected_hash / limit_bytes / policy_id / …）
  }
}
client.close()
```

## 跨语言 conformance

`npm run conformance`（即 `run.sh`）：先构建 Java 内核（`mvn -pl dubbox-transport-http -am package`），
再由 node:test 自行拉起 `ConformanceServer`（mTLS + 静态策略）并读取共享夹具
`spec/conformance/cases.json`（Dubbox/1 0.3，22 用例 + 2 黄金帧）逐字段断言：

- **24 个用例全执行，0 N/A**（P2.7 流式支持后原 4 个 N/A 转绿；P3 新增 4 个；P9 新增 `wire_ctrl_char_rejected` 客户端拒绝用例）：黄金帧逐字节比对、unary 回显（读/写+幂等键重放）、
  6 个信封拒绝、`message_too_large`（5 MiB > 策略 4 MiB，覆盖服务端流级流控）、`rate_limited_per_principal`
  （真实令牌桶突发打满）、`error_policy_denied` / `error_budget_exhausted` / `error_grpc_code_passthrough`、
  `unknown_method` 附加用例（与 Java 侧对齐），以及 `server_stream_ok`（`stream()` 读回 ≥3 帧）、
  `bidi_chat_ok`（3 帧逐条回显）、`budget_calls_exhausted`（`Echo/BudgetCalls` calls=3 前 3 次成功第 4 次起拒绝）、
  `legacy_no_envelope`（bridge 端点无信封可通，原生端点仍拒绝）、`client_stream_ok`（`newStream` 多条发送 + `end`
  后聚合回 `count=N;bytes=M`）、`full_duplex_ok`（逐条回显）、`cancel_stream_ok`（`cancel` 后经
  `Echo/StreamStats` 观测 `active` 归零 ≤ `release_ms` 100）、`deadline_stream_ok`（`grpc-timeout: 200m` 到期回
  gRPC 4 / `DUBBOX_DEADLINE_EXPIRED`）。

断言口径（服务端与夹具的两处表示差异，均为「夹具字段存在且相等，允许服务端多带」）：

1. trailers-only 错误的 H2 `:status` 恒为 200（gRPC 惯例）；夹具的 `http_status` 由 SDK 映射层核验
   （`DUBBOX_MESSAGE_TOO_LARGE` → 413 覆盖通用 8→429，与 Java `HttpClientTransport.httpStatusFor` 同口径）。
2. `details.method` 服务端用 spec §2 规范形（无前导 `/`），夹具用 path 形，比较时归一化。

## 三语言 conformance 进度（P2 退出条件）

| 语言 | 状态 | 落点 |
|---|---|---|
| Java | ✅（全仓库 190/190；`ConformanceTest` 11 用例 + P1.3 限额 3 用例） | `dubbox-transport-http/src/test/.../ConformanceTest.java` |
| TypeScript | ✅（本目录，24 用例，读共享夹具；共 33 pass + 1 skipped fuzz） | `sdks/typescript/test/conformance.test.ts` |
| Go | ✅（24 用例，读同一夹具；`go test` 28 PASS + 1 SKIP fuzz，跨主机模式实测） | `sdks/go/conformance_test.go` |

**P9 差分 fuzz**：`scripts/fuzz.sh` 固定种子跑 Java/Go/TS 三语言 1000 例随机用例，0 差异（详见 `p9-results/P9-RESULTS.md`）；`spec/conformance/wire_fuzz.py` wire fuzz 1000 例 0 差异（详见 `p5-results/P5-RESULTS.md` §1–§7）；`scripts/ci.sh` 步骤 7/8 双门禁（PR 默认 50 例）。
