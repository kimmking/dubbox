# dubbox Go SDK

Dubbox/1 Go SDK（P2 生态，零第三方依赖）：仅用标准库（`crypto/tls` + `net/http` 的 HTTP/2
多路复用）实现 mTLS 上的调用信封（spec/dubbox-1.md 0.3）。`go.mod` 仅 2 行，`go build`
不拉取任何模块；要求 Go ≥ 1.25。

## API

```go
package main

import (
	"fmt"

	dubbox "dubbox.local/sdks/go"
)

func main() {
	c, err := dubbox.NewClient(dubbox.ClientOptions{
		Address: "https://127.0.0.1:9446",
		CAFile:  "certs/ca.pem",     // 服务端 CA（校验服务端证书）
		CertFile: "certs/client.pem", // mTLS 客户端证书（服务端 needClientAuth）
		KeyFile:  "certs/client.key",
	})
	if err != nil {
		panic(err)
	}

	// 信封调用：自动补 dubbox-version / dubbox-deadline / dubbox-schema-hash（写方法可带幂等键）
	body, err := c.Call("dubbox.conformance.v1.Echo/Echo", payload, dubbox.CallOptions{
		SchemaHash:     "<descriptor sha-256 hex>",
		DeadlineMs:     time.Now().Add(60 * time.Second).UnixMilli(),
		IdempotencyKey: "ord-8f3c2a", // 可选（写方法建议携带）
	})

	// 错误模型：两层 = DUBBOX_* 语义 reason + gRPC 基础码（spec §4.1/§4.2）
	var de *dubbox.DubboxError
	if errors.As(err, &de) {
		fmt.Println(de.Code)        // DUBBOX_* 语义 reason（DUBBOX_RATE_LIMITED / …）
		fmt.Println(de.Grpc)        // 基础码语义名（resource_exhausted / …）
		fmt.Println(de.GrpcCode)    // gRPC 状态码（0–16，gRPC 生态兼容）
		fmt.Println(de.HttpStatus)  // HTTP 形态状态码（同一码 8 下按 reason 区分 413/429）
		fmt.Println(de.Retryable)   // 是否可重试（配合 RetryAfterMs 退避）
		fmt.Println(de.FixHint)     // 人/模型可读的下一步建议（grpc-message）
		fmt.Println(de.Details)     // ErrorInfo metadata（limit_qps / retry_after_ms / …）
	}

	// 需要原始响应头时走 Unary（Call 即 Unary + 信封组装 + 非 0 grpc-status 报错）
	res, _ := c.Unary("dubbox.conformance.v1.Echo/Echo", nil, payload)
	fmt.Println(res.GrpcCode, res.Headers["content-type"])

	// 流式调用（server-stream / bidi 客户端流）：多条消息帧一次写出，读回全部消息帧
	sr, _ := c.Stream("dubbox.conformance.v1.Echo/StreamN", map[string]string{
		"dubbox-version": "1", "dubbox-deadline": "1799999999000", "dubbox-schema-hash": hash,
	}, [][]byte{payload})
	fmt.Println(sr.GrpcCode, len(sr.Messages)) // 0 3
	if sr.GrpcCode != 0 {
		fmt.Println(dubbox.ErrorFrom(&dubbox.UnaryResult{Headers: sr.Headers, GrpcCode: sr.GrpcCode}).Code)
	}

	// 全双工 / 客户端流（P3）：逐条 Send，CloseSend 半关闭，Recv 逐条读回，Cancel 发 RST_STREAM(CANCEL)
	cs, _ := c.NewStream("dubbox.conformance.v1.Echo/ChatDuplex", map[string]string{
		"dubbox-version": "1", "dubbox-deadline": "1799999999000", "dubbox-schema-hash": hash,
	})
	_ = cs.Send(payload)
	msg, err := cs.Recv() // 无需 CloseSend 即可收到服务端回显（full-duplex）
	_ = cs.CloseSend()
	_ = cs.Close()
	_ = cs.Cancel() // 取消：发送 RST_STREAM(CANCEL)，服务端释放流资源
	_ = msg
	_ = err
}
```

三证书全缺省时退化为明文 HTTP（本地开发）；`Timeout` 默认 10 s。
错误文案口径与 Java 内核一致：`DubboxError.Error()` = `"<code>: <fix_hint>"`，
`details` 只断言夹具声明的字段存在且相等（允许服务端多带）。

## 跨语言 conformance

