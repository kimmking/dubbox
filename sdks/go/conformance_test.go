package dubbox

// Dubbox/1 跨语言 conformance（Go 侧，P2「三语言 conformance 全绿」）：
// 读取共享夹具 spec/conformance/cases.json，对 Java 内核 ConformanceServer（mTLS）逐字段断言。
// 口径与 TS 侧一致（见 sdks/typescript/test/conformance.test.ts 头注释）：
//   - trailers-only 错误的 H2 :status 恒 200；http_status 由 SDK 映射层核验（413 语义覆盖）；
//   - grpc-message 即 fix_hint；
//   - details 断言「夹具字段存在且相等」，method 归一化去前导 /；
//   - 4 个夹具用例如实声明 Skip（不静默丢弃）。
//
// 环境变量 DUBBOX_CONFORMANCE_TARGET=https://host:port 指向外部 ConformanceServer 时
// 不再本地拉起（跨主机集成验证用）；证书从环境变量指向的目录取，默认仓库 certs/。

import (
	"bytes"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"
)

const conformanceHash = "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc"

// golden 消息：68 字节（field1 seq=1 + field2 64 字节 payload），echo 逐字节回显
var msg = append([]byte{0x08, 0x01, 0x12, 0x40}, make([]byte, 64)...)

func init() {
	for i := range msg[4:] {
		msg[4+i] = 0x78
	}
}

type fixture struct {
	Cases []struct {
		ID      string `json:"id"`
		Kind    string `json:"kind"`
		Request struct {
			Path     string            `json:"path"`
			Endpoint string            `json:"endpoint"`
			Headers  map[string]string `json:"headers"`
		} `json:"request"`
		ExpectedError map[string]any    `json:"expected_error"`
		Expect        map[string]any    `json:"expect"`
	} `json:"cases"`
	Golden struct {
		MessageHex string `json:"message_hex"`
	} `json:"golden"`
}

func loadFixture(t *testing.T) *fixture {
	t.Helper()
	here, _ := os.Getwd() // sdks/go
	path := filepath.Join(here, "..", "..", "spec", "conformance", "cases.json")
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read fixture: %v", err)
	}
	f := &fixture{}
	if err := json.Unmarshal(raw, f); err != nil {
		t.Fatalf("parse fixture: %v", err)
	}
	return f
}

func (f *fixture) caseByID(id string) (int, bool) {
	for i := range f.Cases {
		if f.Cases[i].ID == id {
			return i, true
		}
	}
	return -1, false
}

var (
	testClient       *Client
	testBridgeClient *Client // 迁移桥端点（独立端口，无信封可通）
	testFix          *fixture
)

func TestMain(m *testing.M) {
	// 兼容 go test 的包级初始化；真正的启动在 startServer
	os.Exit(m.Run())
}

