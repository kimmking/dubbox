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
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

const conformanceHash = "f68924144f6a6112383e0e3287dfb9452a591fde4f20353684e325eebef359cc"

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
			Path    string            `json:"path"`
			Headers map[string]string `json:"headers"`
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
	assertWireError(t, testFix.Cases[i].ExpectedError, last)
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
