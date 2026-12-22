// server 同时启动两个端口：
//   - :50051 grpc-go（参考 gRPC 服务端，只讲 gRPC 协议）
//   - :50052 connect-go handler（同一服务同时讲 gRPC / Connect / gRPC-Web）
//
// 两个端口使用同一套信封校验逻辑：证明信封就是标准 HTTP 头，与协议形态无关。
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"sort"
	"strings"
	"sync/atomic"
	"time"

	"google.golang.org/genproto/googleapis/rpc/errdetails"
	"google.golang.org/grpc/status"

	"connectrpc.com/connect"
	"golang.org/x/net/http2"
	"golang.org/x/net/http2/h2c"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"

	ordersv1 "dubbox.local/experiments/e1/gen/ordersv1"
	ordersv1connect "dubbox.local/experiments/e1/gen/ordersv1connect"
	"dubbox.local/experiments/e1/internal/envelope"
	"dubbox.local/experiments/e1/internal/schema"
	"dubbox.local/experiments/e1/internal/service"
)

var (
	grpcAddr    = flag.String("grpc", "127.0.0.1:50051", "grpc-go listen address")
	connectAddr = flag.String("connect", "127.0.0.1:50052", "connect-go (all protocols) listen address")
	reqSeq      atomic.Int64
)

type grpcAdapter struct {
	ordersv1.UnimplementedOrderServiceServer
	core *service.Core
}

func (g *grpcAdapter) GetOrder(ctx context.Context, req *ordersv1.GetOrderRequest) (*ordersv1.Order, error) {
	return g.core.GetOrder(req.OrderId)
}

func (g *grpcAdapter) CreateOrder(ctx context.Context, req *ordersv1.CreateOrderRequest) (*ordersv1.Order, error) {
	env, ok := envelope.FromContext(ctx)
	if !ok {
		return nil, envelope.Fail(codes.Internal, "DUBBOX_ENVELOPE_MISSING", "envelope missing in context", nil)
	}
	return g.core.CreateOrder(req.OrderId, req.Sku, req.Qty, env.IdempotencyKey)
}

func (g *grpcAdapter) WatchOrders(req *ordersv1.WatchRequest, stream grpc.ServerStreamingServer[ordersv1.Order]) error {
	for _, o := range g.core.WatchOrders(req.OrderId, req.Count) {
		if err := stream.Context().Err(); err != nil {
			return envelope.Fail(codes.DeadlineExceeded, "DUBBOX_DEADLINE_EXCEEDED", err.Error(), nil)
		}
		if err := stream.Send(o); err != nil {
			return err
		}
	}
	return nil
}

func (g *grpcAdapter) Chat(stream grpc.BidiStreamingServer[ordersv1.ChatMessage, ordersv1.ChatMessage]) error {
	return chatLoop(stream.Context(), stream.Recv, stream.Send)
}

func (g *grpcAdapter) Fail(ctx context.Context, req *ordersv1.FailRequest) (*ordersv1.Order, error) {
	return nil, g.core.Fail(req.GrpcCode, req.DubboxCode, req.Message)
}

// chatLoop 被 gRPC 与 Connect 的 bidi 适配器共用。
func chatLoop(ctx context.Context, recv func() (*ordersv1.ChatMessage, error), send func(*ordersv1.ChatMessage) error) error {
	for {
		in, err := recv()
		if err != nil {
			if strings.Contains(err.Error(), "EOF") {
				return nil
			}
			return err
		}
		if err := send(&ordersv1.ChatMessage{Text: "echo:" + in.Text}); err != nil {
			return err
		}
		if ctx.Err() != nil {
			return envelope.Fail(codes.DeadlineExceeded, "DUBBOX_DEADLINE_EXCEEDED", ctx.Err().Error(), nil)
		}
	}
}

func logEnvelope(port, proto string, env *envelope.Envelope, method string) {
	n := reqSeq.Add(1)
	left := time.Until(env.Deadline).Milliseconds()
	log.Printf("REQ#%d port=%s proto=%s method=%s version=%s tenant=%q idem=%q schema=%s deadline_in_ms=%d",
		n, port, proto, method, env.Version, env.Tenant, env.IdempotencyKey, short(env.SchemaHash), left)
}

func short(s string) string {
	if len(s) > 12 {
		return s[:12] + "..."
	}
	return s
}

// mdGetter 让 gRPC metadata 适配信封校验接口。
type mdGetter metadata.MD

