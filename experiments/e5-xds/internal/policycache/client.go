// Package policycache 是 Dubbox SDK 侧的 PolicyCache + xDS delta 客户端：
//   - 只通过 delta xDS 拉取 DubboxPolicy（typed proto）；
//   - 版本单调递增，回退版本一律拒绝；
//   - 控制面断连时保持 last-known-good 继续服务（fail-static），并落盘以便重启后仍可用。
package policycache

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"sync"
	"time"

	corev3 "github.com/envoyproxy/go-control-plane/envoy/config/core/v3"
	discovery "github.com/envoyproxy/go-control-plane/envoy/service/discovery/v3"
	rpcstatus "google.golang.org/genproto/googleapis/rpc/status"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/protobuf/proto"

	policyv1 "dubbox.local/experiments/e5/gen/policyv1"
)

const (
	// TypeURL 是 DubboxPolicy 在 xDS Any 中的类型 URL。
	TypeURL = "dubbox.policy.v1.DubboxPolicy"
	// ResourceName 是单租户策略的固定资源名。
	ResourceName = "default"
)

// State 是客户端对外可见的状态快照。
type State struct {
	Connected      bool   `json:"connected"`
	Version        uint64 `json:"version"`
	Source         string `json:"source"` // xds | disk-lkg | last-known-good | none
	Updates        int    `json:"updates"`
	StaleRejected  int    `json:"stale_rejected"`
	RemovedIgnored int    `json:"removed_ignored"`
	Reconnects     int    `json:"reconnects"`
	LastError      string `json:"last_error,omitempty"`
}

// Client 持有当前生效的策略与 last-known-good 缓存。
type Client struct {
	target  string
	lkgPath string
	svc     discovery.AggregatedDiscoveryServiceClient

	mu        sync.RWMutex
	policy    *policyv1.DubboxPolicy
	state     State
	hintCh    chan struct{}
	everReady bool
}

// New 创建客户端并从磁盘恢复 last-known-good（如果存在）。
func New(target, lkgPath string) (*Client, error) {
	cc, err := grpc.NewClient(target, grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		return nil, err
	}
	c := &Client{
		target:  target,
		lkgPath: lkgPath,
		svc:     discovery.NewAggregatedDiscoveryServiceClient(cc),
		hintCh:  make(chan struct{}, 1),
	}
	c.state.Source = "none"
	c.loadLKG()
	return c, nil
}

// NewStatic 只加载磁盘 LKG（无控制面模式 / 离线重启验证）。
func NewStatic(lkgPath string) (*Client, error) {
	c := &Client{lkgPath: lkgPath, hintCh: make(chan struct{}, 1)}
	c.state.Source = "none"
	if !c.loadLKG() {
		return c, fmt.Errorf("no last-known-good policy at %s", lkgPath)
	}
	return c, nil
}

// Policy 返回当前策略（只读；更新时整体替换指针，不原地修改）。
func (c *Client) Policy() *policyv1.DubboxPolicy {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.policy
}

// State 返回状态快照。
func (c *Client) State() State {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.state
}

// Changed 在策略更新时收到信号（非阻塞、可合并）。
func (c *Client) Changed() <-chan struct{} { return c.hintCh }

// Run 维持到控制面的 delta xDS 流，断线后指数退避重连，直到 ctx 结束。
func (c *Client) Run(ctx context.Context) error {
	backoff := 100 * time.Millisecond
	for {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		err := c.runOnce(ctx)
		c.markDisconnected(err)
		if ctx.Err() != nil {
			return ctx.Err()
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(backoff):
		}
		if backoff < 2*time.Second {
			backoff *= 2
		}
	}
}

func (c *Client) runOnce(ctx context.Context) error {
	stream, err := c.svc.DeltaAggregatedResources(ctx)
	if err != nil {
		return err
	}
	c.mu.Lock()
	c.state.Connected = true
	if c.state.Reconnects > 0 {
		c.state.Reconnects++
	} else {
		c.state.Reconnects = 1
	}
	if c.policy != nil {
		c.state.Source = "xds"
	}
	req := &discovery.DeltaDiscoveryRequest{
		Node:                    &corev3.Node{Id: "dubbox-edge-1", Cluster: "dubbox.local"},
		TypeUrl:                 TypeURL,
		ResourceNamesSubscribe:  []string{ResourceName},
		InitialResourceVersions: map[string]string{},
	}
	if c.policy != nil {
		req.InitialResourceVersions[ResourceName] = strconv.FormatUint(c.state.Version, 10)
	}
	c.mu.Unlock()

	if err := stream.Send(req); err != nil {
		return err
	}
	for {
		resp, err := stream.Recv()
		if err != nil {
			return err
		}
		ackErr := c.handleResponse(resp)
		ack := &discovery.DeltaDiscoveryRequest{
			TypeUrl:                TypeURL,
			ResponseNonce:          resp.Nonce,
			ResourceNamesSubscribe: []string{ResourceName},
		}
		if ackErr != "" {
			ack.ErrorDetail = &rpcstatus.Status{Code: int32(codes.InvalidArgument), Message: ackErr}
		}
		if err := stream.Send(ack); err != nil {
			return err
		}
	}
}

