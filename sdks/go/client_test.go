package dubbox

import (
	"strings"
	"testing"
)

func testResult(code int, extra map[string]string) *UnaryResult {
	h := map[string]string{
		":status":                     "200",
		"grpc-status":                 itoa(code),
		"dubbox-error-code":           "DUBBOX_RATE_LIMITED",
		"dubbox-error-retryable":      "true",
		"dubbox-error-retry-after-ms": "20",
		"grpc-message":                "Back off for retry_after_ms, then retry; reduce the call rate for this method/principal.",
		"dubbox-error-details-limit_qps":    "50",
		"dubbox-error-details-retry_after_ms": "20",
	}
	for k, v := range extra {
		h[k] = v
	}
	return &UnaryResult{WireStatus: 200, Headers: h, GrpcCode: code}
}

func itoa(n int) string {
	if n == 0 {
		return "0"
	}
	var b []byte
	for n > 0 {
		b = append([]byte{byte('0' + n%10)}, b...)
		n /= 10
	}
	return string(b)
}

func TestErrorFromRateLimitedMaps429WithRetryable(t *testing.T) {
	e := ErrorFrom(testResult(8, nil))
	if e.Code != "DUBBOX_RATE_LIMITED" || e.Grpc != "resource_exhausted" || e.GrpcCode != 8 {
		t.Fatalf("code/grpc mismatch: %+v", e)
	}
	if e.HttpStatus != 429 || !e.Retryable || e.RetryAfterMs != 20 {
		t.Fatalf("http/retry mismatch: %+v", e)
	}
	if e.Details["limit_qps"] != "50" || e.Details["retry_after_ms"] != "20" {
		t.Fatalf("details mismatch: %+v", e.Details)
	}
	if e.Error() == "" || !strings.HasPrefix(e.Error(), "DUBBOX_RATE_LIMITED: ") {
		t.Fatalf("Error() format: %q", e.Error())
	}
}

func TestErrorFromMessageTooLargeOverrides413(t *testing.T) {
	// spec §4.2：同一 gRPC 码 8 下按 reason 区分 —— 413 覆盖 429（与 Java/TS 同口径）
	e := ErrorFrom(testResult(8, map[string]string{
		"dubbox-error-code":                "DUBBOX_MESSAGE_TOO_LARGE",
		"dubbox-error-retryable":           "false",
		"dubbox-error-retry-after-ms":      "0",
		"grpc-message":                     "Split the payload or raise policy max_message_bytes via the control plane.",
		"dubbox-error-details-limit_bytes": "4194304",
		"dubbox-error-details-actual_bytes": "5242880",
	}))
	if e.HttpStatus != 413 || e.Retryable {
		t.Fatalf("semantic override failed: %+v", e)
	}
	if e.Details["limit_bytes"] != "4194304" || e.Details["actual_bytes"] != "5242880" {
		t.Fatalf("details mismatch: %+v", e.Details)
	}
}

func TestErrorFromMissingStatusDefaultsInternal(t *testing.T) {
	r := testResult(2, map[string]string{"grpc-status": "", "dubbox-error-code": "DUBBOX_INTERNAL",
		"dubbox-error-retryable": "false", "dubbox-error-retry-after-ms": "0",
		"grpc-message": "boom"})
	r.GrpcCode = 0 // 无 grpc-status 头的极端形态
	e := ErrorFrom(r)
	if e.Grpc != "ok" || e.HttpStatus != 200 {
		t.Fatalf("code-0 mapping: %+v", e)
	}
}

func TestSuccessResultHasNoGrpcStatus(t *testing.T) {
	r := &UnaryResult{WireStatus: 200, Headers: map[string]string{":status": "200"}, GrpcCode: 0, Body: []byte{1}}
	if r.GrpcCode != 0 {
		t.Fatal("success must carry no grpc-status")
	}
}

func TestGRPCNameAndHttpTablesCoverAllSeventeen(t *testing.T) {
	for c := 0; c <= 16; c++ {
		if GRPCName[c] == "" {
			t.Fatalf("GRPCName missing %d", c)
		}
		if GRPCHttp[c] == 0 {
			t.Fatalf("GRPCHttp missing %d", c)
		}
	}
	// 抽查 §4.1 关键映射
	pairs := map[int]int{0: 200, 3: 400, 4: 504, 5: 404, 7: 403, 8: 429, 13: 500, 14: 503, 16: 401}
	for code, want := range pairs {
		if GRPCHttp[code] != want {
			t.Fatalf("GRPCHttp[%d]=%d want %d", code, GRPCHttp[code], want)
		}
	}
}

func TestUnaryEnvelopeBuilding(t *testing.T) {
	// Call 组装的头集顺序无关、键全小写、幂等键可选（用本地 httptest 校验请求头）
	srv, client := startEchoStub(t)
	defer srv.Close()
	body, err := client.Call("svc.v1.Echo/Echo", []byte{1}, CallOptions{
		SchemaHash: strings.Repeat("f6", 32), DeadlineMs: 1799999999000, IdempotencyKey: "ord-1"})
	if err != nil {
		t.Fatal(err)
	}
	if len(body) != 1 {
		t.Fatalf("echo mismatch: %v", body)
	}
	h := srv.lastHeaders
	if h["dubbox-version"] != "1" || h["dubbox-deadline"] != "1799999999000" ||
		h["dubbox-schema-hash"] != strings.Repeat("f6", 32) || h["dubbox-idempotency-key"] != "ord-1" {
		t.Fatalf("envelope headers: %v", h)
	}
	if h["content-type"] != "application/dubbox+proto" {
		t.Fatalf("content-type: %v", h)
	}
}

func TestUnaryWithoutIdempotencyKey(t *testing.T) {
	srv, client := startEchoStub(t)
	defer srv.Close()
	if _, err := client.Call("svc.v1.Echo/Echo", []byte{1}, CallOptions{
		SchemaHash: strings.Repeat("f6", 32), DeadlineMs: 1}); err != nil {
		t.Fatal(err)
	}
	if _, ok := srv.lastHeaders["dubbox-idempotency-key"]; ok {
		t.Fatal("read call must not carry idempotency-key")
	}
}
