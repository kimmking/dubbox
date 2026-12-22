// Package service 是实验中最小业务实现，gRPC 与 Connect 形态共享同一份逻辑。
package service

import (
	"errors"
	"fmt"
	"sync"

	ordersv1 "dubbox.local/experiments/e1/gen/ordersv1"
	"dubbox.local/experiments/e1/internal/envelope"
	"google.golang.org/grpc/codes"
)

// Core 内存版订单服务。
type Core struct {
	mu       sync.Mutex
	orders   map[string]*ordersv1.Order
	idem     map[string]*ordersv1.Order
	creates  int
	watchers int
}

// New 创建 Core。
func New() *Core {
	c := &Core{orders: map[string]*ordersv1.Order{}, idem: map[string]*ordersv1.Order{}}
	c.orders["ord-1"] = &ordersv1.Order{OrderId: "ord-1", Sku: "sku-1", Qty: 2, Status: "PAID"}
	return c
}

// GetOrder 读取订单。
func (c *Core) GetOrder(orderID string) (*ordersv1.Order, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if o, ok := c.orders[orderID]; ok {
		return proto(o), nil
	}
	return &ordersv1.Order{OrderId: orderID, Sku: "sku-1", Qty: 0, Status: "NOT_FOUND"}, nil
}

// CreateOrder 创建订单；同一幂等键重复调用返回同一结果（幂等键由信封传入）。
func (c *Core) CreateOrder(orderID, sku string, qty int32, idemKey string) (*ordersv1.Order, error) {
	if qty <= 0 {
		return nil, envelope.Fail(codes.InvalidArgument, "DUBBOX_INVALID_ARGUMENT", "qty must be > 0", map[string]string{"field": "qty"})
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if o, ok := c.idem[idemKey]; ok {
		return proto(o), nil
	}
	c.creates++
	o := &ordersv1.Order{OrderId: orderID, Sku: sku, Qty: qty, Status: fmt.Sprintf("CREATED#%d", c.creates)}
	c.orders[orderID] = o
	c.idem[idemKey] = o
	return proto(o), nil
}

// WatchOrders 产生 count 个状态快照。
func (c *Core) WatchOrders(orderID string, count int32) []*ordersv1.Order {
	c.mu.Lock()
	c.watchers++
	base, ok := c.orders[orderID]
	c.mu.Unlock()
	if !ok {
		base = &ordersv1.Order{OrderId: orderID, Sku: "sku-1", Qty: 0, Status: "NOT_FOUND"}
	}
	if count <= 0 {
		count = 1
	}
	out := make([]*ordersv1.Order, 0, count)
	for i := int32(0); i < count; i++ {
		out = append(out, &ordersv1.Order{OrderId: base.OrderId, Sku: base.Sku, Qty: base.Qty, Status: fmt.Sprintf("SHIPPED-%d", i+1)})
	}
	return out
}

// Fail 按请求构造 gRPC 状态 + Dubbox 扩展码。
func (c *Core) Fail(grpcCode int32, dubboxCode, msg string) error {
	if msg == "" {
		msg = "simulated failure"
	}
	md := map[string]string{}
	if dubboxCode != "" {
		md["dubbox_code"] = dubboxCode
	}
	// 三个扩展码映射到固定 HTTP 语义的状态码。
	switch dubboxCode {
	case "DUBBOX_BUDGET_EXHAUSTED":
		return envelope.Fail(codes.ResourceExhausted, dubboxCode, msg, merge(md, map[string]string{"scope": "calls", "retry_after_ms": "1000", "limit": "20"}))
	case "DUBBOX_POLICY_DENIED":
		return envelope.Fail(codes.PermissionDenied, dubboxCode, msg, merge(md, map[string]string{"policy_id": "pol-deny-1", "fix_hint": "request an allow policy from the control plane"}))
	case "DUBBOX_SCHEMA_MISMATCH":
		return envelope.Fail(codes.InvalidArgument, dubboxCode, msg, md)
	}
	if grpcCode < 0 || grpcCode > 16 {
		grpcCode = int32(codes.Unknown)
	}
	md["grpc_code"] = fmt.Sprintf("%d", grpcCode)
	return envelope.Fail(codes.Code(grpcCode), "DUBBOX_SIMULATED", msg, md)
}

func merge(a, b map[string]string) map[string]string {
	out := make(map[string]string, len(a)+len(b))
	for k, v := range a {
		out[k] = v
	}
	for k, v := range b {
		out[k] = v
	}
	return out
}

func proto(o *ordersv1.Order) *ordersv1.Order {
	return &ordersv1.Order{OrderId: o.OrderId, Sku: o.Sku, Qty: o.Qty, Status: o.Status}
}

// IsWrite 声明某个方法是否为写方法（实验中手写；生产中由 schema 生成）。
func IsWrite(fullMethod string) bool {
	switch fullMethod {
	case "/shop.v1.OrderService/CreateOrder":
		return true
	}
	return false
}

// ErrNotFound 预留。
var ErrNotFound = errors.New("not found")
