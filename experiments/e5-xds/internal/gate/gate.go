// Package gate 是 SDK 内核里的执行点：所有调用只读 PolicyCache 的当前快照，不自己算策略。
package gate

import "dubbox.local/experiments/e5/internal/policycache"

// Decision 是一次调用的策略判定结果。
type Decision struct {
	Allowed          bool    `json:"allowed"`
	PolicyID         string  `json:"policy_id,omitempty"`
	FixHint          string  `json:"fix_hint,omitempty"`
	RetryBudgetRatio float64 `json:"retry_budget_ratio"`
	Version          uint64  `json:"version"`
	Source           string  `json:"source"`
	Connected        bool    `json:"connected"`
}

// Gate 读取 PolicyCache 并做允许/拒绝判定。
type Gate struct{ cache *policycache.Client }

// New 创建 Gate。
func New(c *policycache.Client) *Gate { return &Gate{cache: c} }

// Check 判定某个方法是否允许调用；无策略时默认拒绝（零信任）。
func (g *Gate) Check(method, principal string) Decision {
	p := g.cache.Policy()
	st := g.cache.State()
	d := Decision{
		Version:   st.Version,
		Source:    st.Source,
		Connected: st.Connected,
	}
	if p == nil {
		d.PolicyID = "no-policy"
		d.FixHint = "no policy available; start the control plane or provide a static policy"
		return d
	}
	d.RetryBudgetRatio = p.RetryBudgetRatio
	if mp, ok := p.Methods[method]; ok && mp.Deny {
		d.PolicyID = mp.PolicyId
		d.FixHint = mp.FixHint
		return d
	}
	d.Allowed = true
	return d
}
