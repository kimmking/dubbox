package dubbox

import "testing"

// 主题 9：spec §4.4「错误载荷容错读取」单测（三语言同口径，见 spec/conformance/wire_fuzz.py）。
func TestParseGrpcStatus(t *testing.T) {
	cases := map[string]int{
		"8": 8, "16": 16, "0": 0, " 0 ": 0, " 5": 5, "08": 8,
		"008": 8, "abc": 2, "": 2, "17": 2, "0008": 2, "-1": 2, "2.0": 2, "1e1": 2,
	}
	for raw, want := range cases {
		if got := ParseGrpcStatus(raw); got != want {
			t.Errorf("ParseGrpcStatus(%q)=%d want %d", raw, got, want)
		}
	}
}

func TestGrpcStatusFrom(t *testing.T) {
	if got := GrpcStatusFrom(map[string]string{}); got != 0 {
		t.Errorf("missing grpc-status should be 0 (success), got %d", got)
	}
	if got := GrpcStatusFrom(map[string]string{"grpc-status": "abc"}); got != 2 {
		t.Errorf("invalid grpc-status should be unknown(2), got %d", got)
	}
}

func TestParseRetryAfterMs(t *testing.T) {
	cases := map[string]int64{
		"": 0, "abc": 0, "-5": 0, "1e3": 0, "999999999999999999999999": 0,
		"1200": 1200, " 100 ": 100, "007": 7,
	}
	for raw, want := range cases {
		if got := parseRetryAfterMs(raw); got != want {
			t.Errorf("parseRetryAfterMs(%q)=%d want %d", raw, got, want)
		}
	}
}

func TestErrorFromDefaultsAndStrictness(t *testing.T) {
	e := ErrorFrom(&UnaryResult{Headers: map[string]string{}, GrpcCode: 13})
	if e.Code != "DUBBOX_INTERNAL" || e.Grpc != "internal" || e.HttpStatus != 500 || e.Retryable ||
		e.RetryAfterMs != 0 || e.FixHint != "error" {
		t.Errorf("defaults wrong: %+v", e)
	}
	e2 := ErrorFrom(&UnaryResult{Headers: map[string]string{
		"dubbox-error-code": "", "dubbox-error-retryable": "TRUE",
		"dubbox-error-retry-after-ms": "nope", "grpc-message": "",
	}, GrpcCode: 2})
	if e2.Code != "DUBBOX_INTERNAL" || e2.Retryable || e2.RetryAfterMs != 0 || e2.FixHint != "error" {
		t.Errorf("tolerance wrong: %+v", e2)
	}
	e3 := ErrorFrom(&UnaryResult{Headers: map[string]string{
		"dubbox-error-code":                 "DUBBOX_MESSAGE_TOO_LARGE",
		"dubbox-error-details-limit_bytes":  "65536",
		"dubbox-error-details-actual_bytes": "70000",
	}, GrpcCode: 8})
	if e3.HttpStatus != 413 || e3.Details["limit_bytes"] != "65536" || e3.Grpc != "resource_exhausted" {
		t.Errorf("413/details wrong: %+v", e3)
	}
}
