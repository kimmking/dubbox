// probe 用「未改造的 connect-go 客户端」（只加信封头）分别打 grpc-go 与 connect-go 两个服务端，
// 覆盖 unary / server-stream / bidi 与 8 类信封违规，输出 JSON + Markdown。
package main

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"golang.org/x/net/http2"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"connectrpc.com/connect"
	"google.golang.org/genproto/googleapis/rpc/errdetails"
	"google.golang.org/protobuf/proto"

	ordersv1 "dubbox.local/experiments/e1/gen/ordersv1"
	ordersv1connect "dubbox.local/experiments/e1/gen/ordersv1connect"
	"dubbox.local/experiments/e1/internal/schema"
)

type Result struct {
	Case     string            `json:"case"`
	Target   string            `json:"target"`
	Protocol string            `json:"protocol"`
	Expected string            `json:"expected"`
	Got      string            `json:"got"`
	Pass     bool              `json:"pass"`
	Reason   string            `json:"reason,omitempty"`
	Meta     map[string]string `json:"meta,omitempty"`
	Elapsed  string            `json:"elapsed,omitempty"`
	Note     string            `json:"note,omitempty"`
}

var (
	grpcAddr    = flag.String("grpc", "127.0.0.1:50051", "grpc-go server")
	connectAddr = flag.String("connect", "127.0.0.1:50052", "connect-go server")
	outDir      = flag.String("out", "results", "output directory")
)

// httpClient 是未改造的标准 http.Client + HTTP/2 明文（h2c，prior knowledge）。
var httpClient *http.Client

func init() {
	tr := &http2.Transport{
		AllowHTTP: true,
		DialTLSContext: func(ctx context.Context, network, addr string, cfg *tls.Config) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, network, addr)
		},
	}
	httpClient = &http.Client{Transport: tr}
}

type mode struct {
	name      string
	target    string
	baseURL   string
	opts      []connect.ClientOption
	isConnect bool // Connect 协议：支持 JSON、无 bidi
	web       bool // gRPC-Web：无 bidi
}

func baseHeaders(extra map[string]string) http.Header {
	h := http.Header{}
	h.Set("dubbox-version", "1")
	h.Set("dubbox-deadline", strconv.FormatInt(time.Now().Add(5*time.Second).UnixMilli(), 10))
	h.Set("dubbox-schema-hash", schema.OrdersV1())
	h.Set("dubbox-tenant", "acme")
	for k, v := range extra {
		if v == "<DELETE>" {
			h.Del(k)
			continue
		}
		h.Set(k, v)
	}
	return h
}

func applyHeaders(req interface{ Header() http.Header }, h http.Header) {
	for k, vs := range h {
		for _, v := range vs {
			req.Header().Set(k, v)
		}
	}
}

func inspect(err error) (code, reason string, meta map[string]string) {
	if err == nil {
		return "ok", "", nil
	}
	var ce *connect.Error
	if errors.As(err, &ce) {
		code = ce.Code().String()
		for _, d := range ce.Details() {
			v, derr := d.Value()
			if derr != nil {
				continue
			}
			if ei, ok := v.(*errdetails.ErrorInfo); ok {
				reason = ei.Reason
				meta = ei.Metadata
			}
		}
		return
	}
	return "error", "", map[string]string{"raw": err.Error()}
}

func joinCode(code, reason string) string {
	if reason == "" {
		return code
	}
	return code + " / " + reason
}

func newClient(m mode) ordersv1connect.OrderServiceClient {
	return ordersv1connect.NewOrderServiceClient(httpClient, m.baseURL, m.opts...)
}

func callUnary(m mode, name string, h http.Header, fn func(context.Context, ordersv1connect.OrderServiceClient) error, wantCode, wantReason string, wantMeta map[string]string, note string) Result {
	res := Result{Case: name, Target: m.target, Protocol: m.protocol(), Expected: joinCode(wantCode, wantReason), Note: note}
	start := time.Now()
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	c := newClient(m)
	var err error
	if fn != nil {
		err = fn(ctx, c)
	}
	res.Elapsed = time.Since(start).Round(time.Millisecond).String()
	code, reason, meta := inspect(err)
	res.Got = joinCode(code, reason)
	res.Reason = reason
	res.Meta = meta
	res.Pass = code == wantCode && reason == wantReason
	for k, v := range wantMeta {
		if meta[k] != v {
			res.Pass = false
		}
	}
	if wantCode == "ok" && err != nil {
		res.Note = strings.TrimSpace(res.Note + " raw=" + err.Error())
	}
	return res
}