```
go test ./...          # TestMain 自行拉起仓库根的 Java ConformanceServer（需先 mvn package）
go vet ./...
```

读取共享夹具 `spec/conformance/cases.json`（Dubbox/1 0.3，22 用例 + 2 黄金帧）对 Java 内核
`ConformanceServer`（mTLS + 静态策略）逐字段断言，口径与 TypeScript SDK 一致：

- **15 个用例可执行**：黄金帧逐字节比对（68 字节消息的 unary gRPC 帧）、unary 回显
  （读 / 写 + 幂等键重放）、6 个信封拒绝（缺 deadline / 过期 deadline / 未知 `dubbox-*` 头 /
  客户端伪造 principal / schema 哈希漂移 / 写方法缺幂等键）、`message_too_large`
  （5 MiB > 策略 4 MiB）、`rate_limited_per_principal`（真实令牌桶突发打满）、
  `error_policy_denied` / `error_budget_exhausted` / `error_grpc_code_passthrough`、
  `unknown_method` 附加用例（与 Java 侧对齐）。
- **24 个用例全执行，0 Skip**（P2.7 流式支持后原 4 个 Skip 转绿；P3 新增 4 个；P9 新增 `wire_ctrl_char_rejected`）：`server_stream_ok`
  （`Stream` 读回 ≥3 帧）、`bidi_chat_ok`（3 帧逐条回显）、`budget_calls_exhausted`
  （`Echo/BudgetCalls` calls=3 前 3 次成功第 4 次起稳定拒绝）、`legacy_no_envelope`
  （bridge 端点无信封可通，原生端点仍拒绝）、`client_stream_ok`（`ClientStream` 多条发送 + `CloseSend`
  后聚合回 `count=N;bytes=M`）、`full_duplex_ok`（逐条回显，未半关闭即收）、`cancel_stream_ok`
  （`Cancel` 后经 `Echo/StreamStats` 观测 `active` 归零 ≤ `release_ms` 100）、`deadline_stream_ok`
  （`grpc-timeout: 200m` 到期回 gRPC 4 / `DUBBOX_DEADLINE_EXPIRED`）。

断言口径（与 TS 侧相同）：

1. trailers-only 错误的 H2 `:status` 恒为 200（gRPC 惯例）；夹具的 `http_status` 由 SDK
   映射层核验（`DUBBOX_MESSAGE_TOO_LARGE` → 413 覆盖通用 8→429）。
2. `details.method` 服务端用 spec §2 规范形（无前导 `/`），夹具用 path 形，比较时归一化。

**跨主机模式**：不本地拉起服务端、指向外部 `ConformanceServer`：

```
DUBBOX_CONFORMANCE_TARGET=https://host:9446 \
DUBBOX_CONFORMANCE_CERTS=/path/to/certs   # 需 ca.pem / client.pem / client.key
go test -count=1 ./...
```

## 测试分两层

| 层 | 文件 | 说明 |
|---|---|---|
| 纯单元 | `client_test.go` / `stub_test.go` | 错误映射（含 §4.2 语义码 413 覆盖）、信封头组装（`httptest` echo stub 捕获发出的头，不测 TLS/HTTP2）、映射表 0–16 完整性、黄金帧字节等价 |
| 网络层 conformance | `conformance_test.go` | 打真实 Java `ConformanceServer`（mTLS + 独立 bridge 端口），24 用例 0 Skip |

## 三语言 conformance 进度（P2 退出条件）

| 语言 | 状态 | 落点 |
|---|---|---|
| Java | ✅（全仓库 190/190；`ConformanceTest` 11 用例 + P1.3 限额 3 用例） | `dubbox-transport-http/src/test/.../ConformanceTest.java` |
| TypeScript | ✅（24 用例，读共享夹具；共 33 pass + 1 skipped fuzz） | `sdks/typescript/test/conformance.test.ts` |
| Go | ✅（24 用例，读共享夹具；`go test` 28 PASS + 1 SKIP fuzz；跨主机模式实测） | 本目录 `conformance_test.go` |

**P9 差分 fuzz**：`scripts/fuzz.sh` 固定种子跑 Java/Go/TS 三语言 1000 例随机用例，0 差异（详见 `p9-results/P9-RESULTS.md`）；`spec/conformance/wire_fuzz.py` wire fuzz 1000 例 0 差异（详见 `p5-results/P5-RESULTS.md` §1–§7）；CI 步骤 6/7 双门禁。
