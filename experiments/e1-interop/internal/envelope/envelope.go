// Package envelope 实现 Dubbox/1 调用信封的解析与校验（A5：Every call is accountable）。
// 同一套逻辑既服务 gRPC 兼容形态，也服务 Connect / JSON 形态——因为信封就是标准 HTTP 头。
package envelope

import (
	"context"
	"fmt"
	"strconv"
	"strings"
	"time"

	"google.golang.org/genproto/googleapis/rpc/errdetails"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

// 信封头常量（全部小写，符合 HTTP/2 与 gRPC metadata 规范）。
const (
	HeaderVersion        = "dubbox-version"
	HeaderDeadline       = "dubbox-deadline"
	HeaderIdempotencyKey = "dubbox-idempotency-key"
	HeaderRetryBudget    = "dubbox-retry-budget"
	HeaderBudget         = "dubbox-budget"
	HeaderPrincipal      = "dubbox-principal"
	HeaderTenant         = "dubbox-tenant"
	HeaderIntent         = "dubbox-intent"
	HeaderDelegation     = "dubbox-delegation"
	HeaderSchemaHash     = "dubbox-schema-hash"
)

// clientAllowed 是客户端允许出现的 dubbox-* 头。
// dubbox-principal 不在其中：它只能由传输层（mTLS / 网关）注入。
var clientAllowed = map[string]bool{
	HeaderVersion:        true,
	HeaderDeadline:       true,
	HeaderIdempotencyKey: true,
	HeaderRetryBudget:    true,
	HeaderBudget:         true,
	HeaderTenant:         true,
	HeaderIntent:         true,
	HeaderDelegation:     true,
	HeaderSchemaHash:     true,
}

// Envelope 是一次调用已校验的信封。
type Envelope struct {
	Version        string
	Deadline       time.Time
	IdempotencyKey string
	RetryBudget    string
	Budget         string
	Tenant         string
	Intent         string
	Delegation     string
	SchemaHash     string
}

// HeaderGetter 屏蔽 gRPC metadata 与 http.Header 的差异。
type HeaderGetter interface {
	Get(key string) string
}

// KeysFunc 返回本次请求携带的全部键（小写）。
type KeysFunc func() []string

// Validate 校验信封并返回不可变的 Envelope。任何不合规都返回带 ErrorInfo 的 gRPC status。
func Validate(get HeaderGetter, keys KeysFunc, method string, isWrite bool, serverSchemaHash string, now time.Time) (*Envelope, error) {
	// 1) 未知 dubbox-* 头直接拒绝（安全默认：不静默忽略）。
	if keys != nil {
		for _, k := range keys() {
			lk := strings.ToLower(k)
			if strings.HasPrefix(lk, "dubbox-") && !clientAllowed[lk] {
				if lk == HeaderPrincipal {
					return nil, fail(codes.PermissionDenied, "DUBBOX_PRINCIPAL_CLIENT_SUPPLIED",
						"principal is injected by transport only; client-supplied value is rejected", map[string]string{"method": method})
				}
				return nil, fail(codes.InvalidArgument, "DUBBOX_UNKNOWN_HEADER",
					"unknown dubbox-* header rejected", map[string]string{"method": method, "header": lk})
			}
		}
	}

	// 2) version 必填且服务端认识。
	v := get.Get(HeaderVersion)
	if v == "" {
		return nil, fail(codes.InvalidArgument, "DUBBOX_VERSION_REQUIRED", "dubbox-version is required", map[string]string{"method": method})
	}
	if v != "1" {
		return nil, fail(codes.InvalidArgument, "DUBBOX_VERSION_UNSUPPORTED", "unsupported dubbox-version", map[string]string{"method": method, "version": v})
	}

	// 3) deadline 必填（缺失即拒绝，而不是默认无限等待）。
	d := get.Get(HeaderDeadline)
	if d == "" {
		return nil, fail(codes.InvalidArgument, "DUBBOX_DEADLINE_REQUIRED", "dubbox-deadline (unix ms) is required", map[string]string{"method": method})
	}
	ms, err := strconv.ParseInt(d, 10, 64)
	if err != nil {
		return nil, fail(codes.InvalidArgument, "DUBBOX_DEADLINE_INVALID", "dubbox-deadline must be unix milliseconds", map[string]string{"method": method, "value": d})
	}
	deadline := time.UnixMilli(ms)
	if !deadline.After(now) {
		return nil, fail(codes.DeadlineExceeded, "DUBBOX_DEADLINE_EXPIRED",
			fmt.Sprintf("deadline already passed by %dms", now.Sub(deadline).Milliseconds()), map[string]string{"method": method})
	}

	// 4) schema-hash 必填且必须等于服务端 descriptor 哈希。
	sh := get.Get(HeaderSchemaHash)
	if sh == "" {
		return nil, fail(codes.InvalidArgument, "DUBBOX_SCHEMA_HASH_REQUIRED", "dubbox-schema-hash is required", map[string]string{"method": method})
	}
	if sh != serverSchemaHash {
		return nil, fail(codes.InvalidArgument, "DUBBOX_SCHEMA_MISMATCH", "schema-hash does not match server descriptor",
			map[string]string{"method": method, "expected_hash": serverSchemaHash, "actual_hash": sh})
	}

	// 5) 写方法必须带幂等键（否则不参与自动重试，这里直接拒绝）。
	idem := get.Get(HeaderIdempotencyKey)
	if isWrite && idem == "" {
		return nil, fail(codes.InvalidArgument, "DUBBOX_IDEMPOTENCY_KEY_REQUIRED",
			"write method requires dubbox-idempotency-key", map[string]string{"method": method})
	}

	return &Envelope{
		Version:        v,
		Deadline:       deadline,
		IdempotencyKey: idem,
		RetryBudget:    get.Get(HeaderRetryBudget),
		Budget:         get.Get(HeaderBudget),
		Tenant:         get.Get(HeaderTenant),
		Intent:         get.Get(HeaderIntent),
		Delegation:     get.Get(HeaderDelegation),
		SchemaHash:     sh,
	}, nil
}

// WithDeadline 把信封的绝对 deadline 落到 context 上，供业务与传输层共同遵守。
func WithDeadline(ctx context.Context, env *Envelope) (context.Context, context.CancelFunc) {
	return context.WithDeadline(ctx, env.Deadline)
}

// fail 构造带 google.rpc.ErrorInfo 的 gRPC status：机器可读、跨语言可解析。
func fail(code codes.Code, reason, msg string, md map[string]string) error {
	st := status.New(code, msg)
	withDetails, err := st.WithDetails(&errdetails.ErrorInfo{
		Reason:   reason,
		Domain:   "dubbox",
		Metadata: md,
	})
	if err != nil {
		return st.Err()
	}
	return withDetails.Err()
}

// Fail 供服务端构造同构错误（例如模拟控制面策略拒绝）。
func Fail(code codes.Code, reason, msg string, md map[string]string) error {
	return fail(code, reason, msg, md)
}

// FromMap 把 map[string]string 适配为 HeaderGetter。
type FromMap map[string]string

func (m FromMap) Get(k string) string { return m[k] }

// Keys 返回 map 的全部键。
func (m FromMap) Keys() []string {
	out := make([]string, 0, len(m))
	for k := range m {
		out = append(out, k)
	}
	return out
}
