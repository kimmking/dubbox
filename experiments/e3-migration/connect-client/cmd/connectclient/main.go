// E3：用未改造的 connect-go 客户端（gRPC 协议 + 信封头）调用存量 Dubbo 3.3 Triple 服务。
// 同时验证：信封头对旧服务是普通 HTTP 头（不破坏兼容）、错误可映射到 gRPC 状态码、JSON 映射可被 curl 类客户端调用。
package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"crypto/tls"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"strings"
	"time"

	"connectrpc.com/connect"
	"golang.org/x/net/http2"
)

type rawMsg struct{ Data []byte }

type rawCodec struct{}

func (rawCodec) Name() string { return "proto" }
func (rawCodec) Marshal(v any) ([]byte, error) {
	m, ok := v.(*rawMsg)
	if !ok {
		return nil, fmt.Errorf("rawCodec: unexpected type %T", v)
	}
	return m.Data, nil
}
func (rawCodec) Unmarshal(data []byte, v any) error {
	m, ok := v.(*rawMsg)
	if !ok {
		return fmt.Errorf("rawCodec: unexpected type %T", v)
	}
	m.Data = append([]byte(nil), data...)
	return nil
}

func h2c() *http2.Transport {
	return &http2.Transport{
		AllowHTTP: true,
		DialTLSContext: func(ctx context.Context, network, addr string, cfg *tls.Config) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, network, addr)
		},
	}
}

func main() {
	addr := flag.String("addr", "127.0.0.1:50071", "Dubbo Triple address")
	protoPath := flag.String("proto", "../dubbo-server/src/main/proto/greet.proto", "proto file for schema-hash")
	out := flag.String("out", "../results/e3-result.json", "result JSON")
	flag.Parse()

	schemaHash := hashFile(*protoPath)
	base := "http://" + *addr
	client := connect.NewClient[rawMsg, rawMsg](
		&http.Client{Transport: h2c()},
		base+"/dubbox.e3.greet.Greeter/greet",
		connect.WithGRPC(),
		connect.WithCodec(rawCodec{}),
	)
	res := map[string]any{
		"generated_at": time.Now().Format(time.RFC3339),
		"addr":         *addr,
		"schema_hash":  schemaHash,
		"checks":       map[string]bool{},
	}
	checks := res["checks"].(map[string]bool)

	// T1: connect-go(gRPC) + Dubbox 信封头
	greetReq := encodeString(1, "dubbo-3.3.8")
	var replyMsg string
	{
		ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
		req := connect.NewRequest(&rawMsg{Data: greetReq})
		h := envelopeHeaders(schemaHash, true)
		for k, v := range h {
			req.Header().Set(k, v)
		}
		resp, err := client.CallUnary(ctx, req)
		cancel()
		if err != nil {
			res["t1_error"] = err.Error()
		} else {
			replyMsg = decodeStringField(resp.Msg.Data, 1)
		}
		res["t1_reply"] = replyMsg
		checks["greet_with_envelope_ok"] = err == nil && replyMsg == "hello,dubbo-3.3.8"
		res["envelope_headers_sent"] = keys(h)
	}

	// T2: 不带任何 Dubbox 信封头（模拟存量客户端；同时证明信封头只是普通 HTTP 头）
	{
		ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
		req := connect.NewRequest(&rawMsg{Data: greetReq})
		resp, err := client.CallUnary(ctx, req)
		cancel()
		if err == nil {
			res["t2_reply"] = decodeStringField(resp.Msg.Data, 1)
		} else {
			res["t2_error"] = err.Error()
		}
		checks["same_service_without_envelope_ok"] = err == nil && decodeStringField(resp.Msg.Data, 1) == "hello,dubbo-3.3.8"
	}

	// T3: fail 方法的错误体 → gRPC 状态码（直接看 HTTP/2 trailer）
	{
		failMsg := append(encodeString(1, "simulated-dubbo-error"), encodeVarintField(2, 7)...)
		st, trailers, body, err := rawGRPCUnary(base+"/dubbox.e3.greet.Greeter/fail", failMsg, envelopeHeaders(schemaHash, false))
		raw := map[string]any{"http_status": st, "grpc_status": trailers.Get("grpc-status"), "grpc_message": trailers.Get("grpc-message"), "body_bytes": len(body)}
		if err != nil {
			raw["transport_error"] = err.Error()
		}
		res["fail_raw"] = raw
		code := trailers.Get("grpc-status")
		msg := trailers.Get("grpc-message")
		checks["error_mapped_to_grpc_status"] = code != "" && code != "0" && msg != ""
		if code != "" {
			res["fail_grpc_code"] = code
			res["fail_grpc_code_name"] = grpcCodeName(code)
		}
	}

	// T4: 同一服务、JSON 映射形态（curl 可调）+ 同一套信封头
	{
		body := []byte(`{"name":"curl-client"}`)
		req, _ := http.NewRequest("POST", base+"/dubbox.e3.greet.Greeter/greet", bytes.NewReader(body))
		req.Header.Set("Content-Type", "application/json")
		for k, v := range envelopeHeaders(schemaHash, false) {
			req.Header.Set(k, v)
		}
		hc := &http.Client{Transport: &http.Transport{Proxy: nil}, Timeout: 8 * time.Second}
		resp, err := hc.Do(req)
		if err != nil {
			res["t4_error"] = err.Error()
		} else {
			b, _ := io.ReadAll(resp.Body)
			resp.Body.Close()
			res["t4_http_status"] = resp.StatusCode
			res["t4_body"] = string(b)
			checks["json_mapping_with_envelope_ok"] = resp.StatusCode == 200 && strings.Contains(string(b), "hello,curl-client")
		}
	}

	// T5: 错误 JSON 形态也可 curl 观察（若支持）
	{
		body := []byte(`{"reason":"simulated-dubbo-error"}`)
		req, _ := http.NewRequest("POST", base+"/dubbox.e3.greet.Greeter/fail", bytes.NewReader(body))
		req.Header.Set("Content-Type", "application/json")
		for k, v := range envelopeHeaders(schemaHash, false) {
			req.Header.Set(k, v)
		}
		hc := &http.Client{Transport: &http.Transport{Proxy: nil}, Timeout: 8 * time.Second}
		resp, err := hc.Do(req)
		if err == nil {
			b, _ := io.ReadAll(resp.Body)
			resp.Body.Close()
			res["t5_fail_json"] = map[string]any{"http_status": resp.StatusCode, "content_type": resp.Header.Get("Content-Type"), "body": string(b)}
		}
	}

	pass := true
	for _, v := range checks {
		if !v {
			pass = false
		}
	}
	res["pass"] = pass
	b, _ := json.MarshalIndent(res, "", "  ")
	_ = os.WriteFile(*out, b, 0o644)
	fmt.Println(string(b))
	if !pass {
		os.Exit(1)
	}
}