func startServer(t *testing.T) *Client {
	t.Helper()
	testFix = loadFixture(t)
	if target := os.Getenv("DUBBOX_CONFORMANCE_TARGET"); target != "" {
		certs := envOr("DUBBOX_CONFORMANCE_CERTS", defaultCertsDir())
		c := mustClient(t, target, certs)
		if bt := os.Getenv("DUBBOX_CONFORMANCE_BRIDGE_TARGET"); bt != "" {
			testBridgeClient = makeClient(t, bt, certs)
		}
		return c
	}
	repo, _ := filepath.Abs(filepath.Join("..", ".."))
	certs := filepath.Join(repo, "dubbox-transport-http", "certs")
	cp := []string{
		filepath.Join(repo, "dubbox-transport-http", "target", "classes"),
		filepath.Join(repo, "dubbox-core", "target", "classes"),
		filepath.Join(repo, "dubbox-codec-proto", "target", "classes"),
	}
	java := os.Getenv("JAVA_HOME")
	if java != "" {
		java = filepath.Join(java, "bin", "java")
	} else {
		java = "java"
	}
	port, err := freePort()
	if err != nil {
		t.Fatal(err)
	}
	bridgePort, err := freePort()
	if err != nil {
		t.Fatal(err)
	}
	cmd := exec.Command(java, "-cp", strings.Join(cp, string(os.PathListSeparator)),
		"dev.dubbox.transport.ConformanceServer",
		fmt.Sprint(port),
		filepath.Join(certs, "server.pem"), filepath.Join(certs, "server.key"), filepath.Join(certs, "ca.pem"),
		fmt.Sprint(bridgePort))
	cmd.Dir, _ = filepath.Abs(repo)
	cmd.Stderr = os.Stderr
	if err := cmd.Start(); err != nil {
		t.Fatalf("spawn ConformanceServer: %v", err)
	}
	t.Cleanup(func() { _ = cmd.Process.Kill(); _, _ = cmd.Process.Wait() })
	addr := fmt.Sprintf("127.0.0.1:%d", port)
	bridgeAddr := fmt.Sprintf("127.0.0.1:%d", bridgePort)
	if !waitTCP(addr, 15*time.Second) {
		t.Fatal("ConformanceServer not listening in 15s")
	}
	if !waitTCP(bridgeAddr, 15*time.Second) {
		t.Fatal("ConformanceServer bridge port not listening in 15s")
	}
	c := mustClient(t, "https://"+addr, certs)
	testBridgeClient = makeClient(t, "https://"+bridgeAddr, certs)
	return c
}

func defaultCertsDir() string {
	abs, _ := filepath.Abs(filepath.Join("..", "..", "dubbox-transport-http", "certs"))
	return abs
}

