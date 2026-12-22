// mcp 是 MCP（Model Context Protocol）stdio 服务端：tools 列表来自 proto 生成的 mcp-tools.json，
// tools/call 把参数映射为 Dubbox 调用（连接信封 + dubbox-budget），错误体原样（机器可读）返回给模型宿主。
package main

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"net"
	"net/http"
	"os"
	"strings"
	"time"

	"connectrpc.com/connect"
	"golang.org/x/net/http2"
	"google.golang.org/genproto/googleapis/rpc/errdetails"
	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/reflect/protodesc"

	ordersv1 "dubbox.local/experiments/e1/gen/ordersv1"
	ordersv1connect "dubbox.local/experiments/e1/gen/ordersv1connect"
)

type rpcReq struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id,omitempty"`
	Method  string          `json:"method"`
	Params  json.RawMessage `json:"params,omitempty"`
}

type rpcResp struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id,omitempty"`
	Result  any             `json:"result,omitempty"`
	Error   *rpcErr         `json:"error,omitempty"`
}

type rpcErr struct {
	Code    int    `json:"code"`
	Message string `json:"message"`
}

type toolDef struct {
	Name        string         `json:"name"`
	Method      string         `json:"x-dubbox-method"`
	Description string         `json:"description"`
	InputSchema map[string]any `json:"inputSchema"`
}

type toolsFile struct {
	Tools []toolDef `json:"tools"`
}

var (
	client      ordersv1connect.OrderServiceClient
	budgetToken string
	intent      string
	schemaHash  string
	toolBy      = map[string]toolDef{}
)

func main() {
	server := flag.String("server", "127.0.0.1:50081", "dubbox server addr (h2c)")
	toolsPath := flag.String("tools", "results/mcp-tools.json", "generated MCP tools JSON (from proto)")
	budgetFlag := flag.String("budget", "", "dubbox-budget token issued by control plane")
	intentFlag := flag.String("intent", "mcp-session", "dubbox-intent value")
	flag.Parse()
	budgetToken, intent = *budgetFlag, *intentFlag

	schemaHash = computeHash()
	b, err := os.ReadFile(*toolsPath)
	if err != nil {
		fmt.Fprintln(os.Stderr, "read tools:", err)
		os.Exit(1)
	}
	var tf toolsFile
	if err := json.Unmarshal(b, &tf); err != nil {
		fmt.Fprintln(os.Stderr, "parse tools:", err)
		os.Exit(1)
	}
	for _, t := range tf.Tools {
		toolBy[t.Name] = t
	}

	hc := &http.Client{Transport: h2cTransport()}
	client = ordersv1connect.NewOrderServiceClient(hc, "http://"+*server, connect.WithGRPC())

	sc := bufio.NewScanner(os.Stdin)
	sc.Buffer(make([]byte, 1024*1024), 4*1024*1024)
	w := bufio.NewWriter(os.Stdout)
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if line == "" {
			continue
		}
		var req rpcReq
		if err := json.Unmarshal([]byte(line), &req); err != nil {
			write(w, rpcResp{JSONRPC: "2.0", Error: &rpcErr{Code: -32700, Message: "parse error"}})
			continue
		}
		if len(req.ID) == 0 { // notification
			continue
		}
		resp := handle(req)
		write(w, resp)
	}
}

func write(w *bufio.Writer, resp rpcResp) {
	resp.JSONRPC = "2.0"
	b, _ := json.Marshal(resp)
	_, _ = w.Write(b)
	_ = w.WriteByte('\n')
	_ = w.Flush()
}

func handle(req rpcReq) rpcResp {
	switch req.Method {
	case "initialize":
		var p struct {
			ProtocolVersion string `json:"protocolVersion"`
		}
		_ = json.Unmarshal(req.Params, &p)
		v := p.ProtocolVersion
		if v == "" {
			v = "2025-06-18"
		}
		fmt.Fprintf(os.Stderr, "[mcp] initialize protocol=%s\n", v)
		return rpcResp{ID: req.ID, Result: map[string]any{
			"protocolVersion": v,
			"capabilities":    map[string]any{"tools": map[string]any{"listChanged": false}},
			"serverInfo":      map[string]any{"name": "dubbox-shop-mcp", "version": "0.1.0"},
		}}
	case "ping":
		return rpcResp{ID: req.ID, Result: map[string]any{}}
	case "tools/list":
		tools := make([]map[string]any, 0, len(toolBy))
		for _, t := range toolBy {
			tools = append(tools, map[string]any{
				"name":        t.Name,
				"description": t.Description,
				"inputSchema": t.InputSchema,
			})
		}
		return rpcResp{ID: req.ID, Result: map[string]any{"tools": tools}}
	case "tools/call":
		var p struct {
			Name      string          `json:"name"`
			Arguments json.RawMessage `json:"arguments"`
		}
		if err := json.Unmarshal(req.Params, &p); err != nil {
			return rpcResp{ID: req.ID, Error: &rpcErr{Code: -32602, Message: "invalid params"}}
		}
		res, err := callTool(p.Name, p.Arguments)
		if err != nil {
			return rpcResp{ID: req.ID, Error: &rpcErr{Code: -32603, Message: err.Error()}}
		}
		return rpcResp{ID: req.ID, Result: res}
	default:
		return rpcResp{ID: req.ID, Error: &rpcErr{Code: -32601, Message: "method not found: " + req.Method}}
	}
}

