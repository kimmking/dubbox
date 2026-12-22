// controlplane 是实验中最小 delta xDS 控制面：
// 一条 ADS DeltaAggregatedResources 流上，按客户端订阅的 type_url 分别下发脚本：
//   - DubboxPolicy：v1 → v2 → stale v1（回退），验证 SDK 侧热更新、版本单调与 last-known-good；
//   - EDS（ClusterLoadAssignment）：v1 → v2 → stale v1 → removed，验证端点解析/换端点/NACK/下线。
package main

import (
	"flag"
	"fmt"
	"log"
	"net"
	"sync"
	"time"

	corev3 "github.com/envoyproxy/go-control-plane/envoy/config/core/v3"
	endpointv3 "github.com/envoyproxy/go-control-plane/envoy/config/endpoint/v3"
	discovery "github.com/envoyproxy/go-control-plane/envoy/service/discovery/v3"
	rpcstatus "google.golang.org/genproto/googleapis/rpc/status"
	"google.golang.org/grpc"
	"google.golang.org/protobuf/types/known/anypb"
	"google.golang.org/protobuf/types/known/wrapperspb"

	policyv1 "dubbox.local/experiments/e5/gen/policyv1"
	"dubbox.local/experiments/e5/internal/policycache"
)

const edstype = "type.googleapis.com/envoy.config.endpoint.v3.ClusterLoadAssignment"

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

func lbEndpoint(host string, port uint32, health corev3.HealthStatus, weight uint32) *endpointv3.LbEndpoint {
	ep := &endpointv3.LbEndpoint{
		HealthStatus: health,
		HostIdentifier: &endpointv3.LbEndpoint_Endpoint{
			Endpoint: &endpointv3.Endpoint{
				Address: &corev3.Address{
					Address: &corev3.Address_SocketAddress{
						SocketAddress: &corev3.SocketAddress{
							Address:       host,
							PortSpecifier: &corev3.SocketAddress_PortValue{PortValue: port},
						},
					},
				},
			},
		},
	}
	if weight > 0 {
		ep.LoadBalancingWeight = wrapperspb.UInt32(weight)
	}
	return ep
}

func locality(zone string, zoneWeight uint32, eps ...*endpointv3.LbEndpoint) *endpointv3.LocalityLbEndpoints {
	loc := &endpointv3.LocalityLbEndpoints{
		Locality: &corev3.Locality{Zone: zone},
	}
	if zoneWeight > 0 {
		loc.LoadBalancingWeight = wrapperspb.UInt32(zoneWeight)
	}
	for _, e := range eps {
		loc.LbEndpoints = append(loc.LbEndpoints, e)
	}
	return loc
}

// edsV1：两个 zone 三个端点（1 健康权重 3、1 不健康、1 UNKNOWN），zone-b 无端点权重。
func edsV1(service string) *endpointv3.ClusterLoadAssignment {
	return &endpointv3.ClusterLoadAssignment{
		ClusterName: service,
		Endpoints: []*endpointv3.LocalityLbEndpoints{
			locality("zone-a", 2,
				lbEndpoint("127.0.0.1", 8443, corev3.HealthStatus_HEALTHY, 3),
				lbEndpoint("127.0.0.1", 8444, corev3.HealthStatus_UNHEALTHY, 0)),
			locality("zone-b", 0,
				lbEndpoint("127.0.0.1", 8445, corev3.HealthStatus_UNKNOWN, 0)),
		},
	}
}

// edsV2：换成一个新 zone 的单端点（模拟滚动发布后只剩新实例）。
func edsV2(service string) *endpointv3.ClusterLoadAssignment {
	return &endpointv3.ClusterLoadAssignment{
		ClusterName: service,
		Endpoints: []*endpointv3.LocalityLbEndpoints{
			locality("zone-c", 0, lbEndpoint("127.0.0.1", 9443, corev3.HealthStatus_HEALTHY, 0)),
		},
	}
}

type streamState struct {
	stream grpc.BidiStreamingServer[discovery.DeltaDiscoveryRequest, discovery.DeltaDiscoveryResponse]
	mu     sync.Mutex
	sent   map[string]bool
}

func (st *streamState) send(resp *discovery.DeltaDiscoveryResponse) error {
	st.mu.Lock()
	defer st.mu.Unlock()
	return st.stream.Send(resp)
}

