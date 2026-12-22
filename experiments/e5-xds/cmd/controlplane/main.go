// controlplane 是实验中最小 delta xDS 控制面：
// 一条 ADS DeltaAggregatedResources 流上依次下发 v1 → v2 → stale v1（回退），
// 用来验证 SDK 侧热更新、版本单调与 last-known-good。
package main

import (
	"flag"
	"fmt"
	"log"
	"net"
	"time"

	discovery "github.com/envoyproxy/go-control-plane/envoy/service/discovery/v3"
	rpcstatus "google.golang.org/genproto/googleapis/rpc/status"
	"google.golang.org/grpc"
	"google.golang.org/protobuf/types/known/anypb"

	policyv1 "dubbox.local/experiments/e5/gen/policyv1"
	"dubbox.local/experiments/e5/internal/policycache"
)

type server struct {
	discovery.UnimplementedAggregatedDiscoveryServiceServer
	stepDelay time.Duration
}

func policyV1() *policyv1.DubboxPolicy {
	return &policyv1.DubboxPolicy{
		Version:          1,
		RetryBudgetRatio: 0.10,
		RetryableCodes:   []int32{14, 4},
		MaxMessageBytes:  4 * 1024 * 1024,
		Methods: map[string]*policyv1.MethodPolicy{
			"/shop.v1.OrderService/GetOrder":    {},
			"/shop.v1.OrderService/RefundOrder": {},
		},
	}
}

func policyV2() *policyv1.DubboxPolicy {
	return &policyv1.DubboxPolicy{
		Version:          2,
		RetryBudgetRatio: 0.25,
		RetryableCodes:   []int32{14},
		MaxMessageBytes:  2 * 1024 * 1024,
		Methods: map[string]*policyv1.MethodPolicy{
			"/shop.v1.OrderService/GetOrder": {},
			"/shop.v1.OrderService/RefundOrder": {
				Deny:     true,
				PolicyId: "pol-deny-refund-2026-12",
				FixHint:  "RefundOrder requires finance role; request an allow policy from control plane",
			},
		},
	}
}

func (s *server) DeltaAggregatedResources(stream grpc.BidiStreamingServer[discovery.DeltaDiscoveryRequest, discovery.DeltaDiscoveryResponse]) error {
	ctx := stream.Context()
	log.Printf("OPEN delta xDS stream")
	// 读客户端 ACK / NACK
	done := make(chan struct{})
	go func() {
		defer close(done)
		for {
			req, err := stream.Recv()
			if err != nil {
				log.Printf("RECV closed: %v", err)
				return
			}
			log.Printf("ACK type=%s nonce=%s subscribe=%v initial=%v err=%q",
				req.TypeUrl, req.ResponseNonce, req.ResourceNamesSubscribe, req.InitialResourceVersions, errText(req.ErrorDetail))
		}
	}()

	script := []struct {
		name  string
		delay time.Duration
		p     *policyv1.DubboxPolicy
	}{
		{"v1", 0, policyV1()},
		{"v2", s.stepDelay, policyV2()},
		{"stale-v1", s.stepDelay, policyV1()},
	}
	for i, item := range script {
		if item.delay > 0 {
			select {
			case <-ctx.Done():
				return ctx.Err()
			case <-done:
				return nil
			case <-time.After(item.delay):
			}
		}
		any, err := anypb.New(item.p)
		if err != nil {
			return err
		}
		ver := fmt.Sprintf("%d", item.p.Version)
		resp := &discovery.DeltaDiscoveryResponse{
			TypeUrl:           policycache.TypeURL,
			SystemVersionInfo: ver,
			Nonce:             fmt.Sprintf("n-%d-%s", i+1, item.name),
			Resources: []*discovery.Resource{{
				Name:     policycache.ResourceName,
				Version:  ver,
				Resource: any,
			}},
		}
		if err := stream.Send(resp); err != nil {
			log.Printf("SEND %s failed: %v", item.name, err)
			return err
		}
		log.Printf("SENT %s version=%d nonce=%s retry=%.2f max_bytes=%d", item.name, item.p.Version, resp.Nonce, item.p.RetryBudgetRatio, item.p.MaxMessageBytes)
	}
	<-ctx.Done()
	<-done
	return nil
}

func errText(s *rpcstatus.Status) string {
	if s == nil {
		return ""
	}
	return s.Message
}

func main() {
	addr := flag.String("addr", "127.0.0.1:50061", "listen address")
	step := flag.Duration("step", 800*time.Millisecond, "delay between v1, v2, stale v1 pushes")
	flag.Parse()
	log.SetFlags(log.Ltime | log.Lmicroseconds)
	lis, err := net.Listen("tcp", *addr)
	if err != nil {
		log.Fatal(err)
	}
	gs := grpc.NewServer()
	discovery.RegisterAggregatedDiscoveryServiceServer(gs, &server{stepDelay: *step})
	fmt.Printf("READY controlplane=%s\n", *addr)
	_ = gs.Serve(lis)
}
