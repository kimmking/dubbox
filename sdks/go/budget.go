package dubbox

// 预算令牌（spec 0.8 §5）Go SDK 侧实现（主题 19 对等补齐）：
// `v1;id=…;calls=…;bytes=…;cost=…;depth=…;exp=<unix秒>;kid=<key-id>;sig=<64hex>`；
// sig = HMAC-SHA256(密钥[kid], sig= 之前的整个 ASCII 串) 小写 hex。
// 数据面只验签不签发；与 Java `Budget` / Rust `dubbox::budget` 同口径（budget-vectors.json 逐字节一致）。

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"strconv"
	"strings"
)

// BudgetExpSkewSeconds 允许的时钟偏差（秒）：now > exp + 30 才算过期（spec §5）。
const BudgetExpSkewSeconds = 30

// Budget 解析后的预算令牌字段。
type Budget struct {
	ID    string
	Calls uint64
	Bytes uint64
	Cost  uint64
	Depth uint32
	Exp   int64
	Kid   string
	Sig   string
}

// BudgetCanonical 规范序列化串（sig= 之前，字段顺序固定；spec §5）。
func BudgetCanonical(id string, calls, bytes, cost uint64, depth uint32, exp int64, kid string) string {
	return "v1;id=" + id + ";calls=" + strconv.FormatUint(calls, 10) +
		";bytes=" + strconv.FormatUint(bytes, 10) + ";cost=" + strconv.FormatUint(cost, 10) +
		";depth=" + strconv.FormatUint(uint64(depth), 10) + ";exp=" + strconv.FormatInt(exp, 10) +
		";kid=" + kid
}

// BudgetSign 计算签名（小写 hex）；控制面签发与数据面验签同口径。
func BudgetSign(payload string, key []byte) string {
	m := hmac.New(sha256.New, key)
	m.Write([]byte(payload))
	return hex.EncodeToString(m.Sum(nil))
}

func budgetInvalid(cause, tokenID string) *DubboxError {
	h := map[string]string{"cause": cause}
	if tokenID != "" {
		h["token_id"] = tokenID
	}
	return &DubboxError{
		Code:         "DUBBOX_BUDGET_INVALID",
		Grpc:         "invalid_argument",
		GrpcCode:     3,
		HttpStatus:   400,
		Retryable:    false,
		RetryAfterMs: 0,
		FixHint:      "Request a fresh dubbox-budget token from the control plane; do not edit or reuse expired tokens.",
		Details:      h,
	}
}

func budgetTokenIDOf(token string) string {
	for _, p := range strings.Split(token, ";") {
		if strings.HasPrefix(p, "id=") && len(p) > 3 {
			id := p[3:]
			if len(id) > 128 {
				id = id[:128]
			}
			return id
		}
	}
	return ""
}

func budgetDigitsUint(s string) (uint64, bool) {
	if s == "" || len(s) > 18 {
		return 0, false
	}
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return 0, false
		}
	}
	v, err := strconv.ParseUint(s, 10, 64)
	return v, err == nil
}

func budgetDigitsInt(s string) (int64, bool) {
	if s == "" || len(s) > 18 {
		return 0, false
	}
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return 0, false
		}
	}
	v, err := strconv.ParseInt(s, 10, 64)
	return v, err == nil
}

// ParseBudget 数据面验签（spec §5 规则 2）：
// keys 为 kid → 密钥字节；nowEpochSec 为当前 Unix 秒；任何失败返回 *DubboxError（cause ∈ malformed/unknown_kid/bad_signature/expired）。
func ParseBudget(token string, keys map[string][]byte, nowEpochSec int64) (*Budget, *DubboxError) {
	best := budgetTokenIDOf(token)
	if token == "" {
		return nil, budgetInvalid("malformed", "")
	}
	parts := strings.Split(token, ";")
	if len(parts) != 9 || parts[0] != "v1" {
		return nil, budgetInvalid("malformed", best)
	}
	fields := [8]string{"id", "calls", "bytes", "cost", "depth", "exp", "kid", "sig"}
	var v [8]string
	for i, name := range fields {
		part := parts[i+1]
		eq := strings.IndexByte(part, '=')
		if eq <= 0 || part[:eq] != name {
			return nil, budgetInvalid("malformed", best)
		}
		v[i] = part[eq+1:]
	}
	id, kid, sig := v[0], v[6], v[7]
	if id == "" || len(id) > 128 {
		return nil, budgetInvalid("malformed", "")
	}
	if kid == "" || len(kid) > 32 {
		return nil, budgetInvalid("malformed", id)
	}
	for i := 0; i < len(kid); i++ {
		c := kid[i]
		if !(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '.' || c == '_' || c == '-') {
			return nil, budgetInvalid("malformed", id)
		}
	}
	if len(sig) != 64 {
		return nil, budgetInvalid("malformed", id)
	}
	for i := 0; i < len(sig); i++ {
		c := sig[i]
		if !(c >= '0' && c <= '9' || c >= 'a' && c <= 'f') {
			return nil, budgetInvalid("malformed", id)
		}
	}
	calls, ok1 := budgetDigitsUint(v[1])
	bytes, ok2 := budgetDigitsUint(v[2])
	cost, ok3 := budgetDigitsUint(v[3])
	depth64, ok4 := budgetDigitsUint(v[4])
	exp, ok5 := budgetDigitsInt(v[5])
	if !ok1 || !ok2 || !ok3 || !ok4 || !ok5 || depth64 > 0xffffffff {
		return nil, budgetInvalid("malformed", id)
	}
	key, ok := keys[kid]
	if !ok {
		return nil, budgetInvalid("unknown_kid", id)
	}
	payload := token[:len(token)-5-64]
	want := BudgetSign(payload, key)
	if !hmac.Equal([]byte(want), []byte(sig)) {
		return nil, budgetInvalid("bad_signature", id)
	}
	if nowEpochSec > exp+BudgetExpSkewSeconds {
		return nil, budgetInvalid("expired", id)
	}
	return &Budget{ID: id, Calls: calls, Bytes: bytes, Cost: cost, Depth: uint32(depth64), Exp: exp, Kid: kid, Sig: sig}, nil
}
