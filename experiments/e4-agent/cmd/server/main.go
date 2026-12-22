// server 是 E4 的数据面：connect-go 服务端（gRPC 协议），对每次调用校验调用信封与 dubbox-budget 预算，
// 超限返回 RESOURCE_EXHAUSTED + ErrorInfo{Reason:DUBBOX_BUDGET_EXHAUSTED, scope/limit/retry_after_ms}。
package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"flag"
	"log"
	"net"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"connectrpc.com/connect"
	"golang.org/x/net/http2"
	"golang.org/x/net/http2/h2c"
	"google.golang.org/genproto/googleapis/rpc/errdetails"
	"google.golang.org/grpc/codes"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/reflect/protodesc"

	ordersv1 "dubbox.local/experiments/e1/gen/ordersv1"
	ordersv1connect "dubbox.local/experiments/e1/gen/ordersv1connect"
	"dubbox.local/experiments/e4/internal/budget"
)

var schemaHash = computeHash()

func computeHash() string {
	fdp := protodesc.ToFileDescriptorProto(ordersv1.File_orders_v1_orders_proto)
	b, err := proto.MarshalOptions{Deterministic: true}.Marshal(fdp)
	if err != nil {
		panic(err)
	}
	s := sha256.Sum256(b)
	return hex.EncodeToString(s[:])
}

type core struct {
	mu       sync.Mutex
	orders   map[string]*ordersv1.Order
	idem     map[string]*ordersv1.Order
	creates  int
	calls    atomic.Int64
	rejected atomic.Int64
}

func newCore() *core {
	c := &core{orders: map[string]*ordersv1.Order{}, idem: map[string]*ordersv1.Order{}}
	c.orders["ord-1"] = &ordersv1.Order{OrderId: "ord-1", Sku: "sku-1", Qty: 2, Status: "PAID"}
	return c
}

func (c *core) get(id string) *ordersv1.Order {
	c.mu.Lock()
	defer c.mu.Unlock()
	if o, ok := c.orders[id]; ok {
		return &ordersv1.Order{OrderId: o.OrderId, Sku: o.Sku, Qty: o.Qty, Status: o.Status}
	}
	return &ordersv1.Order{OrderId: id, Status: "NOT_FOUND"}
}