func envOr(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

func makeClient(t *testing.T, addr, certsDir string) *Client {
	t.Helper()
	c, err := NewClient(ClientOptions{
		Address:  addr,
		CAFile:   filepath.Join(certsDir, "ca.pem"),
		CertFile: filepath.Join(certsDir, "client.pem"),
		KeyFile:  filepath.Join(certsDir, "client.key"),
	})
	if err != nil {
		t.Fatalf("client: %v", err)
	}
	return c
}

func mustClient(t *testing.T, addr, certsDir string) *Client {
	t.Helper()
	c := makeClient(t, addr, certsDir)
	testClient = c
	return c
}

func freePort() (int, error) {
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	defer l.Close()
	return l.Addr().(*net.TCPAddr).Port, nil
}

func waitTCP(addr string, within time.Duration) bool {
	deadline := time.Now().Add(within)
	for time.Now().Before(deadline) {
		c, err := net.DialTimeout("tcp", addr, time.Second)
		if err == nil {
			_ = c.Close()
			return true
		}
		time.Sleep(50 * time.Millisecond)
	}
	return false
}

// sendCase 按夹具 id 发原始 unary（headers 逐字来自夹具）；reject 夹具无 path，按 method_kind 落到 Echo/Create。
func sendCase(t *testing.T, id string, o pathBody) *UnaryResult {
	t.Helper()
	i, ok := testFix.caseByID(id)
	if !ok {
		t.Fatalf("case %s not in fixture", id)
	}
	c := testFix.Cases[i]
	p := o.path
	if p == "" {
		p = c.Request.Path
	}
	if p == "" {
		p = c.Request.Endpoint
	}
	if p == "" {
		if c.Request.Headers["x-dubbox-method-kind"] == "write" {
			p = "/dubbox.conformance.v1.Echo/Create"
		} else {
			p = "/dubbox.conformance.v1.Echo/Echo"
		}
	}
	body := o.body
	if body == nil {
		body = msg
	}
	r, err := testClient.Unary(p, c.Request.Headers, body)
	if err != nil {
		t.Fatalf("%s: %v", id, err)
	}
	return r
}

type pathBody struct {
	path string
	body []byte
}

func str(m map[string]any, k string) string {
	v, _ := m[k].(string)
	return v
}

func num(m map[string]any, k string) int {
	switch v := m[k].(type) {
	case float64:
		return int(v)
	case string:
		return atoiOrZero(v)
	}
	return 0
}

// assertWireError：夹具 expected_error ↔ SDK ErrorFrom() 解析结果逐字段断言。
func assertWireError(t *testing.T, exp map[string]any, r *UnaryResult) {
	t.Helper()
	err := ErrorFrom(r)
	if r.WireStatus != 200 {
		t.Fatalf("trailers-only 错误的 H2 :status 恒为 200, got %d", r.WireStatus)
	}
	if err.Code != str(exp, "code") || r.Headers["dubbox-error-code"] != str(exp, "code") {
		t.Fatalf("code: got %q / wire %q want %q", err.Code, r.Headers["dubbox-error-code"], str(exp, "code"))
	}
	if r.GrpcCode != num(exp, "grpc_code") {
		t.Fatalf("grpc_code: got %d want %v", r.GrpcCode, exp["grpc_code"])
	}
	if g := str(exp, "grpc"); g != "" && err.Grpc != g {
		t.Fatalf("grpc name: got %q want %q", err.Grpc, g)
	}
	if hs := num(exp, "http_status"); hs != 0 && err.HttpStatus != hs {
		t.Fatalf("http_status: got %d want %d", err.HttpStatus, hs)
	}
	wantRetry, _ := exp["retryable"].(bool)
	if err.Retryable != wantRetry || r.Headers["dubbox-error-retryable"] != fmt.Sprint(wantRetry) {
		t.Fatalf("retryable: got %v / wire %q want %v", err.Retryable, r.Headers["dubbox-error-retryable"], wantRetry)
	}
	if err.RetryAfterMs != int64(num(exp, "retry_after_ms")) {
		t.Fatalf("retry_after_ms: got %d want %v", err.RetryAfterMs, exp["retry_after_ms"])
	}
	if err.FixHint != str(exp, "fix_hint") {
		t.Fatalf("fix_hint (grpc-message): got %q want %q", err.FixHint, str(exp, "fix_hint"))
	}
	details, _ := exp["details"].(map[string]any)
	for k, v := range details {
		actual, ok := err.Details[k]
		if !ok {
			t.Fatalf("missing detail %s", k)
		}
		if normDetail(k, actual) != normDetail(k, fmt.Sprint(v)) {
			t.Fatalf("detail %s: got %q want %v", k, actual, v)
		}
	}
}

func normDetail(k, v string) string {
	if k == "method" && strings.HasPrefix(v, "/") {
		return v[1:]
	}
	return v
}

func TestGoldenFrameByteEquality(t *testing.T) {
	f := loadFixture(t)
	frame := append([]byte{0, 0, 0, 0, byte(len(msg))}, msg...)
	if got := hex.EncodeToString(msg); got != f.Golden.MessageHex {
		t.Fatalf("golden message mismatch: got %s", got)
	}
	for _, name := range []string{"unary-request-frame.hex", "unary-response-frame.hex"} {
		raw, err := os.ReadFile(filepath.Join("..", "..", "spec", "conformance", "golden", name))
		if err != nil {
			t.Fatal(err)
		}
		if strings.TrimSpace(string(raw)) != hex.EncodeToString(frame) {
			t.Fatalf("%s mismatch", name)
		}
	}
}

func TestUnaryGetOK(t *testing.T) {
	c := startServer(t)
	_ = c
	r := sendCase(t, "unary_get_ok", pathBody{})
	if r.WireStatus != 200 || r.GrpcCode != 0 || string(r.Body) != string(msg) {
		t.Fatalf("echo mismatch: status=%d grpc=%d len=%d", r.WireStatus, r.GrpcCode, len(r.Body))
	}
	if _, ok := r.Headers["grpc-status"]; ok {
		t.Fatal("成功响应不带 grpc-status")
	}
}

func TestUnaryCreateIdempotentReplay(t *testing.T) {
	_ = startServer(t)
	r1 := sendCase(t, "unary_create_idempotent", pathBody{})
	r2 := sendCase(t, "unary_create_idempotent", pathBody{})
	if r1.GrpcCode != 0 || string(r1.Body) != string(msg) || string(r2.Body) != string(r1.Body) {
		t.Fatal("idempotent replay must return same object")
	}
}

func TestEnvelopeRejects(t *testing.T) {
	_ = startServer(t)
	for _, id := range []string{
		"missing_deadline", "expired_deadline", "unknown_dubbox_header",
		"client_supplied_principal", "schema_hash_mismatch", "write_missing_idempotency_key",
	} {
		t.Run(id, func(t *testing.T) {
			i, _ := testFix.caseByID(id)
			assertWireError(t, testFix.Cases[i].ExpectedError, sendCase(t, id, pathBody{}))
		})
	}
}

func TestMessageTooLarge(t *testing.T) {
	_ = startServer(t)
	big := make([]byte, 5242880)
	for i := range big {
		big[i] = 0x61
	}
	i, _ := testFix.caseByID("message_too_large")
	assertWireError(t, testFix.Cases[i].ExpectedError,
		sendCase(t, "message_too_large", pathBody{path: "/dubbox.conformance.v1.Echo/TooLarge", body: big}))
}

func TestRateLimitedPerPrincipal(t *testing.T) {
	_ = startServer(t)
	i, _ := testFix.caseByID("rate_limited_per_principal")
	var last *UnaryResult
	for n := 0; n < 300; n++ {
		last = sendCase(t, "rate_limited_per_principal", pathBody{path: "/dubbox.conformance.v1.Echo/RateLimit"})
		if last.GrpcCode != 0 {
			break
		}
	}
	if last == nil || last.GrpcCode == 0 {
		t.Fatal("300 次突发内必须触发限流")
	}
	// GA-03（0.6）：顶层头与 details.retry_after_ms 同值且落在 1..ceil(1000/limit_qps)=1..20
	header := last.Headers["dubbox-error-retry-after-ms"]
	detail := last.Headers["dubbox-error-details-retry_after_ms"]
	if header == "" || detail == "" || header != detail {
		t.Fatalf("retry_after_ms header=%q details=%q want equal", header, detail)
	}
	n, err := strconv.Atoi(header)
	if err != nil || n < 1 || n > 20 {
		t.Fatalf("retry_after_ms=%q want 1..20 (GA-03)", header)
	}
	// 其余字段逐项断言；两个 retry_after_ms 以本次观测值（相等且在容差内）对齐夹具
	exp := map[string]any{}
	for k, v := range testFix.Cases[i].ExpectedError {
		exp[k] = v
	}
	det := map[string]any{}
	if raw, ok := exp["details"].(map[string]any); ok {
		for k, v := range raw {
			det[k] = v
		}
	}
	det["retry_after_ms"] = header
	exp["details"] = det
	exp["retry_after_ms"] = float64(n)
	assertWireError(t, exp, last)
}

func TestServerSideErrors(t *testing.T) {
	_ = startServer(t)
	for _, tc := range []struct {
		id   string
		path string
	}{
		{"error_policy_denied", "/dubbox.conformance.v1.Echo/Deny"},
		{"error_budget_exhausted", "/dubbox.conformance.v1.Echo/Budget"},
		{"error_grpc_code_passthrough", "/dubbox.conformance.v1.Echo/Passthrough"},
	} {
		t.Run(tc.id, func(t *testing.T) {
			i, _ := testFix.caseByID(tc.id)
			assertWireError(t, testFix.Cases[i].ExpectedError, sendCase(t, tc.id, pathBody{path: tc.path}))
		})
	}
}

func TestUnknownMethod(t *testing.T) {
	_ = startServer(t)
	r, err := testClient.Unary("/dubbox.conformance.v1.Echo/Nope", map[string]string{
		"dubbox-version": "1", "dubbox-deadline": "1799999999000", "dubbox-schema-hash": conformanceHash,
	}, msg)
	if err != nil {
		t.Fatal(err)
	}
	if r.Headers["dubbox-error-code"] != "DUBBOX_UNKNOWN_METHOD" || r.GrpcCode != 5 {
		t.Fatalf("unknown method: %v grpc=%d", r.Headers["dubbox-error-code"], r.GrpcCode)
	}
}

// —— 流式 / 预算重复 / 迁移桥（P2 流式支持，4 个原 Skip 用例转绿）——

func TestServerStreamOK(t *testing.T) {
	_ = startServer(t)
	i, _ := testFix.caseByID("server_stream_ok")
	c := testFix.Cases[i]
	r, err := testClient.Stream(c.Request.Path, c.Request.Headers, [][]byte{msg})
	if err != nil {
		t.Fatal(err)
	}
	if r.WireStatus != 200 || r.GrpcCode != 0 {
		t.Fatalf("server stream: status=%d grpc=%d", r.WireStatus, r.GrpcCode)
	}
	minMsgs := num(c.Expect, "min_messages")
	if len(r.Messages) < minMsgs {
		t.Fatalf("messages=%d want >= %d", len(r.Messages), minMsgs)
	}
	for _, m := range r.Messages {
		if !bytes.Equal(m, msg) {
			t.Fatalf("stream echo mismatch: len=%d", len(m))
		}
	}
}

func TestBidiChatOK(t *testing.T) {
	_ = startServer(t)
	i, _ := testFix.caseByID("bidi_chat_ok")
	c := testFix.Cases[i]
	a := msg
	b := []byte{1, 2, 3, 4}
	d := []byte{9, 8, 7}
	r, err := testClient.Stream(c.Request.Path, c.Request.Headers, [][]byte{a, b, d})
	if err != nil {
		t.Fatal(err)
	}
	if r.WireStatus != 200 || r.GrpcCode != 0 {
		t.Fatalf("bidi chat: status=%d grpc=%d", r.WireStatus, r.GrpcCode)
	}
	if len(r.Messages) != 3 {
		t.Fatalf("messages=%d want 3", len(r.Messages))
	}
	for n, want := range [][]byte{a, b, d} {
		if !bytes.Equal(r.Messages[n], want) {
			t.Fatalf("frame %d mismatch", n)
		}
	}
}

func TestBudgetCallsExhaustedRepeat(t *testing.T) {
	_ = startServer(t)
	i, _ := testFix.caseByID("budget_calls_exhausted")
	c := testFix.Cases[i]
	repeat, _ := c.ExpectedError["repeat"].(map[string]any)
	succ := num(repeat, "successes_before")
	if succ <= 0 {
		succ = 3
	}
	for n := 1; n <= succ; n++ {
		r := sendCase(t, "budget_calls_exhausted", pathBody{path: "/dubbox.conformance.v1.Echo/BudgetCalls"})
		if r.GrpcCode != 0 || !bytes.Equal(r.Body, msg) {
			t.Fatalf("call %d should succeed: grpc=%d", n, r.GrpcCode)
		}
	}
	for n := succ + 1; n <= succ+5; n++ {
		r := sendCase(t, "budget_calls_exhausted", pathBody{path: "/dubbox.conformance.v1.Echo/BudgetCalls"})
		assertWireError(t, c.ExpectedError, r)
	}
}

func TestLegacyNoEnvelope(t *testing.T) {
	_ = startServer(t)
	i, _ := testFix.caseByID("legacy_no_envelope")
	c := testFix.Cases[i]
	if testBridgeClient == nil {
		t.Skip("bridge 端点未启动（外部目标模式需设置 DUBBOX_CONFORMANCE_BRIDGE_TARGET）")
	}
	r, err := testBridgeClient.Unary(c.Request.Path, c.Request.Headers, msg)
	if err != nil {
		t.Fatal(err)
	}
	if r.WireStatus != 200 || r.GrpcCode != 0 || !bytes.Equal(r.Body, msg) {
		t.Fatalf("bridge no-envelope call: status=%d grpc=%d len=%d", r.WireStatus, r.GrpcCode, len(r.Body))
	}
	// 原生端点必须拒绝无信封调用（spec §7.3：两种行为按端点能力声明）
	native, err := testClient.Unary(c.Request.Path, c.Request.Headers, msg)
	if err != nil {
		t.Fatal(err)
	}
	if native.GrpcCode == 0 || native.Headers["dubbox-error-code"] == "" {
		t.Fatalf("native endpoint must reject no-envelope call: grpc=%d", native.GrpcCode)
	}
}

// —— P3-3 全双工 / 客户端流 / 取消 / deadline（cases.json 4 个新用例）——

type streamStat struct {
	active    int64
	cancelled int64
}

// streamStats 查询服务端流资源计数（Echo/StreamStats）：取消/deadline 后可观测 active 回落。
func streamStats(t *testing.T) streamStat {
	t.Helper()
	r, err := testClient.Unary("/dubbox.conformance.v1.Echo/StreamStats", map[string]string{
		"dubbox-version":     "1",
		"dubbox-deadline":    fmt.Sprintf("%d", time.Now().Add(5*time.Second).UnixMilli()),
		"dubbox-schema-hash": conformanceHash,
	}, nil)
	if err != nil {
		t.Fatalf("stats: %v", err)
	}
	var st streamStat
	if _, err := fmt.Sscanf(string(r.Body), "active=%d;cancelled=%d", &st.active, &st.cancelled); err != nil {
		t.Fatalf("stats parse %q: %v", r.Body, err)
	}
	return st
}

func waitActiveZero(t *testing.T, timeout time.Duration) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for {
		if st := streamStats(t); st.active == 0 {
			return
		}
		if time.Now().After(deadline) {
			t.Fatalf("active streams not released within %v", timeout)
		}
		time.Sleep(5 * time.Millisecond)
	}
}

