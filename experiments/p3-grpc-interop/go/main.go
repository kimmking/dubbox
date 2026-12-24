// P3 主题 2/3 对端验证：真实 gRPC-Go 客户端对 H2Server（mTLS + gRPC 兼容 content-type）。
// 覆盖 256 KiB / 1 MiB / 4 MiB 的 unary、client-stream、server-stream、full-duplex 与 deadline。
// 用法：go run . <host> <port> <certsDir>
package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"fmt"
	"io"
	"os"
	"strconv"
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
)

const hash = "f68924144f6a6112383e0e3287dfb9452a591fde4f20353684e325eebef359cc"

// rawCodec：消息体按原始字节透传（与 Java 侧 raw Marshaller 同口径，不依赖 protobuf 生成代码）。
type rawCodec struct{}

func (rawCodec) Marshal(v any) ([]byte, error) {
	b, ok := v.(*[]byte)
	if !ok {
		return nil, fmt.Errorf("rawCodec: unsupported type %T", v)
	}
	return *b, nil
}

func (rawCodec) Unmarshal(data []byte, v any) error {
	p, ok := v.(*[]byte)
	if !ok {
		return fmt.Errorf("rawCodec: unsupported type %T", v)
	}
	*p = append((*p)[:0], data...)
	return nil
}

func (rawCodec) Name() string { return "proto" }

func payload(size, seed int) []byte {
	b := make([]byte, size)
	for i := range b {
		b[i] = byte(i*31 + seed)
	}
	return b
}

func envCtx() (context.Context, context.CancelFunc) {
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	ctx = metadata.AppendToOutgoingContext(ctx,
		"dubbox-version", "1",
		"dubbox-deadline", strconv.FormatInt(time.Now().Add(120*time.Second).UnixMilli(), 10),
		"dubbox-schema-hash", hash)
	return ctx, cancel
}

func fail(format string, a ...any) {
	fmt.Fprintf(os.Stderr, "FAIL "+format+"\n", a...)
	os.Exit(1)
}

func unary(conn *grpc.ClientConn, size int) {
	ctx, cancel := envCtx()
	defer cancel()
	req := payload(size, 1)
	var resp []byte
	t0 := time.Now()
	if err := conn.Invoke(ctx, "/Grpc/Echo", &req, &resp); err != nil {
		fail("grpc-go unary %d: %v", size, err)
	}
	if !bytes.Equal(req, resp) {
		fail("grpc-go unary %d echo mismatch: got %d bytes", size, len(resp))
	}
	fmt.Printf("PASS grpc-go unary %d bytes (%d ms)\n", size, time.Since(t0).Milliseconds())
}

func clientStream(conn *grpc.ClientConn, size int) {
	ctx, cancel := envCtx()
	defer cancel()
	stream, err := conn.NewStream(ctx, &grpc.StreamDesc{ClientStreams: true}, "/Grpc/Collect")
	if err != nil {
		fail("grpc-go client-stream open %d: %v", size, err)
	}
	parts := 4
	partSize := size / parts
	for i := 0; i < parts; i++ {
		m := payload(partSize, i)
		if err := stream.SendMsg(&m); err != nil {
			fail("grpc-go client-stream send %d: %v", size, err)
		}
	}
	if err := stream.CloseSend(); err != nil {
		fail("grpc-go client-stream close %d: %v", size, err)
	}
	var resp []byte
	if err := stream.RecvMsg(&resp); err != nil {
		fail("grpc-go client-stream recv %d: %v", size, err)
	}
	want := fmt.Sprintf("count=%d;bytes=%d", parts, partSize*parts)
	if string(resp) != want {
		fail("grpc-go client-stream %d aggregate=%q want %q", size, resp, want)
	}
	var extra []byte
	if err := stream.RecvMsg(&extra); err != io.EOF {
		fail("grpc-go client-stream %d expected EOF got %v", size, err)
	}
	fmt.Printf("PASS grpc-go client-stream %d bytes (%d messages)\n", size, parts)
}

func serverStream(conn *grpc.ClientConn, size int) {
	ctx, cancel := envCtx()
	defer cancel()
	stream, err := conn.NewStream(ctx, &grpc.StreamDesc{ServerStreams: true}, "/Grpc/ServerStream")
	if err != nil {
		fail("grpc-go server-stream open %d: %v", size, err)
	}
	req := payload(size, 2)
	if err := stream.SendMsg(&req); err != nil {
		fail("grpc-go server-stream send %d: %v", size, err)
	}
	if err := stream.CloseSend(); err != nil {
		fail("grpc-go server-stream close %d: %v", size, err)
	}
	n := 0
	for {
		var m []byte
		err := stream.RecvMsg(&m)
		if err == io.EOF {
			break
		}
		if err != nil {
			fail("grpc-go server-stream recv %d: %v", size, err)
		}
		if !bytes.Equal(m, req) {
			fail("grpc-go server-stream %d mismatch at %d: len=%d", size, n, len(m))
		}
		n++
	}
	if n != 3 {
		fail("grpc-go server-stream %d messages=%d want 3", size, n)
	}
	fmt.Printf("PASS grpc-go server-stream %d bytes x3\n", size)
}