// handleResponse 处理一条 delta 响应，返回空串表示 ACK，否则返回 NACK 原因。
func (c *Client) handleResponse(resp *discovery.DeltaDiscoveryResponse) string {
	if resp.TypeUrl != "" && resp.TypeUrl != TypeURL {
		return "unexpected type_url: " + resp.TypeUrl
	}
	var ackErr string
	for _, res := range resp.Resources {
		if res.Name != ResourceName {
			continue
		}
		var p policyv1.DubboxPolicy
		if err := res.Resource.UnmarshalTo(&p); err != nil {
			c.noteError("unpack: " + err.Error())
			ackErr = "unpack DubboxPolicy: " + err.Error()
			continue
		}
		// 资源级 Version 必须与策略体版本一致，防止「新壳旧芯」。
		if res.Version != "" && res.Version != strconv.FormatUint(p.Version, 10) {
			c.noteError(fmt.Sprintf("resource version %q != policy.version %d", res.Version, p.Version))
			ackErr = fmt.Sprintf("resource version %q mismatches policy.version %d", res.Version, p.Version)
			continue
		}
		if err := c.apply(&p); err != nil {
			ackErr = err.Error()
		}
	}
	// 策略被删除时绝不降级为空策略：继续用 last-known-good。
	for _, name := range resp.RemovedResources {
		if name == ResourceName {
			c.mu.Lock()
			c.state.RemovedIgnored++
			c.state.LastError = "control plane removed policy; keeping last-known-good"
			c.mu.Unlock()
		}
	}
	return ackErr
}

// apply 仅在版本严格递增时生效；回退或重复版本直接拒绝。
func (c *Client) apply(p *policyv1.DubboxPolicy) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.policy != nil && p.Version <= c.policy.Version {
		c.state.StaleRejected++
		err := fmt.Sprintf("stale policy version %d rejected (current %d)", p.Version, c.policy.Version)
		c.state.LastError = err
		return fmt.Errorf("%s", err)
	}
	next := proto.Clone(p).(*policyv1.DubboxPolicy)
	c.policy = next
	c.state.Version = next.Version
	c.state.Updates++
	c.state.Source = "xds"
	c.state.LastError = ""
	c.everReady = true
	c.saveLKG(next)
	select {
	case c.hintCh <- struct{}{}:
	default:
	}
	return nil
}

func (c *Client) markDisconnected(err error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.state.Connected = false
	if c.policy != nil {
		c.state.Source = "last-known-good"
	}
	if err != nil && err != context.Canceled {
		c.state.LastError = err.Error()
	}
}

func (c *Client) noteError(msg string) {
	c.mu.Lock()
	c.state.LastError = msg
	c.mu.Unlock()
}

func (c *Client) loadLKG() bool {
	if c.lkgPath == "" {
		return false
	}
	b, err := os.ReadFile(c.lkgPath)
	if err != nil {
		return false
	}
	var p policyv1.DubboxPolicy
	if err := proto.Unmarshal(b, &p); err != nil || p.Version == 0 {
		return false
	}
	c.policy = &p
	c.state.Version = p.Version
	c.state.Source = "disk-lkg"
	return true
}

// saveLKG 原子写盘（临时文件 + rename），供进程重启后仍能 fail-static。
func (c *Client) saveLKG(p *policyv1.DubboxPolicy) {
	if c.lkgPath == "" {
		return
	}
	b, err := proto.Marshal(p)
	if err != nil {
		return
	}
	_ = os.MkdirAll(filepath.Dir(c.lkgPath), 0o755)
	tmp := c.lkgPath + ".tmp"
	if err := os.WriteFile(tmp, b, 0o644); err != nil {
		return
	}
	_ = os.Rename(tmp, c.lkgPath)
}
