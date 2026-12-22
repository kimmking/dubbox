// Package budget 实现 dubbox-budget 令牌的签发/校验/扣减：
//
//	v1;id=tok-1;calls=3;bytes=1048576;cost=500000;depth=3;sig=<hmac-sha256>
//
// 令牌由控制面（cmd/mkbudget 模拟）签发，数据面只验证与扣减，不签发。
package budget

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"strconv"
	"strings"
	"sync"
)

// Token 是解析后的预算令牌。
type Token struct {
	ID    string
	Calls int64
	Bytes int64
	Cost  int64
	Depth int64
	Sig   string
}

func (t *Token) canonical() string {
	return fmt.Sprintf("v1|id=%s|calls=%d|bytes=%d|cost=%d|depth=%d", t.ID, t.Calls, t.Bytes, t.Cost, t.Depth)
}

// Issue 由控制面签发预算令牌。
func Issue(secret, id string, calls, bytes, cost, depth int64) string {
	t := &Token{ID: id, Calls: calls, Bytes: bytes, Cost: cost, Depth: depth}
	t.Sig = sign(secret, t.canonical())
	return fmt.Sprintf("v1;id=%s;calls=%d;bytes=%d;cost=%d;depth=%d;sig=%s", t.ID, t.Calls, t.Bytes, t.Cost, t.Depth, t.Sig)
}

func sign(secret, s string) string {
	m := hmac.New(sha256.New, []byte(secret))
	m.Write([]byte(s))
	return hex.EncodeToString(m.Sum(nil))
}

// ParseAndVerify 解析并验签。
func ParseAndVerify(token, secret string) (*Token, error) {
	parts := strings.Split(token, ";")
	if len(parts) < 7 || parts[0] != "v1" {
		return nil, fmt.Errorf("malformed budget token")
	}
	t := &Token{}
	for _, p := range parts[1:] {
		kv := strings.SplitN(p, "=", 2)
		if len(kv) != 2 {
			return nil, fmt.Errorf("malformed budget field %q", p)
		}
		switch kv[0] {
		case "id":
			t.ID = kv[1]
		case "calls":
			t.Calls, _ = strconv.ParseInt(kv[1], 10, 64)
		case "bytes":
			t.Bytes, _ = strconv.ParseInt(kv[1], 10, 64)
		case "cost":
			t.Cost, _ = strconv.ParseInt(kv[1], 10, 64)
		case "depth":
			t.Depth, _ = strconv.ParseInt(kv[1], 10, 64)
		case "sig":
			t.Sig = kv[1]
		default:
			return nil, fmt.Errorf("unknown budget field %q", kv[0])
		}
	}
	if t.ID == "" || t.Sig == "" {
		return nil, fmt.Errorf("budget token missing id/sig")
	}
	if !hmac.Equal([]byte(t.Sig), []byte(sign(secret, t.canonical()))) {
		return nil, fmt.Errorf("budget signature mismatch")
	}
	return t, nil
}

// Exhausted 是预算超限时返回的机器可读错误（映射为 429 / RESOURCE_EXHAUSTED）。
type Exhausted struct {
	Scope        string
	Limit        int64
	RetryAfterMs string
	Message      string
}

func (e *Exhausted) Error() string { return e.Message }

type usage struct {
	calls int64
	bytes int64
	cost  int64
}

// Tracker 按令牌 ID 记录消耗；生产由控制面/账本承担，这里数据面本地扣减。
type Tracker struct {
	mu     sync.Mutex
	secret string
	used   map[string]*usage
}

// NewTracker 创建扣减器。
func NewTracker(secret string) *Tracker { return &Tracker{secret: secret, used: map[string]*usage{}} }

// Consume 校验令牌并为本次调用扣减 1 次调用、costBytes 字节、1 单位成本；超限返回 *Exhausted 且不扣减。
func (tr *Tracker) Consume(token string, costBytes int64) (*Token, error) {
	tok, err := ParseAndVerify(token, tr.secret)
	if err != nil {
		return nil, err
	}
	tr.mu.Lock()
	defer tr.mu.Unlock()
	u := tr.used[tok.ID]
	if u == nil {
		u = &usage{}
		tr.used[tok.ID] = u
	}
	if tok.Depth < 1 {
		return tok, &Exhausted{Scope: "depth", Limit: tok.Depth, RetryAfterMs: "0", Message: "recursion depth budget exhausted"}
	}
	if u.calls+1 > tok.Calls {
		return tok, &Exhausted{Scope: "calls", Limit: tok.Calls, RetryAfterMs: "1000", Message: fmt.Sprintf("call budget exhausted: limit %d", tok.Calls)}
	}
	if u.bytes+costBytes > tok.Bytes {
		return tok, &Exhausted{Scope: "bytes", Limit: tok.Bytes, RetryAfterMs: "1000", Message: fmt.Sprintf("byte budget exhausted: limit %d", tok.Bytes)}
	}
	if u.cost+1 > tok.Cost {
		return tok, &Exhausted{Scope: "cost", Limit: tok.Cost, RetryAfterMs: "1000", Message: fmt.Sprintf("cost budget exhausted: limit %d", tok.Cost)}
	}
	u.calls++
	u.bytes += costBytes
	u.cost++
	return tok, nil
}

// RemainingCalls 返回某令牌剩余调用次数（测试/可观测用）。
func (tr *Tracker) RemainingCalls(id string, limit int64) int64 {
	tr.mu.Lock()
	defer tr.mu.Unlock()
	if u := tr.used[id]; u != nil {
		return limit - u.calls
	}
	return limit
}