func (c *core) create(id, sku string, qty int32, idem string) *ordersv1.Order {
	c.mu.Lock()
	defer c.mu.Unlock()
	if o, ok := c.idem[idem]; ok {
		return &ordersv1.Order{OrderId: o.OrderId, Sku: o.Sku, Qty: o.Qty, Status: o.Status}
	}
	c.creates++
	o := &ordersv1.Order{OrderId: id, Sku: sku, Qty: qty, Status: "CREATED#" + itoa(c.creates)}
	c.orders[id] = o
	c.idem[idem] = o
	return &ordersv1.Order{OrderId: o.OrderId, Sku: o.Sku, Qty: o.Qty, Status: o.Status}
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

type handler struct {
	ordersv1connect.UnimplementedOrderServiceHandler
	core    *core
	tracker *budget.Tracker
}

func header(h http.Header, k string) string { return strings.TrimSpace(h.Get(k)) }

// guard 校验信封必需头 + 预算扣减；失败返回 connect 错误（带 ErrorInfo details）。
func (h *handler) guard(ctx context.Context, hdr http.Header, procedure string, nbytes int) error {
	if header(hdr, "dubbox-version") != "1" {
		return errWith(codes.InvalidArgument, "DUBBOX_VERSION_REQUIRED", "dubbox-version: 1 is required", nil)
	}
	d, err := parseInt64(header(hdr, "dubbox-deadline"))
	if err != nil {
		return errWith(codes.InvalidArgument, "DUBBOX_DEADLINE_REQUIRED", "dubbox-deadline (unix ms) is required", nil)
	}
	if time.Now().UnixMilli() > d {
		return errWith(codes.DeadlineExceeded, "DUBBOX_DEADLINE_EXPIRED", "deadline already passed", nil)
	}
	if header(hdr, "dubbox-schema-hash") != schemaHash {
		return errWith(codes.InvalidArgument, "DUBBOX_SCHEMA_MISMATCH", "schema-hash mismatch", map[string]string{"expected_hash": schemaHash})
	}
	token := header(hdr, "dubbox-budget")
	if token == "" {
		return errWith(codes.InvalidArgument, "DUBBOX_BUDGET_REQUIRED", "Agent calls require dubbox-budget token", nil)
	}
	tok, perr := h.tracker.Consume(token, int64(nbytes))
	if perr != nil {
		var ex *budget.Exhausted
		if errors.As(perr, &ex) {
			h.core.rejected.Add(1)
			log.Printf("BUDGET_EXHAUSTED token=%s scope=%s limit=%d procedure=%s intent=%q", tok.ID, ex.Scope, ex.Limit, procedure, header(hdr, "dubbox-intent"))
			return errWith(codes.ResourceExhausted, "DUBBOX_BUDGET_EXHAUSTED", ex.Message, map[string]string{
				"scope": ex.Scope, "limit": itoa64(ex.Limit), "retry_after_ms": ex.RetryAfterMs,
				"policy_id": "budget:" + tok.ID,
			})
		}
		return errWith(codes.PermissionDenied, "DUBBOX_BUDGET_INVALID", perr.Error(), nil)
	}
	n := h.core.calls.Add(1)
	log.Printf("CALL#%d procedure=%s token=%s intent=%q size=%d", n, procedure, tok.ID, header(hdr, "dubbox-intent"), nbytes)
	return nil
}

func parseInt64(s string) (int64, error) {
	var v int64
	if s == "" {
		return 0, errors.New("empty")
	}
	for _, r := range s {
		if r < '0' || r > '9' {
			return 0, errors.New("not a number")
		}
		v = v*10 + int64(r-'0')
	}
	return v, nil
}

func itoa64(v int64) string {
	if v == 0 {
		return "0"
	}
	neg := v < 0
	if neg {
		v = -v
	}
	var b []byte
	for v > 0 {
		b = append([]byte{byte('0' + v%10)}, b...)
		v /= 10
	}
	if neg {
		b = append([]byte{'-'}, b...)
	}
	return string(b)
}

func errWith(code codes.Code, reason, msg string, md map[string]string) error {
	ce := connect.NewError(connect.Code(code), errors.New(msg))
	det, derr := connect.NewErrorDetail(&errdetails.ErrorInfo{Reason: reason, Domain: "dubbox", Metadata: md})
	if derr == nil {
		ce.AddDetail(det)
	}
	return ce
}

func (h *handler) GetOrder(ctx context.Context, req *connect.Request[ordersv1.GetOrderRequest]) (*connect.Response[ordersv1.Order], error) {
	if err := h.guard(ctx, req.Header(), req.Spec().Procedure, proto.Size(req.Msg)); err != nil {
		return nil, err
	}
	return connect.NewResponse(h.core.get(req.Msg.OrderId)), nil
}

func (h *handler) CreateOrder(ctx context.Context, req *connect.Request[ordersv1.CreateOrderRequest]) (*connect.Response[ordersv1.Order], error) {
	if err := h.guard(ctx, req.Header(), req.Spec().Procedure, proto.Size(req.Msg)); err != nil {
		return nil, err
	}
	if header(req.Header(), "dubbox-idempotency-key") == "" {
		return nil, errWith(codes.InvalidArgument, "DUBBOX_IDEMPOTENCY_KEY_REQUIRED", "write method requires dubbox-idempotency-key", nil)
	}
	if req.Msg.Qty <= 0 {
		return nil, errWith(codes.InvalidArgument, "DUBBOX_INVALID_ARGUMENT", "qty must be > 0", map[string]string{"field": "qty"})
	}
	return connect.NewResponse(h.core.create(req.Msg.OrderId, req.Msg.Sku, req.Msg.Qty, header(req.Header(), "dubbox-idempotency-key"))), nil
}

func (h *handler) Fail(ctx context.Context, req *connect.Request[ordersv1.FailRequest]) (*connect.Response[ordersv1.Order], error) {
	if err := h.guard(ctx, req.Header(), req.Spec().Procedure, proto.Size(req.Msg)); err != nil {
		return nil, err
	}
	code := connect.CodeUnknown
	if req.Msg.GrpcCode >= 0 && req.Msg.GrpcCode <= 16 {
		code = connect.Code(req.Msg.GrpcCode)
	}
	reason := req.Msg.DubboxCode
	if reason == "" {
		reason = "DUBBOX_SIMULATED"
	}
	return nil, errWith(codes.Code(code), reason, req.Msg.Message, nil)
}

func main() {
	addr := flag.String("addr", "127.0.0.1:50081", "listen addr")
	secret := flag.String("secret", "dev-only-placeholder-secret", "budget HMAC secret (control plane shares it)")
	flag.Parse()
	log.SetFlags(log.Ltime | log.Lmicroseconds)

	path, h := ordersv1connect.NewOrderServiceHandler(&handler{core: newCore(), tracker: budget.NewTracker(*secret)})
	mux := http.NewServeMux()
	mux.Handle(path, h)
	hs := &http.Server{Handler: h2c.NewHandler(mux, &http2.Server{})}
	lis, err := net.Listen("tcp", *addr)
	if err != nil {
		log.Fatal(err)
	}
	go func() { _ = hs.Serve(lis) }()
	log.Printf("READY server=%s schema_hash=%s", *addr, schemaHash)
	select {}
}