func baseHeaders() http.Header {
	h := http.Header{}
	h.Set("dubbox-version", "1")
	h.Set("dubbox-deadline", fmt.Sprintf("%d", time.Now().Add(5*time.Second).UnixMilli()))
	h.Set("dubbox-schema-hash", schemaHash)
	h.Set("dubbox-budget", budgetToken)
	h.Set("dubbox-intent", intent)
	h.Set("dubbox-tenant", "acme")
	return h
}

func apply(req interface{ Header() http.Header }, h http.Header) {
	for k, vs := range h {
		for _, v := range vs {
			req.Header().Set(k, v)
		}
	}
}

// callTool 把工具名经生成的 method 映射为类型化调用；返回 MCP content 结构。
func callTool(name string, args json.RawMessage) (map[string]any, error) {
	td, ok := toolBy[name]
	if !ok {
		return toolError("UNKNOWN_TOOL", "no such tool: "+name, nil), nil
	}
	if len(args) == 0 {
		args = json.RawMessage("{}")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	switch td.Method {
	case "/shop.v1.OrderService/GetOrder":
		m := &ordersv1.GetOrderRequest{}
		if err := protojson.Unmarshal(args, m); err != nil {
			return toolError("INVALID_ARGS", err.Error(), nil), nil
		}
		req := connect.NewRequest(m)
		apply(req, baseHeaders())
		resp, err := client.GetOrder(ctx, req)
		if err != nil {
			return toolErrFromConnect(err), nil
		}
		return toolOK(resp.Msg), nil
	case "/shop.v1.OrderService/CreateOrder":
		m := &ordersv1.CreateOrderRequest{}
		if err := protojson.Unmarshal(args, m); err != nil {
			return toolError("INVALID_ARGS", err.Error(), nil), nil
		}
		req := connect.NewRequest(m)
		h := baseHeaders()
		h.Set("dubbox-idempotency-key", newIdemKey())
		apply(req, h)
		resp, err := client.CreateOrder(ctx, req)
		if err != nil {
			return toolErrFromConnect(err), nil
		}
		return toolOK(resp.Msg), nil
	case "/shop.v1.OrderService/Fail":
		m := &ordersv1.FailRequest{}
		if err := protojson.Unmarshal(args, m); err != nil {
			return toolError("INVALID_ARGS", err.Error(), nil), nil
		}
		req := connect.NewRequest(m)
		apply(req, baseHeaders())
		resp, err := client.Fail(ctx, req)
		if err != nil {
			return toolErrFromConnect(err), nil
		}
		return toolOK(resp.Msg), nil
	default:
		return toolError("UNSUPPORTED_METHOD", "method not callable as tool: "+td.Method, nil), nil
	}
}

func newIdemKey() string {
	b := make([]byte, 12)
	_, _ = rand.Read(b)
	return "mcp-" + hex.EncodeToString(b)
}

func toolOK(m proto.Message) map[string]any {
	b, _ := protojson.MarshalOptions{EmitUnpopulated: false}.Marshal(m)
	return map[string]any{
		"content": []map[string]any{{"type": "text", "text": string(b)}},
		"isError": false,
	}
}

// toolError 返回机器可读错误体（给模型看「下一步能做什么」）。
func toolError(code, msg string, details map[string]string) map[string]any {
	payload := map[string]any{"code": code, "message": msg, "retryable": code == "DUBBOX_BUDGET_EXHAUSTED"}
	if details != nil {
		payload["details"] = details
	}
	b, _ := json.Marshal(payload)
	return map[string]any{
		"content": []map[string]any{{"type": "text", "text": string(b)}},
		"isError": true,
	}
}

func toolErrFromConnect(err error) map[string]any {
	var ce *connect.Error
	if !errors.As(err, &ce) {
		return toolError("INTERNAL", err.Error(), nil)
	}
	payload := map[string]any{
		"code":    "DUBBOX_ERROR",
		"message": ce.Message(),
		"grpc":    ce.Code().String(),
	}
	for _, d := range ce.Details() {
		v, derr := d.Value()
		if derr != nil {
			continue
		}
		if ei, ok := v.(*errdetails.ErrorInfo); ok {
			payload["code"] = ei.Reason
			payload["details"] = ei.Metadata
			payload["retryable"] = false // 预算超限不自动重试（retry_after_ms 仅表示策略可恢复窗口）
			if ei.Reason == "DUBBOX_BUDGET_EXHAUSTED" {
				payload["fix_hint"] = "Do not retry this call; report the budget limit to the user or request a new budget token from the control plane."
			}
		}
	}
	b, _ := json.Marshal(payload)
	return map[string]any{
		"content": []map[string]any{{"type": "text", "text": string(b)}},
		"isError": true,
	}
}

func computeHash() string {
	fdp := protodesc.ToFileDescriptorProto(ordersv1.File_orders_v1_orders_proto)
	b, err := proto.MarshalOptions{Deterministic: true}.Marshal(fdp)
	if err != nil {
		panic(err)
	}
	s := sha256.Sum256(b)
	return hex.EncodeToString(s[:])
}

// h2cTransport 是最小明文 HTTP/2 Transport（prior knowledge），供 gRPC 协议客户端使用。
func h2cTransport() http.RoundTripper {
	return &http2.Transport{
		AllowHTTP: true,
		DialTLSContext: func(ctx context.Context, network, addr string, cfg *tls.Config) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, network, addr)
		},
	}
}