func (m mode) protocol() string {
	if m.isConnect {
		return "Connect(JSON)"
	}
	if m.web {
		return "gRPC-Web"
	}
	return "gRPC"
}

func runSuite(m mode, getClient func() ordersv1connect.OrderServiceClient) []Result {
	var out []Result
	// 1. unary 读取
	out = append(out, callUnary(m, "unary_get_ok", baseHeaders(nil), func(ctx context.Context, c ordersv1connect.OrderServiceClient) error {
		req := connect.NewRequest(&ordersv1.GetOrderRequest{OrderId: "ord-1"})
		applyHeaders(req, baseHeaders(nil))
		resp, err := c.GetOrder(ctx, req)
		if err != nil {
			return err
		}
		if resp.Msg.OrderId != "ord-1" || resp.Msg.Status != "PAID" {
			return fmt.Errorf("unexpected order %+v", resp.Msg)
		}
		return nil
	}, "ok", "", nil, ""))

	// 2. 写方法 + 幂等键（两次同键必须返回同一结果）
	out = append(out, callUnary(m, "unary_create_idempotent", nil, func(ctx context.Context, c ordersv1connect.OrderServiceClient) error {
		key := "ord-8f3c2a"
		h := baseHeaders(map[string]string{"dubbox-idempotency-key": key})
		var first *ordersv1.Order
		for i := 0; i < 2; i++ {
			req := connect.NewRequest(&ordersv1.CreateOrderRequest{OrderId: "ord-8f3c2a", Sku: "sku-1", Qty: 2})
			applyHeaders(req, h)
			resp, err := c.CreateOrder(ctx, req)
			if err != nil {
				return err
			}
			if i == 0 {
				first = resp.Msg
			} else if !proto.Equal(first, resp.Msg) {
				return fmt.Errorf("idempotency broken: %+v vs %+v", first, resp.Msg)
			}
		}
		return nil
	}, "ok", "", nil, "两次同键调用返回同一对象"))

	// 3. 缺 deadline
	out = append(out, callUnary(m, "missing_deadline", nil, func(ctx context.Context, c ordersv1connect.OrderServiceClient) error {
		req := connect.NewRequest(&ordersv1.GetOrderRequest{OrderId: "ord-1"})
		applyHeaders(req, baseHeaders(map[string]string{"dubbox-deadline": "<DELETE>"}))
		_, err := c.GetOrder(ctx, req)
		return err
	}, "invalid_argument", "DUBBOX_DEADLINE_REQUIRED", nil, ""))

	// 4. 过期 deadline
	out = append(out, callUnary(m, "expired_deadline", nil, func(ctx context.Context, c ordersv1connect.OrderServiceClient) error {
		req := connect.NewRequest(&ordersv1.GetOrderRequest{OrderId: "ord-1"})
		past := strconv.FormatInt(time.Now().Add(-2*time.Second).UnixMilli(), 10)
		applyHeaders(req, baseHeaders(map[string]string{"dubbox-deadline": past}))
		_, err := c.GetOrder(ctx, req)
		return err
	}, "deadline_exceeded", "DUBBOX_DEADLINE_EXPIRED", nil, ""))

	// 5. 未知 dubbox-* 头
	out = append(out, callUnary(m, "unknown_dubbox_header", nil, func(ctx context.Context, c ordersv1connect.OrderServiceClient) error {
		req := connect.NewRequest(&ordersv1.GetOrderRequest{OrderId: "ord-1"})
		applyHeaders(req, baseHeaders(map[string]string{"dubbox-routing-hint": "canary"}))
		_, err := c.GetOrder(ctx, req)
		return err
	}, "invalid_argument", "DUBBOX_UNKNOWN_HEADER", nil, ""))

	// 6. 客户端伪造 principal
	out = append(out, callUnary(m, "client_supplied_principal", nil, func(ctx context.Context, c ordersv1connect.OrderServiceClient) error {
		req := connect.NewRequest(&ordersv1.GetOrderRequest{OrderId: "ord-1"})
		applyHeaders(req, baseHeaders(map[string]string{"dubbox-principal": "spiffe://evil/ns/default/sa/admin"}))
		_, err := c.GetOrder(ctx, req)
		return err
	}, "permission_denied", "DUBBOX_PRINCIPAL_CLIENT_SUPPLIED", nil, ""))

	// 7. schema-hash 不匹配
	out = append(out, callUnary(m, "schema_hash_mismatch", nil, func(ctx context.Context, c ordersv1connect.OrderServiceClient) error {
		req := connect.NewRequest(&ordersv1.GetOrderRequest{OrderId: "ord-1"})
		applyHeaders(req, baseHeaders(map[string]string{"dubbox-schema-hash": strings.Repeat("0", 64)}))
		_, err := c.GetOrder(ctx, req)
		return err
	}, "invalid_argument", "DUBBOX_SCHEMA_MISMATCH", nil, ""))

	// 8. 写方法缺幂等键
	out = append(out, callUnary(m, "write_missing_idempotency_key", nil, func(ctx context.Context, c ordersv1connect.OrderServiceClient) error {
		req := connect.NewRequest(&ordersv1.CreateOrderRequest{OrderId: "ord-x", Sku: "sku-1", Qty: 1})
		applyHeaders(req, baseHeaders(nil))
		_, err := c.CreateOrder(ctx, req)
		return err
	}, "invalid_argument", "DUBBOX_IDEMPOTENCY_KEY_REQUIRED", nil, ""))

	// 9. 扩展码：POLICY_DENIED
	out = append(out, callUnary(m, "error_policy_denied", nil, func(ctx context.Context, c ordersv1connect.OrderServiceClient) error {
		req := connect.NewRequest(&ordersv1.FailRequest{GrpcCode: 7, DubboxCode: "DUBBOX_POLICY_DENIED", Message: "region not allowed"})
		applyHeaders(req, baseHeaders(nil))
		_, err := c.Fail(ctx, req)
		return err
	}, "permission_denied", "DUBBOX_POLICY_DENIED", map[string]string{"policy_id": "pol-deny-1"}, ""))

	// 10. 扩展码：BUDGET_EXHAUSTED
	out = append(out, callUnary(m, "error_budget_exhausted", nil, func(ctx context.Context, c ordersv1connect.OrderServiceClient) error {
		req := connect.NewRequest(&ordersv1.FailRequest{GrpcCode: 8, DubboxCode: "DUBBOX_BUDGET_EXHAUSTED", Message: "budget exceeded"})
		applyHeaders(req, baseHeaders(nil))
		_, err := c.Fail(ctx, req)
		return err
	}, "resource_exhausted", "DUBBOX_BUDGET_EXHAUSTED", map[string]string{"scope": "calls", "limit": "20"}, ""))

	// 11. 原生 gRPC 状态码透传
	out = append(out, callUnary(m, "error_grpc_code_passthrough", nil, func(ctx context.Context, c ordersv1connect.OrderServiceClient) error {
		req := connect.NewRequest(&ordersv1.FailRequest{GrpcCode: 14, Message: "upstream unavailable"})
		applyHeaders(req, baseHeaders(nil))
		_, err := c.Fail(ctx, req)
		return err
	}, "unavailable", "DUBBOX_SIMULATED", nil, ""))

	// 12. server-stream
	ss := Result{Case: "server_stream_ok", Target: m.target, Protocol: m.protocol(), Expected: "ok (3 msgs)", Note: "信封头在流上存活"}
	start := time.Now()
	{
		ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
		req := connect.NewRequest(&ordersv1.WatchRequest{OrderId: "ord-1", Count: 3})
		applyHeaders(req, baseHeaders(nil))
		stream, err := newClient(m).WatchOrders(ctx, req)
		n := 0
		if err == nil {
			for stream.Receive() {
				n++
			}
			err = stream.Err()
		}
		code, reason, _ := inspect(err)
		if err == io.EOF {
			code = "ok"
		}
		ss.Got = fmt.Sprintf("%s (%d msgs)", joinCode(code, reason), n)
		ss.Pass = code == "ok" && n == 3
		ss.Elapsed = time.Since(start).Round(time.Millisecond).String()
		cancel()
	}
	out = append(out, ss)

	// 13. bidi（Connect 协议与 gRPC-Web 不支持 bidi，跳过）
	if !m.isConnect && !m.web {
		bi := Result{Case: "bidi_chat_ok", Target: m.target, Protocol: m.protocol(), Expected: "ok (3 echoes)", Note: "双向流上信封头与 deadline 生效"}
		start := time.Now()
		ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
		st := newClient(m).Chat(ctx)
		for k, vs := range baseHeaders(nil) {
			for _, v := range vs {
				st.RequestHeader().Set(k, v)
			}
		}
		ok := true
		var detail string
		for i := 0; i < 3; i++ {
			if err := st.Send(&ordersv1.ChatMessage{Text: "hi-" + strconv.Itoa(i)}); err != nil {
				ok, detail = false, "send: "+err.Error()
				break
			}
			msg, err := st.Receive()
			if err != nil {
				ok, detail = false, "recv: "+err.Error()
				break
			}
			if msg.Text != "echo:hi-"+strconv.Itoa(i) {
				ok, detail = false, "unexpected: "+msg.Text
				break
			}
		}
		_ = st.CloseRequest()
		var endErr error
		for {
			_, err := st.Receive()
			if err != nil {
				endErr = err
				break
			}
		}
		code, reason := "ok", ""
		if endErr != nil && !errors.Is(endErr, io.EOF) {
			code, reason, _ = inspect(endErr)
			detail = "enderr: " + endErr.Error()
			ok = false
		}
		bi.Got = joinCode(code, reason)
		bi.Pass = ok && code == "ok"
		bi.Note = strings.TrimSpace(bi.Note + " " + detail)
		bi.Elapsed = time.Since(start).Round(time.Millisecond).String()
		cancel()
		out = append(out, bi)
	}
	return out
}