func envelopeHeaders(schemaHash string, withIdem bool) map[string]string {
	h := map[string]string{
		"dubbox-version":     "1",
		"dubbox-deadline":    fmt.Sprintf("%d", time.Now().Add(5*time.Second).UnixMilli()),
		"dubbox-schema-hash": schemaHash,
		"dubbox-tenant":      "acme",
		"dubbox-intent":      "e3-migration-check",
		"dubbox-retry-budget": "0.1",
	}
	if withIdem {
		h["dubbox-idempotency-key"] = "e3-greet-0001"
	}
	return h
}

func keys(m map[string]string) []string {
	out := make([]string, 0, len(m))
	for k := range m {
		out = append(out, k)
	}
	return out
}

func hashFile(path string) string {
	b, err := os.ReadFile(path)
	if err != nil {
		return ""
	}
	s := sha256.Sum256(b)
	return hex.EncodeToString(s[:])
}

// rawGRPCUnary 发一个标准 gRPC unary 请求（5 字节前缀 + 原始 protobuf），返回 HTTP 状态、trailer 与响应体。
func rawGRPCUnary(url string, msg []byte, headers map[string]string) (int, http.Header, []byte, error) {
	frame := make([]byte, 5+len(msg))
	binary.BigEndian.PutUint32(frame[1:5], uint32(len(msg)))
	copy(frame[5:], msg)
	req, err := http.NewRequest("POST", url, bytes.NewReader(frame))
	if err != nil {
		return 0, nil, nil, err
	}
	req.Header.Set("Content-Type", "application/grpc")
	req.Header.Set("TE", "trailers")
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	hc := &http.Client{Transport: h2c(), Timeout: 8 * time.Second}
	resp, err := hc.Do(req)
	if err != nil {
		return 0, nil, nil, err
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(resp.Body)
	// trailers-only 响应（如 Dubbo Triple 的错误）把 grpc-status/message 放在响应头里，先取 Trailer 再回落到 Header。
	tr := resp.Trailer.Clone()
	if tr == nil {
		tr = http.Header{}
	}
	for k, v := range resp.Header {
		if tr.Get(k) == "" {
			tr[k] = v
		}
	}
	return resp.StatusCode, tr, body, nil
}

func encodeString(field int, s string) []byte {
	var b []byte
	b = append(b, byte(field<<3|2))
	b = append(b, byte(len(s)))
	return append(b, s...)
}

func encodeVarintField(field int, v uint64) []byte {
	b := []byte{byte(field << 3)}
	for v >= 0x80 {
		b = append(b, byte(v)|0x80)
		v >>= 7
	}
	return append(b, byte(v))
}

func decodeStringField(b []byte, field int) string {
	for len(b) > 0 {
		tag := b[0]
		b = b[1:]
		fn, wt := int(tag>>3), tag&7
		switch wt {
		case 0:
			for len(b) > 0 && b[0]&0x80 != 0 {
				b = b[1:]
			}
			if len(b) > 0 {
				b = b[1:]
			}
		case 2:
			if len(b) == 0 {
				return ""
			}
			l := int(b[0])
			b = b[1:]
			if l > len(b) {
				return ""
			}
			if fn == field {
				return string(b[:l])
			}
			b = b[l:]
		default:
			return ""
		}
	}
	return ""
}

func grpcCodeName(code string) string {
	names := map[string]string{"0": "OK", "1": "CANCELLED", "2": "UNKNOWN", "3": "INVALID_ARGUMENT", "4": "DEADLINE_EXCEEDED",
		"5": "NOT_FOUND", "6": "ALREADY_EXISTS", "7": "PERMISSION_DENIED", "8": "RESOURCE_EXHAUSTED", "9": "FAILED_PRECONDITION",
		"10": "ABORTED", "11": "OUT_OF_RANGE", "12": "UNIMPLEMENTED", "13": "INTERNAL", "14": "UNAVAILABLE", "15": "DATA_LOSS", "16": "UNAUTHENTICATED"}
	if n, ok := names[code]; ok {
		return n
	}
	return "UNKNOWN(" + code + ")"
}

var _ = errors.Is
