// Package dubbox 是 Dubbox/1 的 Go SDK（P2 生态，零第三方依赖）：
// 仅用标准库（crypto/tls + net/http 的 HTTP/2）实现 mTLS 上的调用信封
// （spec/dubbox-1.md 0.3）。错误模型两层：DUBBOX_* 语义 reason + gRPC 基础码。
package dubbox

import (
	"bytes"
	"crypto/tls"
	"crypto/x509"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"time"
)

// GRPCName：gRPC 状态码 → 语义名（spec §4.1）。
var GRPCName = map[int]string{
	0: "ok", 1: "cancelled", 2: "unknown", 3: "invalid_argument", 4: "deadline_exceeded",
	5: "not_found", 6: "already_exists", 7: "permission_denied", 8: "resource_exhausted",
	9: "failed_precondition", 10: "aborted", 11: "out_of_range", 12: "unimplemented",
	13: "internal", 14: "unavailable", 15: "data_loss", 16: "unauthenticated",
}

// GRPCHttp：gRPC 状态码 → HTTP 状态（spec §4.1，Google 标准映射）。
var GRPCHttp = map[int]int{
	0: 200, 1: 499, 2: 500, 3: 400, 4: 504, 5: 404, 6: 409, 7: 403, 8: 429,
	9: 400, 10: 409, 11: 400, 12: 501, 13: 500, 14: 503, 15: 500, 16: 401,
}

// DubboxError：两层错误（spec §4）。HTTP 形态字段与 google.rpc.ErrorInfo 对齐。
type DubboxError struct {
	Code         string
	Grpc         string
	GrpcCode     int
	HttpStatus   int
	Retryable    bool
	RetryAfterMs int64
	FixHint      string
	Details      map[string]string
}

func (e *DubboxError) Error() string { return fmt.Sprintf("%s: %s", e.Code, e.FixHint) }

// UnaryResult：一次 unary 调用的原始结果（conformance 用）。头键已归一化为线上小写。
type UnaryResult struct {
	WireStatus int
	Headers    map[string]string
	Body       []byte
	GrpcCode   int
}

// CallOptions：信封调用参数（deadline 绝对毫秒；写方法建议带幂等键）。
type CallOptions struct {
	SchemaHash     string
	DeadlineMs     int64
	IdempotencyKey string
}

// ClientOptions：mTLS 证书与地址（示例 https://127.0.0.1:9446）。
type ClientOptions struct {
	Address string
	CAFile  string // 服务端 CA PEM（校验服务端证书）
	CertFile string // mTLS 客户端证书 PEM（服务端 needClientAuth）
	KeyFile  string
	Timeout  time.Duration // 可选，默认 10s
}

// Client：Dubbox 客户端。单个 http.Client 复用连接（HTTP/2 多路复用）。
type Client struct {
	addr string
	hc   *http.Client
}