func (m mdGetter) Get(k string) string {
	if vs := metadata.MD(m).Get(k); len(vs) > 0 {
		return vs[0]
	}
	return ""
}

func (m mdGetter) Keys() []string {
	out := make([]string, 0, len(m))
	for k := range m {
		out = append(out, strings.ToLower(k))
	}
	return out
}

func validateGRPC(port, proto string) (grpc.UnaryServerInterceptor, grpc.StreamServerInterceptor) {
	hash := schema.OrdersV1()
	unary := func(ctx context.Context, req any, info *grpc.UnaryServerInfo, handler grpc.UnaryHandler) (any, error) {
		md, _ := metadata.FromIncomingContext(ctx)
		mg := mdGetter(md)
		env, err := envelope.Validate(mg, mg.Keys, info.FullMethod, service.IsWrite(info.FullMethod), hash, time.Now())
		if err != nil {
			return nil, err
		}
		logEnvelope(port, proto, env, info.FullMethod)
		nctx, cancel := envelope.WithDeadline(ctx, env)
		defer cancel()
		return handler(envelope.WithContext(nctx, env), req)
	}
	stream := func(srv any, ss grpc.ServerStream, info *grpc.StreamServerInfo, handler grpc.StreamHandler) error {
		ctx := ss.Context()
		md, _ := metadata.FromIncomingContext(ctx)
		mg := mdGetter(md)
		env, err := envelope.Validate(mg, mg.Keys, info.FullMethod, service.IsWrite(info.FullMethod), hash, time.Now())
		if err != nil {
			return err
		}
		logEnvelope(port, proto, env, info.FullMethod)
		nctx, cancel := envelope.WithDeadline(ctx, env)
		defer cancel()
		return handler(srv, &wrappedStream{ServerStream: ss, ctx: envelope.WithContext(nctx, env)})
	}
	return unary, stream
}

type wrappedStream struct {
	grpc.ServerStream
	ctx context.Context
}

func (w *wrappedStream) Context() context.Context { return w.ctx }

// ---------- connect-go handler ----------

type connectAdapter struct {
	ordersv1connect.UnimplementedOrderServiceHandler
	core *service.Core
}

func (c *connectAdapter) GetOrder(ctx context.Context, req *connect.Request[ordersv1.GetOrderRequest]) (*connect.Response[ordersv1.Order], error) {
	o, err := c.core.GetOrder(req.Msg.OrderId)
	if err != nil {
		return nil, toConnectError(err)
	}
	return connect.NewResponse(o), nil
}

func (c *connectAdapter) CreateOrder(ctx context.Context, req *connect.Request[ordersv1.CreateOrderRequest]) (*connect.Response[ordersv1.Order], error) {
	env, ok := envelope.FromContext(ctx)
	if !ok {
		return nil, connect.NewError(connect.CodeInternal, errors.New("envelope missing in context"))
	}
	o, err := c.core.CreateOrder(req.Msg.OrderId, req.Msg.Sku, req.Msg.Qty, env.IdempotencyKey)
	if err != nil {
		return nil, toConnectError(err)
	}
	return connect.NewResponse(o), nil
}

func (c *connectAdapter) WatchOrders(ctx context.Context, req *connect.Request[ordersv1.WatchRequest], stream *connect.ServerStream[ordersv1.Order]) error {
	for _, o := range c.core.WatchOrders(req.Msg.OrderId, req.Msg.Count) {
		if err := ctx.Err(); err != nil {
			return connect.NewError(connect.CodeDeadlineExceeded, err)
		}
		if err := stream.Send(o); err != nil {
			return toConnectError(err)
		}
	}
	return nil
}

func (c *connectAdapter) Chat(ctx context.Context, stream *connect.BidiStream[ordersv1.ChatMessage, ordersv1.ChatMessage]) error {
	return toConnectError(chatLoop(ctx, stream.Receive, stream.Send))
}

func (c *connectAdapter) Fail(ctx context.Context, req *connect.Request[ordersv1.FailRequest]) (*connect.Response[ordersv1.Order], error) {
	return nil, toConnectError(c.core.Fail(req.Msg.GrpcCode, req.Msg.DubboxCode, req.Msg.Message))
}