func (st *streamState) startOnce(typeURL string, fn func()) bool {
	if st.sent[typeURL] {
		return false
	}
	st.sent[typeURL] = true
	go fn()
	return true
}

func (s *server) DeltaAggregatedResources(stream grpc.BidiStreamingServer[discovery.DeltaDiscoveryRequest, discovery.DeltaDiscoveryResponse]) error {
	ctx := stream.Context()
	log.Printf("OPEN delta xDS stream")
	st := &streamState{stream: stream, sent: map[string]bool{}}
	// 读客户端 ACK / NACK，并按订阅的 type_url 触发对应脚本
	go func() {
		for {
			req, err := stream.Recv()
			if err != nil {
				log.Printf("RECV closed: %v", err)
				return
			}
			log.Printf("ACK type=%s nonce=%s subscribe=%v initial=%v err=%q",
				req.TypeUrl, req.ResponseNonce, req.ResourceNamesSubscribe, req.InitialResourceVersions, errText(req.ErrorDetail))
			if len(req.ResourceNamesSubscribe) == 0 && req.TypeUrl == "" {
				continue
			}
			switch req.TypeUrl {
			case policycache.TypeURL:
				st.startOnce(policycache.TypeURL, func() { s.runPolicyScript(ctx, st) })
			case edstype:
				service := ""
				if len(req.ResourceNamesSubscribe) > 0 {
					service = req.ResourceNamesSubscribe[0]
				}
				st.startOnce(edstype, func() { s.runEdsScript(ctx, st, service) })
			}
		}
	}()
	<-ctx.Done()
	return nil
}

func (s *server) waitStep(ctx interface{ Done() <-chan struct{} }, delay time.Duration) bool {
	if delay <= 0 {
		return true
	}
	select {
	case <-ctx.Done():
		return false
	case <-time.After(delay):
		return true
	}
}

func (s *server) runPolicyScript(ctx interface{ Done() <-chan struct{} }, st *streamState) {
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
		if !s.waitStep(ctx, item.delay) {
			return
		}
		any, err := anypb.New(item.p)
		if err != nil {
			log.Printf("pack policy %s failed: %v", item.name, err)
			return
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
		if err := st.send(resp); err != nil {
			log.Printf("SEND %s failed: %v", item.name, err)
			return
		}
		log.Printf("SENT policy %s version=%d nonce=%s retry=%.2f max_bytes=%d",
			item.name, item.p.Version, resp.Nonce, item.p.RetryBudgetRatio, item.p.MaxMessageBytes)
	}
}

func (s *server) runEdsScript(ctx interface{ Done() <-chan struct{} }, st *streamState, service string) {
	if service == "" {
		service = "shop.v1.OrderService"
	}
	type step struct {
		name    string
		delay   time.Duration
		version string
		nonce   string
		cla     *endpointv3.ClusterLoadAssignment
		removed []string
	}
	script := []step{
		{"v1", 0, "1", "e-1-v1", edsV1(service), nil},
		{"v2", s.stepDelay, "2", "e-2-v2", edsV2(service), nil},
		{"stale-v1", s.stepDelay, "1", "e-3-stale-v1", edsV1(service), nil},
		{"removed", s.stepDelay, "3", "e-4-removed", nil, []string{service}},
	}
	for _, item := range script {
		if !s.waitStep(ctx, item.delay) {
			return
		}
		resp := &discovery.DeltaDiscoveryResponse{
			TypeUrl:           edstype,
			SystemVersionInfo: item.version,
			Nonce:             item.nonce,
			RemovedResources:  item.removed,
		}
		if item.cla != nil {
			any, err := anypb.New(item.cla)
			if err != nil {
				log.Printf("pack eds %s failed: %v", item.name, err)
				return
			}
			resp.Resources = []*discovery.Resource{{
				Name:     service,
				Version:  item.version,
				Resource: any,
			}}
		}
		if err := st.send(resp); err != nil {
			log.Printf("SEND eds %s failed: %v", item.name, err)
			return
		}
		log.Printf("SENT eds %s service=%s version=%s nonce=%s removed=%v",
			item.name, service, item.version, resp.Nonce, item.removed)
	}
}

func errText(s *rpcstatus.Status) string {
	if s == nil {
		return ""
	}
	return s.Message
}

func main() {
	addr := flag.String("addr", "127.0.0.1:50061", "listen address")
	step := flag.Duration("step", 800*time.Millisecond, "delay between scripted pushes (policy and EDS)")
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