func main() {
	flag.Parse()
	grpcHash := schema.OrdersV1()
	_ = grpcHash
	modes := []mode{
		{name: "grpc-go  <- connect-go(gRPC)", target: "grpc-go:50051", baseURL: "http://" + *grpcAddr, opts: []connect.ClientOption{connect.WithGRPC()}},
		{name: "connect-go <- connect-go(gRPC)", target: "connect-go:50052", baseURL: "http://" + *connectAddr, opts: []connect.ClientOption{connect.WithGRPC()}},
		{name: "connect-go <- connect-go(Connect+JSON)", target: "connect-go:50052", baseURL: "http://" + *connectAddr, opts: []connect.ClientOption{connect.WithProtoJSON()}, isConnect: true},
		{name: "connect-go <- connect-go(gRPC-Web)", target: "connect-go:50052", baseURL: "http://" + *connectAddr, opts: []connect.ClientOption{connect.WithGRPCWeb()}, web: true},
	}
	var results []Result
	var wg sync.WaitGroup
	var mu sync.Mutex
	for _, m := range modes {
		wg.Add(1)
		go func(m mode) {
			defer wg.Done()
			rs := runSuite(m, nil)
			for i := range rs {
				rs[i].Target = m.name
			}
			mu.Lock()
			results = append(results, rs...)
			mu.Unlock()
		}(m)
	}
	wg.Wait()

	_ = os.MkdirAll(*outDir, 0o755)
	allPass := true
	passN := 0
	for _, r := range results {
		if !r.Pass {
			allPass = false
		} else {
			passN++
		}
	}
	summary := map[string]any{
		"generated_at": time.Now().Format(time.RFC3339),
		"schema_hash":  schema.OrdersV1(),
		"total":        len(results),
		"passed":       passN,
		"all_pass":     allPass,
		"results":      results,
	}
	b, _ := json.MarshalIndent(summary, "", "  ")
	_ = os.WriteFile(filepath.Join(*outDir, "probe-output.json"), b, 0o644)

	var sb strings.Builder
	sb.WriteString("| 目标 ← 客户端 | 协议 | 用例 | 期望 | 实际 | 结果 |\n|---|---|---|---|---|---|\n")
	for _, r := range results {
		mark := "PASS"
		if !r.Pass {
			mark = "**FAIL**"
		}
		sb.WriteString(fmt.Sprintf("| %s | %s | %s | %s | %s | %s |\n", r.Target, r.Protocol, r.Case, r.Expected, r.Got, mark))
	}
	_ = os.WriteFile(filepath.Join(*outDir, "probe-table.md"), []byte(sb.String()), 0o644)

	fmt.Printf("total=%d passed=%d all_pass=%v\n", len(results), passN, allPass)
	for _, r := range results {
		if !r.Pass {
			fmt.Printf("FAIL %s [%s/%s] expected=%s got=%s note=%s\n", r.Case, r.Target, r.Protocol, r.Expected, r.Got, r.Note)
		}
	}
	if !allPass {
		os.Exit(1)
	}
}