// NewClient 构造客户端。三个证书文件都缺省时退化为 plain HTTP（仅测试/loopback 显式构造，
// 与 Java H2Server(port, hash) 明文构造器同口径）；生产内核强制 mTLS。
func NewClient(o ClientOptions) (*Client, error) {
	if o.CAFile == "" && o.CertFile == "" && o.KeyFile == "" {
		timeout := o.Timeout
		if timeout <= 0 {
			timeout = 10 * time.Second
		}
		return &Client{addr: strings.TrimRight(o.Address, "/"),
			hc: &http.Client{Timeout: timeout}}, nil
	}
	caPEM, err := os.ReadFile(o.CAFile)
	if err != nil {
		return nil, err
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(caPEM) {
		return nil, fmt.Errorf("dubbox: invalid CA PEM %s", o.CAFile)
	}
	cert, err := tls.LoadX509KeyPair(o.CertFile, o.KeyFile)
	if err != nil {
		return nil, err
	}
	timeout := o.Timeout
	if timeout <= 0 {
		timeout = 10 * time.Second
	}
	hc := &http.Client{
		Transport: &http.Transport{
			TLSClientConfig: &tls.Config{
				RootCAs:            pool,
				Certificates:       []tls.Certificate{cert},
				MinVersion:         tls.VersionTLS12,
				KeyLogWriter:       nil,
				ClientSessionCache: tls.NewLRUClientSessionCache(8),
			},
			ForceAttemptHTTP2: true, // ALPN h2；HTTP 语义 RPC 内核要求 h2
		},
		Timeout: timeout,
	}
	return &Client{addr: strings.TrimRight(o.Address, "/"), hc: hc}, nil
}

// flatten 把响应头/尾键统一成线上小写（net/http 的 Get 走 canonical 形式，对 h2 小写键不可靠）。
func flatten(h http.Header) map[string]string {
	out := make(map[string]string, len(h))
	for k, vs := range h {
		out[strings.ToLower(k)] = strings.Join(vs, ", ")
	}
	return out
}

// Unary 原始调用：头集原样发送（conformance 夹具逐字段断言用）。
// 服务端错误是 trailers-only（grpc-status 在响应头）；成功响应无 grpc-status。
func (c *Client) Unary(method string, headers map[string]string, body []byte) (*UnaryResult, error) {
	p := "/" + strings.TrimPrefix(method, "/")
	req, err := http.NewRequest(http.MethodPost, c.addr+p, bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	req.Header.Set("content-type", "application/dubbox+proto")
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	resp, err := c.hc.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	b, err := io.ReadAll(resp.Body)
	if err != nil {
		return nil, err
	}
	h := flatten(resp.Header)
	for k, v := range flatten(resp.Trailer) { // 晚到 trailer 合并（低优先）
		if _, ok := h[k]; !ok {
			h[k] = v
		}
	}
	code := 0
	if raw, ok := h["grpc-status"]; ok {
		code = atoiOrZero(raw)
	}
	return &UnaryResult{
		WireStatus: resp.StatusCode,
		Headers:    h,
		Body:       b,
		GrpcCode:   code,
	}, nil
}

// StreamResult：流式调用的结果（Messages 为服务端按序返回的消息体，已去掉 gRPC 帧前缀）。
type StreamResult struct {
	WireStatus int
	Headers    map[string]string
	Messages   [][]byte
	GrpcCode   int
}

// Stream 流式调用（server-stream / bidi 客户端流形态）：把 frames 每条加 5 字节 gRPC 帧前缀
// 顺序写出并结束请求流，读取服务端返回的全部消息帧直到流结束。
// 错误（流开始前 trailers-only 或流中 trailers）统一经 grpc-status / dubbox-error-* 返回，
// 映射口径与 Unary 相同（可用 ErrorFrom 转换）。
func (c *Client) Stream(method string, headers map[string]string, frames [][]byte) (*StreamResult, error) {
	p := "/" + strings.TrimPrefix(method, "/")
	var body bytes.Buffer
	for _, m := range frames {
		n := len(m)
		body.Write([]byte{0, byte(n >> 24), byte(n >> 16), byte(n >> 8), byte(n)})
		body.Write(m)
	}
	req, err := http.NewRequest(http.MethodPost, c.addr+p, bytes.NewReader(body.Bytes()))
	if err != nil {
		return nil, err
	}
	req.Header.Set("content-type", "application/dubbox+proto")
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	resp, err := c.hc.Do(req)
	if err != nil {
		return nil, err
	}
	raw, err := io.ReadAll(resp.Body)
	resp.Body.Close()
	if err != nil {
		return nil, err
	}
	h := flatten(resp.Header)
	for k, v := range flatten(resp.Trailer) { // 流 trailers（grpc-status 等）
		if _, ok := h[k]; !ok {
			h[k] = v
		}
	}
	code := 0
	if r, ok := h["grpc-status"]; ok {
		code = atoiOrZero(r)
	}
	var msgs [][]byte
	for off := 0; off+5 <= len(raw); {
		n := int(raw[off+1])<<24 | int(raw[off+2])<<16 | int(raw[off+3])<<8 | int(raw[off+4])
		if n < 0 || off+5+n > len(raw) {
			break
		}
		msgs = append(msgs, raw[off+5:off+5+n])
		off += 5 + n
	}
	return &StreamResult{WireStatus: resp.StatusCode, Headers: h, Messages: msgs, GrpcCode: code}, nil
}

// Call 信封调用：自动补 dubbox-version/deadline/schema-hash（+幂等键）；
// 非 0 grpc-status 返回 *DubboxError（errors.As / 类型断言取用）。
func (c *Client) Call(method string, body []byte, o CallOptions) ([]byte, error) {
	headers := map[string]string{
		"dubbox-version":     "1",
		"dubbox-deadline":    fmt.Sprintf("%d", o.DeadlineMs),
		"dubbox-schema-hash": o.SchemaHash,
	}
	if o.IdempotencyKey != "" {
		headers["dubbox-idempotency-key"] = o.IdempotencyKey
	}
	r, err := c.Unary(method, headers, body)
	if err != nil {
		return nil, err
	}
	if r.GrpcCode != 0 {
		return nil, ErrorFrom(r)
	}
	return r.Body, nil
}

// ErrorFrom 从 trailers-only 错误响应构造 DubboxError。
// spec §4.2：同一 gRPC 码 8 下按 reason 区分 —— 消息过大 413、限流/预算 429
//（与 Java HttpClientTransport.httpStatusFor、TS SDK 同口径）。
func ErrorFrom(r *UnaryResult) *DubboxError {
	h := r.Headers
	details := map[string]string{}
	for k, v := range h {
		if pfx := "dubbox-error-details-"; strings.HasPrefix(k, pfx) {
			details[k[len(pfx):]] = v
		}
	}
	code := h["dubbox-error-code"]
	if code == "" {
		code = "DUBBOX_INTERNAL"
	}
	httpStatus := GRPCHttp[r.GrpcCode]
	if httpStatus == 0 {
		httpStatus = 500
	}
	if code == "DUBBOX_MESSAGE_TOO_LARGE" {
		httpStatus = 413
	}
	retryAfter := int64(0)
	if raw := h["dubbox-error-retry-after-ms"]; raw != "" {
		retryAfter = int64(atoiOrZero(raw))
	}
	name := GRPCName[r.GrpcCode]
	if name == "" {
		name = "unknown"
	}
	fixHint := h["grpc-message"]
	if fixHint == "" {
		fixHint = "error"
	}
	return &DubboxError{
		Code:         code,
		Grpc:         name,
		GrpcCode:     r.GrpcCode,
		HttpStatus:   httpStatus,
		Retryable:    h["dubbox-error-retryable"] == "true",
		RetryAfterMs: retryAfter,
		FixHint:      fixHint,
		Details:      details,
	}
}

func atoiOrZero(s string) int {
	n := 0
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return 0
		}
		n = n*10 + int(s[i]-'0')
	}
	return n
}