func bidi(conn *grpc.ClientConn, size int) {
	ctx, cancel := envCtx()
	defer cancel()
	stream, err := conn.NewStream(ctx, &grpc.StreamDesc{ServerStreams: true, ClientStreams: true}, "/Grpc/StreamEcho")
	if err != nil {
		fail("grpc-go full-duplex open %d: %v", size, err)
	}
	a := payload(size, 3)
	b := payload(max(1, size/4), 4)
	if err := stream.SendMsg(&a); err != nil {
		fail("grpc-go full-duplex send a %d: %v", size, err)
	}
	var r1 []byte
	if err := stream.RecvMsg(&r1); err != nil {
		fail("grpc-go full-duplex recv a %d: %v", size, err)
	}
	if !bytes.Equal(a, r1) {
		fail("grpc-go full-duplex a mismatch: got %d bytes", len(r1))
	}
	// 客户端尚未半关闭：服务端已回显第一条（全双工增量交错）
	if err := stream.SendMsg(&b); err != nil {
		fail("grpc-go full-duplex send b %d: %v", size, err)
	}
	var r2 []byte
	if err := stream.RecvMsg(&r2); err != nil {
		fail("grpc-go full-duplex recv b %d: %v", size, err)
	}
	if !bytes.Equal(b, r2) {
		fail("grpc-go full-duplex b mismatch: got %d bytes", len(r2))
	}
	if err := stream.CloseSend(); err != nil {
		fail("grpc-go full-duplex close %d: %v", size, err)
	}
	var extra []byte
	if err := stream.RecvMsg(&extra); err != io.EOF {
		fail("grpc-go full-duplex expected EOF got %v", err)
	}
	fmt.Printf("PASS grpc-go full-duplex %d + %d bytes\n", size, len(b))
}

func deadline(conn *grpc.ClientConn) {
	ctx, cancel := context.WithTimeout(context.Background(), 250*time.Millisecond)
	defer cancel()
	ctx = metadata.AppendToOutgoingContext(ctx,
		"dubbox-version", "1",
		"dubbox-deadline", strconv.FormatInt(time.Now().Add(120*time.Second).UnixMilli(), 10),
		"dubbox-schema-hash", hash)
	req := []byte{1, 2, 3}
	var resp []byte
	t0 := time.Now()
	err := conn.Invoke(ctx, "/Grpc/Slow", &req, &resp)
	ms := time.Since(t0).Milliseconds()
	if status.Code(err) != codes.DeadlineExceeded {
		fail("grpc-go deadline status=%v want DeadlineExceeded", status.Code(err))
	}
	if ms > 2000 {
		fail("grpc-go deadline took %d ms", ms)
	}
	fmt.Printf("PASS grpc-go deadline -> DeadlineExceeded (%d ms)\n", ms)
}

func main() {
	if len(os.Args) < 4 {
		fail("usage: grpc-go-interop <host> <port> <certsDir>")
	}
	host, port, certs := os.Args[1], os.Args[2], os.Args[3]
	caPEM, err := os.ReadFile(certs + "/ca.pem")
	if err != nil {
		fail("read ca: %v", err)
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(caPEM) {
		fail("invalid CA PEM")
	}
	cert, err := tls.LoadX509KeyPair(certs+"/client.pem", certs+"/client.key")
	if err != nil {
		fail("load client keypair: %v", err)
	}
	creds := credentials.NewTLS(&tls.Config{
		RootCAs:      pool,
		Certificates: []tls.Certificate{cert},
		ServerName:   host,
	})
	conn, err := grpc.NewClient(host+":"+port,
		grpc.WithTransportCredentials(creds),
		grpc.WithDefaultCallOptions(
			grpc.ForceCodec(rawCodec{}),
			grpc.MaxCallRecvMsgSize(16*1024*1024),
			grpc.MaxCallSendMsgSize(16*1024*1024)))
	if err != nil {
		fail("dial: %v", err)
	}
	defer conn.Close()
	for _, size := range []int{256 << 10, 1 << 20, 4 << 20} {
		unary(conn, size)
		clientStream(conn, size)
		serverStream(conn, size)
		bidi(conn, size)
	}
	deadline(conn)
	fmt.Println("ALL PASS grpc-go")
}