func TestClientStreamOK(t *testing.T) {
	_ = startServer(t)
	i, _ := testFix.caseByID("client_stream_ok")
	c := testFix.Cases[i]
	s, err := testClient.NewStream(c.Request.Path, c.Request.Headers)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	msgs := [][]byte{msg, []byte{1, 2, 3}, []byte{4, 5}}
	total := 0
	for _, m := range msgs {
		if err := s.Send(m); err != nil {
			t.Fatal(err)
		}
		total += len(m)
	}
	if err := s.CloseSend(); err != nil {
		t.Fatal(err)
	}
	got, err := s.Recv()
	if err != nil {
		t.Fatalf("recv: %v", err)
	}
	want := fmt.Sprintf("count=3;bytes=%d", total)
	if string(got) != want {
		t.Fatalf("aggregate = %q want %q", got, want)
	}
	minMsgs := num(c.Expect, "min_messages")
	if minMsgs < 1 {
		minMsgs = 1
	}
	if minMsgs > 1 {
		t.Fatalf("unexpected min_messages=%d", minMsgs)
	}
	if _, err := s.Recv(); err != io.EOF {
		t.Fatalf("want EOF, got %v", err)
	}
	if s.GrpcCode() != 0 {
		t.Fatalf("grpc=%d want 0", s.GrpcCode())
	}
	hs, err := s.ResponseHeaders()
	if err != nil {
		t.Fatal(err)
	}
	if hs["grpc-status"] != "0" {
		t.Fatalf("grpc-status header = %q", hs["grpc-status"])
	}
	waitActiveZero(t, time.Second)
}

