package dubbox

// P5 三语言差分 fuzz runner（Go 侧）：设置 DUBBOX_FUZZ_CASES / DUBBOX_FUZZ_OUT 后，
// 对 fuzz.py 生成的随机用例逐条发原始 unary 并输出规范化结果 JSONL。
// 未设置环境变量时 Skip，不影响默认 conformance 测试。

import (
	"bufio"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"testing"
)

type fuzzCase struct {
	ID      string            `json:"id"`
	Path    string            `json:"path"`
	Headers map[string]string `json:"headers"`
	BodyHex string            `json:"body_hex"`
}

func TestFuzzRunner(t *testing.T) {
	in, out := os.Getenv("DUBBOX_FUZZ_CASES"), os.Getenv("DUBBOX_FUZZ_OUT")
	if in == "" || out == "" {
		t.Skip("set DUBBOX_FUZZ_CASES and DUBBOX_FUZZ_OUT to run differential fuzz")
	}
	client := startServer(t)
	raw, err := os.ReadFile(in)
	if err != nil {
		t.Fatal(err)
	}
	var fixture struct {
		Cases []fuzzCase `json:"cases"`
	}
	if err := json.Unmarshal(raw, &fixture); err != nil {
		t.Fatal(err)
	}
	f, err := os.Create(out)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	w := bufio.NewWriter(f)
	defer w.Flush()
	for _, c := range fixture.Cases {
		body, err := hex.DecodeString(c.BodyHex)
		if err != nil {
			t.Fatal(err)
		}
		r, err := client.Unary(c.Path, c.Headers, body)
		var line string
		if err != nil {
			line = fmt.Sprintf(`{"id":%q,"ok":false,"error_code":"TRANSPORT_ERROR","grpc_code":-1}`, c.ID)
		} else if r.GrpcCode == 0 {
			line = fmt.Sprintf(`{"id":%q,"ok":true,"body_sha256":"%x"}`, c.ID, sha256.Sum256(r.Body))
		} else {
			code := r.Headers["dubbox-error-code"]
			if code == "" {
				code = "DUBBOX_INTERNAL"
			}
			line = fmt.Sprintf(`{"id":%q,"ok":false,"error_code":%q,"grpc_code":%d}`, c.ID, code, r.GrpcCode)
		}
		fmt.Fprintln(w, line)
	}
}
