package dubbox

import (
	"net/http"
	"net/http/httptest"
	"testing"
)

// echoStub：本地 HTTP/1 stub，仅用于单元测试校验请求头组装（不测 TLS/HTTP2 —— 由 conformance 覆盖）。
type echoStub struct {
	*httptest.Server
	lastHeaders map[string]string
}

func startEchoStub(t *testing.T) (*echoStub, *Client) {
	t.Helper()
	st := &echoStub{lastHeaders: map[string]string{}}
	mux := http.NewServeMux()
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		for k := range r.Header {
			st.lastHeaders[lower(k)] = r.Header.Get(k)
		}
		st.lastHeaders["content-type"] = r.Header.Get("Content-Type")
		w.Header().Set("content-type", "application/dubbox+proto")
		w.WriteHeader(200)
		_, _ = w.Write([]byte{1})
	})
	st.Server = httptest.NewServer(mux)
	c, err := NewClient(ClientOptions{Address: st.URL})
	if err != nil {
		t.Fatal(err)
	}
	// 单元测试 stub 无证书：直接替换 transport（绕过 NewClient 的 TLS 装配）
	c.hc = &http.Client{Transport: http.DefaultTransport}
	return st, c
}

func lower(s string) string {
	b := []byte(s)
	for i := range b {
		if b[i] >= 'A' && b[i] <= 'Z' {
			b[i] += 'a' - 'A'
		}
	}
	return string(b)
}