func TestFullDuplexOK(t *testing.T) {
	_ = startServer(t)
	i, _ := testFix.caseByID("full_duplex_ok")
	c := testFix.Cases[i]
	s, err := testClient.NewStream(c.Request.Path, c.Request.Headers)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	hs, err := s.ResponseHeaders()
	if err != nil {
		t.Fatal(err)
	}
	if hs[":status"] != "200" {
		t.Fatalf(":status = %q", hs[":status"])
	}
	a := msg
	b := []byte{1, 2, 3}
	if err := s.Send(a); err != nil {
		t.Fatal(err)
	}
	// 关键：客户端尚未 CloseSend，服务端就应回显第一条（全双工增量交错）
	got1, err := s.Recv()
	if err != nil {
		t.Fatalf("recv before half-close: %v", err)
	}
	if !bytes.Equal(got1, a) {
		t.Fatalf("echo 1 mismatch: len=%d", len(got1))
	}
	if err := s.Send(b); err != nil {
		t.Fatal(err)
	}
	got2, err := s.Recv()
	if err != nil {
		t.Fatalf("recv 2: %v", err)
	}
	if !bytes.Equal(got2, b) {
		t.Fatalf("echo 2 mismatch: %v", got2)
	}
	if err := s.CloseSend(); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Recv(); err != io.EOF {
		t.Fatalf("want EOF after half-close, got %v", err)
	}
	if s.GrpcCode() != 0 {
		t.Fatalf("grpc=%d want 0", s.GrpcCode())
	}
	waitActiveZero(t, time.Second)
}

