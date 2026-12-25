// Package dubbox 是 Dubbox/1 的 Go SDK（P2 生态，零第三方依赖）：
// 仅用标准库（crypto/tls + net/http 的 HTTP/2）实现 mTLS 上的调用信封
// （spec/dubbox-1.md 0.3）。错误模型两层：DUBBOX_* 语义 reason + gRPC 基础码。
package dubbox

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/binary"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"sync"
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
// validateHeaderValues 统一三语言 HTTP/2 头值口径（RFC 9113 §8.2.1）：
// 拒绝 CR/LF/NUL 与非 ASCII 字节；非 ASCII 文本须由调用方先做百分比编码。
func validateHeaderValues(headers map[string]string) error {
	for k, v := range headers {
		for i := 0; i < len(v); i++ {
			b := v[i]
			if b == '\r' || b == '\n' || b == 0 || b > 0x7e || (b < 0x20 && b != '\t') {
				return fmt.Errorf("invalid HTTP/2 header value for %s", k)
			}
		}
	}
	return nil
}

func (c *Client) Unary(method string, headers map[string]string, body []byte) (*UnaryResult, error) {
	if err := validateHeaderValues(headers); err != nil {
		return nil, err
	}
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
	code := GrpcStatusFrom(h) // spec §4.4 容错读取（缺失=0，非法=2 unknown）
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
	if err := validateHeaderValues(headers); err != nil {
		return nil, err
	}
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
	code := GrpcStatusFrom(h)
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

// ClientStream：全双工 / 客户端流式调用句柄（P3-3）。请求体经 io.Pipe 增量写出
// （HTTP/2 上可边写请求边读响应），Cancel 取消请求上下文触发 RST_STREAM(CANCEL)。
// 单写者/单读者：Send/CloseSend 可在同一 goroutine，Recv 在另一 goroutine 并发调用是安全的。
type ClientStream struct {
	cancel   context.CancelFunc
	pw       *io.PipeWriter
	respCh   chan streamResp
	respOnce sync.Once
	resp     *http.Response
	respErr  error
	headers  map[string]string
	grpcCode int
	mu       sync.Mutex
	closed   bool
}

type streamResp struct {
	resp *http.Response
	err  error
}

// NewStream 建立全双工 / 客户端流（默认 background context；用 NewStreamContext 传 ctx 控制取消）。
func (c *Client) NewStream(method string, headers map[string]string) (*ClientStream, error) {
	return c.NewStreamContext(context.Background(), method, headers)
}

// NewStreamContext 同 NewStream，附带调用方 context（取消时 HTTP/2 发送 RST_STREAM(CANCEL)）。
func (c *Client) NewStreamContext(ctx context.Context, method string, headers map[string]string) (*ClientStream, error) {
	if err := validateHeaderValues(headers); err != nil {
		return nil, err
	}
	p := "/" + strings.TrimPrefix(method, "/")
	pr, pw := io.Pipe()
	sctx, cancel := context.WithCancel(ctx)
	req, err := http.NewRequestWithContext(sctx, http.MethodPost, c.addr+p, pr)
	if err != nil {
		cancel()
		return nil, err
	}
	req.Header.Set("content-type", "application/dubbox+proto")
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	s := &ClientStream{cancel: cancel, pw: pw, respCh: make(chan streamResp, 1), headers: map[string]string{}}
	go func() {
		resp, err := c.hc.Do(req)
		s.respCh <- streamResp{resp: resp, err: err}
	}()
	return s, nil
}

// Send 发送一条消息：加 5 字节 gRPC 帧前缀（1B 压缩标志 0 + 4B 大端长度）写入请求流。
func (s *ClientStream) Send(msg []byte) error {
	frame := make([]byte, 5+len(msg))
	binary.BigEndian.PutUint32(frame[1:5], uint32(len(msg)))
	copy(frame[5:], msg)
	_, err := s.pw.Write(frame)
	return err
}

// CloseSend 半关闭请求流（END_STREAM）；之后仍可 Recv 读取服务端响应消息与 trailers。
func (s *ClientStream) CloseSend() error {
	return s.pw.Close()
}

// Cancel 取消流：取消请求上下文（HTTP/2 RST_STREAM(CANCEL)）并关闭请求写端；幂等。
func (s *ClientStream) Cancel() {
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return
	}
	s.closed = true
	s.mu.Unlock()
	s.cancel()
	_ = s.pw.CloseWithError(context.Canceled)
}

