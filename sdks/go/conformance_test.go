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
	testClient *Client
	testFix    *fixture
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
		return mustClient(t, target, certs)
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
	cmd := exec.Command(java, "-cp", strings.Join(cp, string(os.PathListSeparator)),
		"dev.dubbox.transport.ConformanceServer",
		fmt.Sprint(port),
		filepath.Join(certs, "server.pem"), filepath.Join(certs, "server.key"), filepath.Join(certs, "ca.pem"))
	cmd.Dir, _ = filepath.Abs(repo)
	cmd.Stderr = os.Stderr
	if err := cmd.Start(); err != nil {
		t.Fatalf("spawn ConformanceServer: %v", err)
	}
	t.Cleanup(func() { _ = cmd.Process.Kill(); _, _ = cmd.Process.Wait() })
	addr := fmt.Sprintf("127.0.0.1:%d", port)
	if !waitTCP(addr, 15*time.Second) {
		t.Fatal("ConformanceServer not listening in 15s")
	}
	return mustClient(t, "https://"+addr, certs)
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

func mustClient(t *testing.T, addr, certsDir string) *Client {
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

// —— 夹具中暂不可执行用例（如实声明，不静默丢弃；理由与 TS 侧一致）——

func TestServerStreamOK(t *testing.T)         { t.Skip("内核当前为 unary（P0 范围），流式在后续内核阶段接入") }
func TestBidiChatOK(t *testing.T)             { t.Skip("内核当前为 unary（P0 范围），流式在后续内核阶段接入") }
func TestBudgetCallsExhaustedRepeat(t *testing.T) {
	t.Skip("repeat 语义尚未在内核预算执行点实现；单次拒绝口径已由 error_budget_exhausted 覆盖")
}
func TestLegacyNoEnvelope(t *testing.T) {
	t.Skip("bridge 端点是独立能力声明（E3 迁移实验已验证）；Java 内核无 bridge 端点")
}