func TestCancelStreamOK(t *testing.T) {
	_ = startServer(t)
	i, _ := testFix.caseByID("cancel_stream_ok")
	c := testFix.Cases[i]
	before := streamStats(t)
	s, err := testClient.NewStream(c.Request.Path, c.Request.Headers)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	if _, err := s.ResponseHeaders(); err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(2 * time.Second)
	for streamStats(t).active == 0 {
		if time.Now().After(deadline) {
			t.Fatal("stream never became active")
		}
		time.Sleep(5 * time.Millisecond)
	}
	releaseMs := num(c.Expect, "release_ms")
	if releaseMs <= 0 {
		releaseMs = 100
	}
	t0 := time.Now()
	s.Cancel()
	deadline = time.Now().Add(2 * time.Second)
	for {
		st := streamStats(t)
		if st.active == 0 && st.cancelled > before.cancelled {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("stream not released after cancel: %+v", st)
		}
		time.Sleep(5 * time.Millisecond)
	}
	elapsed := time.Since(t0)
	if elapsed > time.Duration(releaseMs)*time.Millisecond {
		t.Fatalf("cancel release took %v > %dms", elapsed, releaseMs)
	}
	t.Logf("cancel release observed in %v", elapsed)
}

func TestDeadlineStreamOK(t *testing.T) {
	_ = startServer(t)
	i, _ := testFix.caseByID("deadline_stream_ok")
	c := testFix.Cases[i]
	h := map[string]string{}
	for k, v := range c.Request.Headers {
		h[k] = v
	}
	timeoutMs := num(c.Expect, "timeout_ms")
	if timeoutMs <= 0 {
		timeoutMs = 200
	}
	h["grpc-timeout"] = fmt.Sprintf("%dm", timeoutMs)
	t0 := time.Now()
	r, err := testClient.Stream(c.Request.Path, h, [][]byte{msg})
	if err != nil {
		t.Fatal(err)
	}
	elapsed := time.Since(t0)
	if r.GrpcCode != 4 {
		t.Fatalf("grpc=%d want 4 (deadline_exceeded)", r.GrpcCode)
	}
	if r.Headers["dubbox-error-code"] != "DUBBOX_DEADLINE_EXPIRED" {
		t.Fatalf("dubbox-error-code = %q", r.Headers["dubbox-error-code"])
	}
	if elapsed > 1500*time.Millisecond {
		t.Fatalf("deadline not enforced in time: %v", elapsed)
	}
	waitActiveZero(t, 500*time.Millisecond)
}