// toConnectError 把 gRPC status（含 ErrorInfo details）转换为 connect.Error，
// 保证同一份信封校验在 Connect / gRPC / gRPC-Web 三种协议上返回同构错误体。
func toConnectError(err error) error {
	if err == nil {
		return nil
	}
	var already *connect.Error
	if errors.As(err, &already) {
		return already
	}
	st, ok := status.FromError(err)
	if !ok {
		return connect.NewError(connect.CodeUnknown, err)
	}
	ce := connect.NewError(connect.Code(st.Code()), errors.New(st.Message()))
	for _, d := range st.Details() {
		if ei, ok := d.(*errdetails.ErrorInfo); ok {
			if det, derr := connect.NewErrorDetail(ei); derr == nil {
				ce.AddDetail(det)
			}
		}
	}
	return ce
}

func hdrKeys(h http.Header) []string {
	out := make([]string, 0, 8)
	for k := range h {
		lk := strings.ToLower(k)
		if strings.HasPrefix(lk, "dubbox-") {
			out = append(out, lk)
		}
	}
	sort.Strings(out)
	return out
}

func connectUnaryMW(port string) connect.UnaryInterceptorFunc {
	hash := schema.OrdersV1()
	return func(next connect.UnaryFunc) connect.UnaryFunc {
		return func(ctx context.Context, req connect.AnyRequest) (connect.AnyResponse, error) {
			h := req.Header()
			env, err := envelope.Validate(h, func() []string { return hdrKeys(h) }, req.Spec().Procedure, service.IsWrite(req.Spec().Procedure), hash, time.Now())
			if err != nil {
				return nil, toConnectError(err)
			}
			logEnvelope(port, "connect:"+req.Peer().Protocol, env, req.Spec().Procedure)
			nctx, cancel := envelope.WithDeadline(ctx, env)
			defer cancel()
			return next(envelope.WithContext(nctx, env), req)
		}
	}
}

func connectStreamMW(port string) connect.Interceptor {
	hash := schema.OrdersV1()
	return &streamMW{port: port, hash: hash}
}

type streamMW struct {
	port string
	hash string
}

func (m *streamMW) WrapUnary(next connect.UnaryFunc) connect.UnaryFunc { return next }

func (m *streamMW) WrapStreamingClient(next connect.StreamingClientFunc) connect.StreamingClientFunc {
	return next
}

func (m *streamMW) WrapStreamingHandler(next connect.StreamingHandlerFunc) connect.StreamingHandlerFunc {
	return func(ctx context.Context, conn connect.StreamingHandlerConn) error {
		h := conn.RequestHeader()
		env, err := envelope.Validate(h, func() []string { return hdrKeys(h) }, conn.Spec().Procedure, service.IsWrite(conn.Spec().Procedure), m.hash, time.Now())
		if err != nil {
			return toConnectError(err)
		}
		logEnvelope(m.port, "connect-stream:"+conn.Peer().Protocol, env, conn.Spec().Procedure)
		nctx, cancel := envelope.WithDeadline(ctx, env)
		defer cancel()
		return next(envelope.WithContext(nctx, env), conn)
	}
}

func main() {
	flag.Parse()
	log.SetFlags(log.Ltime | log.Lmicroseconds)
	core := service.New()

	// :50051 grpc-go
	unary, stream := validateGRPC(*grpcAddr, "grpc")
	gs := grpc.NewServer(grpc.UnaryInterceptor(unary), grpc.StreamInterceptor(stream))
	ordersv1.RegisterOrderServiceServer(gs, &grpcAdapter{core: core})
	gl, err := net.Listen("tcp", *grpcAddr)
	if err != nil {
		log.Fatalf("listen %s: %v", *grpcAddr, err)
	}
	go func() {
		if err := gs.Serve(gl); err != nil {
			log.Fatalf("grpc serve: %v", err)
		}
	}()

	// :50052 connect-go（gRPC + Connect + gRPC-Web，h2c）
	path, handler := ordersv1connect.NewOrderServiceHandler(&connectAdapter{core: core},
		connect.WithInterceptors(connect.UnaryInterceptorFunc(connectUnaryMW(*connectAddr)), connectStreamMW(*connectAddr)),
	)
	mux := http.NewServeMux()
	mux.Handle(path, handler)
	hs := &http.Server{Addr: *connectAddr, Handler: h2c.NewHandler(mux, &http2.Server{})}
	cl, err := net.Listen("tcp", *connectAddr)
	if err != nil {
		log.Fatalf("listen %s: %v", *connectAddr, err)
	}
	go func() {
		if err := hs.Serve(cl); err != nil {
			log.Fatalf("connect serve: %v", err)
		}
	}()

	fmt.Fprintf(os.Stdout, "READY grpc=%s connect=%s schema_hash=%s\n", *grpcAddr, *connectAddr, schema.OrdersV1())
	os.Stdout.Sync()
	select {}
}