// Close 释放流资源（取消 + 关闭响应体）；幂等。
func (s *ClientStream) Close() error {
	s.Cancel()
	resp, _ := s.awaitResponse()
	if resp != nil && resp.Body != nil {
		return resp.Body.Close()
	}
	return nil
}

// ResponseHeaders 等待服务端响应头（流建立）并返回合并后的头（含 trailers-only 错误头）。
func (s *ClientStream) ResponseHeaders() (map[string]string, error) {
	resp, err := s.awaitResponse()
	if err != nil {
		return nil, err
	}
	_ = resp
	return s.headers, nil
}

// GrpcCode 流结束后的 gRPC 状态码（trailers 或 trailers-only 头；未结束前为 0）。
func (s *ClientStream) GrpcCode() int { return s.grpcCode }

func (s *ClientStream) awaitResponse() (*http.Response, error) {
	s.respOnce.Do(func() {
		r := <-s.respCh
		s.resp, s.respErr = r.resp, r.err
		if r.resp != nil {
			s.headers = flatten(r.resp.Header)
			s.headers[":status"] = fmt.Sprint(r.resp.StatusCode) // 与 TS SDK 头集口径一致（含 :status 伪头）
		}
	})
	return s.resp, s.respErr
}

// Recv 读取下一条消息（已剥离 gRPC 帧前缀）。流正常结束返回 io.EOF；
// 非 0 grpc-status 返回 *DubboxError（trailers 字段已合并进 headers）。
func (s *ClientStream) Recv() ([]byte, error) {
	resp, err := s.awaitResponse()
	if err != nil {
		return nil, err
	}
	var hdr [5]byte
	if _, err := io.ReadFull(resp.Body, hdr[:]); err != nil {
		if err == io.EOF {
			return nil, s.finishStream(resp)
		}
		return nil, err
	}
	n := int(hdr[1])<<24 | int(hdr[2])<<16 | int(hdr[3])<<8 | int(hdr[4])
	if n < 0 {
		return nil, fmt.Errorf("dubbox: invalid frame length %d", n)
	}
	msg := make([]byte, n)
	if n > 0 {
		if _, err := io.ReadFull(resp.Body, msg); err != nil {
			return nil, err
		}
	}
	return msg, nil
}

// finishStream 在响应体 EOF 时合并 trailers 并返回终止语义（io.EOF 或 *DubboxError）。
func (s *ClientStream) finishStream(resp *http.Response) error {
	_ = resp.Body.Close()
	for k, v := range flatten(resp.Trailer) {
		if _, ok := s.headers[k]; !ok {
			s.headers[k] = v
		}
	}
	s.grpcCode = 0
	s.grpcCode = GrpcStatusFrom(s.headers)
	if s.grpcCode != 0 {
		return ErrorFrom(&UnaryResult{WireStatus: resp.StatusCode, Headers: s.headers, GrpcCode: s.grpcCode})
	}
	return io.EOF
}

// Call 信封调用：自动补 dubbox-version/deadline/schema-hash（+幂等键）；非 0 grpc-status 返回 *DubboxError（errors.As / 类型断言取用）。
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
	retryAfter := parseRetryAfterMs(h["dubbox-error-retry-after-ms"])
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

// ParseGrpcStatus 按 spec §4.4 容错读取解析 grpc-status 取值：去前后空白后必须是 1–3 位十进制数字且 ≤16，
// 否则返回 2（unknown）。「缺失 = 成功」由调用方（GrpcStatusFrom）判断。
func ParseGrpcStatus(raw string) int {
	s := strings.TrimSpace(raw)
	if s == "" || len(s) > 3 {
		return 2
	}
	v := 0
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return 2
		}
		v = v*10 + int(s[i]-'0')
	}
	if v > 16 {
		return 2
	}
	return v
}

// GrpcStatusFrom 从已小写合并的响应头取 gRPC 状态码（缺失 = 0 成功；非法 = 2 unknown）。
func GrpcStatusFrom(h map[string]string) int {
	raw, ok := h["grpc-status"]
	if !ok {
		return 0
	}
	return ParseGrpcStatus(raw)
}

// parseRetryAfterMs 非负十进制整数（允许前后空白，≤18 位），否则 0（spec §4.4 容错读取）。
func parseRetryAfterMs(raw string) int64 {
	s := strings.TrimSpace(raw)
	if s == "" || len(s) > 18 {
		return 0
	}
	var v int64
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return 0
		}
		v = v*10 + int64(s[i]-'0')
	}
	return v
}