// P5 fuzz 高价值种子固化：cases.json wire_ctrl_char_rejected（fz-0867）
func TestWireCtrlCharRejected(t *testing.T) {
	client := startServer(t)
	idx, ok := testFix.caseByID("wire_ctrl_char_rejected")
	if !ok {
		t.Fatal("wire_ctrl_char_rejected not in fixture")
	}
	h := map[string]string{}
	for k, v := range testFix.Cases[idx].Request.Headers {
		h[k] = v
	}
	if _, err := client.Unary(testFix.Cases[idx].Request.Path, h, msg); err == nil {
		t.Fatal("expected client-side rejection of CR/LF in header value")
	}
}

// —— spec 0.6（GA-16/22/23）新增夹具 ——

// 多违规判定优先级（GA-22）：夹具 expected_error 直接断言首个判定结果。
func TestPriorityOrder(t *testing.T) {
	_ = startServer(t)
	for _, id := range []string{
		"priority_missing_version_and_deadline",
		"priority_principal_over_unknown_header",
	} {
		t.Run(id, func(t *testing.T) {
			i, _ := testFix.caseByID(id)
			assertWireError(t, testFix.Cases[i].ExpectedError, sendCase(t, id, pathBody{}))
		})
	}
}

// 预算令牌验签失败/过期（GA-16）：服务端 fail-closed 回 DUBBOX_BUDGET_INVALID。
func TestBudgetTokenInvalid(t *testing.T) {
	_ = startServer(t)
	for _, id := range []string{"budget_invalid_signature", "budget_expired"} {
		t.Run(id, func(t *testing.T) {
			i, _ := testFix.caseByID(id)
			assertWireError(t, testFix.Cases[i].ExpectedError, sendCase(t, id, pathBody{}))
		})
	}
}

// 幂等重放（GA-23）：首次成功无 replay 头；同键同 payload 重放带 dubbox-idempotent-replay: true；
// 同键不同 payload → DUBBOX_IDEMPOTENCY_CONFLICT(6/409)。
func TestIdempotentReplayOK(t *testing.T) {
	_ = startServer(t)
	r1 := sendCase(t, "idempotent_replay_ok", pathBody{})
	if r1.GrpcCode != 0 || !bytes.Equal(r1.Body, msg) {
		t.Fatalf("first write failed: grpc=%d code=%q", r1.GrpcCode, r1.Headers["dubbox-error-code"])
	}
	if v := r1.Headers["dubbox-idempotent-replay"]; v != "" {
		t.Fatalf("first call must not carry replay header, got %q", v)
	}
	r2 := sendCase(t, "idempotent_replay_ok", pathBody{})
	if r2.GrpcCode != 0 || !bytes.Equal(r2.Body, r1.Body) {
		t.Fatalf("replay mismatch: grpc=%d", r2.GrpcCode)
	}
	if r2.Headers["dubbox-idempotent-replay"] != "true" {
		t.Fatalf("replay header = %q want true", r2.Headers["dubbox-idempotent-replay"])
	}
	r3 := sendCase(t, "idempotent_replay_ok", pathBody{body: []byte{0x08, 0x02, 0x12, 0x00}})
	if r3.GrpcCode != 6 || r3.Headers["dubbox-error-code"] != "DUBBOX_IDEMPOTENCY_CONFLICT" {
		t.Fatalf("conflict: grpc=%d code=%q", r3.GrpcCode, r3.Headers["dubbox-error-code"])
	}
}

// 幂等冲突（GA-23）：先成功写入，再同键不同 payload → ALREADY_EXISTS 6/409。
func TestIdempotencyConflict(t *testing.T) {
	_ = startServer(t)
	i, _ := testFix.caseByID("idempotency_conflict")
	r1 := sendCase(t, "idempotency_conflict", pathBody{body: msg})
	if r1.GrpcCode != 0 {
		t.Fatalf("first write failed: grpc=%d code=%q", r1.GrpcCode, r1.Headers["dubbox-error-code"])
	}
	r2 := sendCase(t, "idempotency_conflict", pathBody{body: []byte{0x08, 0x02, 0x12, 0x00}})
	assertWireError(t, testFix.Cases[i].ExpectedError, r2)
}
