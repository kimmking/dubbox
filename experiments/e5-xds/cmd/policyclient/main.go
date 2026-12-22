// policyclient 模拟 SDK 内的执行点：
//
//	run 模式：连控制面 → 应用 v1 → 热更新 v2 → 拒绝回退 v1 → 控制面被杀后继续按 LKG 服务；
//	probe-static 模式：离线仅从磁盘 LKG 启动，验证重启后 fail-static。
package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"time"

	"dubbox.local/experiments/e5/internal/gate"
	"dubbox.local/experiments/e5/internal/policycache"
)

const (
	methodGet    = "/shop.v1.OrderService/GetOrder"
	methodRefund = "/shop.v1.OrderService/RefundOrder"
	principal    = "spiffe://acme/ns/shop/sa/checkout"
)

type PreState struct {
	V1Retry        float64 `json:"v1_retry_budget_ratio"`
	V1MaxBytes     int64   `json:"v1_max_message_bytes"`
	V1RefundDenied bool    `json:"v1_refund_denied"`
	V2Retry        float64 `json:"v2_retry_budget_ratio"`
	V2MaxBytes     int64   `json:"v2_max_message_bytes"`
	V2RefundDenied bool    `json:"v2_refund_denied"`
	V2PolicyID     string  `json:"v2_policy_id"`
	StaleRejected  int     `json:"stale_rejected"`
	VersionAfter   uint64  `json:"version_after_rollback"`
}

type PostState struct {
	Connected            bool    `json:"connected"`
	SawDisconnect        bool    `json:"saw_disconnect"`
	Version              uint64  `json:"version"`
	Source               string  `json:"source"`
	RetryBudgetRatio     float64 `json:"retry_budget_ratio"`
	MaxMessageBytes      int64   `json:"max_message_bytes"`
	Updates              int     `json:"updates"`
	StaleRejected        int     `json:"stale_rejected"`
	Reconnects           int     `json:"reconnects"`
	TotalChecks          int     `json:"total_checks"`
	FailStaticChecks     int     `json:"fail_static_checks"`
	AllowedGetOrder      int     `json:"allowed_get_order"`
	DeniedRefund         int     `json:"denied_refund"`
	DeniedRefundPolicyID string  `json:"denied_refund_policy_id"`
	DeniedRefundFixHint  string  `json:"denied_refund_fix_hint"`
	LastError            string  `json:"last_error"`
}

type Result struct {
	GeneratedAt string          `json:"generated_at"`
	Pre         PreState        `json:"pre"`
	Post        PostState       `json:"post"`
	Checks      map[string]bool `json:"checks"`
	Pass        bool            `json:"pass"`
}

func ev(kind, format string, args ...any) {
	fmt.Printf("%s EVENT %s %s\n", time.Now().Format("15:04:05.000"), kind, fmt.Sprintf(format, args...))
	_ = os.Stdout.Sync()
}

func waitVersion(c *policycache.Client, want uint64, timeout time.Duration) bool {
	deadline := time.After(timeout)
	tick := time.NewTicker(5 * time.Millisecond)
	defer tick.Stop()
	for {
		if c.State().Version >= want {
			return true
		}
		select {
		case <-deadline:
			return c.State().Version >= want
		case <-tick.C:
		}
	}
}

func waitCond(c *policycache.Client, cond func(policycache.State) bool, timeout time.Duration) bool {
	deadline := time.After(timeout)
	tick := time.NewTicker(5 * time.Millisecond)
	defer tick.Stop()
	for {
		if cond(c.State()) {
			return true
		}
		select {
		case <-deadline:
			return cond(c.State())
		case <-tick.C:
		}
	}
}

func snapshot(c *policycache.Client) (version uint64, retry float64, maxBytes int64, refundDenied bool, policyID string) {
	st := c.State()
	p := c.Policy()
	version = st.Version
	if p == nil {
		return
	}
	retry = p.RetryBudgetRatio
	maxBytes = p.MaxMessageBytes
	if mp, ok := p.Methods[methodRefund]; ok {
		refundDenied = mp.Deny
		policyID = mp.PolicyId
	}
	return
}

func probeStatic(lkg, out string) int {
	c, err := policycache.NewStatic(lkg)
	if err != nil {
		fmt.Fprintln(os.Stderr, "probe-static:", err)
		return 1
	}
	g := gate.New(c)
	dGet := g.Check(methodGet, principal)
	dRef := g.Check(methodRefund, principal)
	st := c.State()
	res := map[string]any{
		"mode":               "probe-static",
		"version":            st.Version,
		"source":             st.Source,
		"retry_budget_ratio": dGet.RetryBudgetRatio,
		"get_order":          dGet,
		"refund_order":       dRef,
		"pass":               st.Version == 2 && st.Source == "disk-lkg" && dGet.Allowed && !dRef.Allowed && dRef.PolicyID == "pol-deny-refund-2026-12",
	}
	b, _ := json.MarshalIndent(res, "", "  ")
	if out != "" {
		_ = os.MkdirAll(filepath.Dir(out), 0o755)
		_ = os.WriteFile(out, b, 0o644)
	}
	fmt.Println(string(b))
	if res["pass"] == true {
		return 0
	}
	return 1
}

func main() {
	addr := flag.String("addr", "127.0.0.1:50061", "control plane address")
	lkg := flag.String("lkg", "results/policy-lkg.bin", "last-known-good policy file")
	mode := flag.String("mode", "run", "run | probe-static")
	window := flag.Duration("window", 3*time.Second, "observation window after control plane kill")
	interval := flag.Duration("interval", 100*time.Millisecond, "check interval in observation window")
	out := flag.String("out", "results/result.json", "result JSON path")
	staticOut := flag.String("static-out", "", "output path for probe-static result")
	flag.Parse()
	if *mode == "probe-static" {
		os.Exit(probeStatic(*lkg, *staticOut))
	}

	c, err := policycache.New(*addr, *lkg)
	if err != nil {
		fmt.Fprintln(os.Stderr, "new client:", err)
		os.Exit(1)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go func() { _ = c.Run(ctx) }()
	g := gate.New(c)
	var pre PreState
	res := Result{
		GeneratedAt: time.Now().Format(time.RFC3339),
		Checks:      map[string]bool{},
	}

	// 1) v1
	if !waitVersion(c, 1, 5*time.Second) {
		ev("FAIL", "v1 not applied within 5s: %+v", c.State())
		os.Exit(1)
	}
	v, retry, maxB, refundDenied, pid := snapshot(c)
	pre.V1Retry, pre.V1MaxBytes, pre.V1RefundDenied = retry, maxB, refundDenied
	ev("APPLIED", "version=%d retry=%.2f max_bytes=%d refund_denied=%v source=%s", v, retry, maxB, refundDenied, c.State().Source)

	// 2) v2 热更新
	if !waitVersion(c, 2, 5*time.Second) {
		ev("FAIL", "v2 not applied within 5s: %+v", c.State())
		os.Exit(1)
	}
	v, retry, maxB, refundDenied, pid = snapshot(c)
	pre.V2Retry, pre.V2MaxBytes, pre.V2RefundDenied, pre.V2PolicyID = retry, maxB, refundDenied, pid
	ev("HOT_UPDATE", "version=%d retry=%.2f max_bytes=%d refund_denied=%v policy_id=%s", v, retry, maxB, refundDenied, pid)

	// 3) 等待控制面下发回退版本 v1，应被拒绝
	if !waitCond(c, func(s policycache.State) bool { return s.StaleRejected > 0 }, 5*time.Second) {
		ev("FAIL", "stale rollback was not rejected within 5s: %+v", c.State())
		os.Exit(1)
	}
	v, retry, maxB, refundDenied, pid = snapshot(c)
	pre.StaleRejected = c.State().StaleRejected
	pre.VersionAfter = v
	ev("ROLLBACK_REJECTED", "stale_rejected=%d version_after=%d retry=%.2f refund_denied=%v", pre.StaleRejected, v, retry, refundDenied)

	// 4) 通知外部杀控制面，然后在窗口内持续调用
	ev("READY_FOR_KILL", "version=%d", v)
	time.Sleep(50 * time.Millisecond)

	var (
		checks, failStatic, allowed, denied int
		deniedPID, deniedHint               string
		sawDisconnect                       bool
	)
	deadline := time.Now().Add(*window)
	for time.Now().Before(deadline) {
		st := c.State()
		if !st.Connected {
			sawDisconnect = true
		}
		dGet := g.Check(methodGet, principal)
		dRef := g.Check(methodRefund, principal)
		checks += 2
		if !st.Connected {
			failStatic += 2
		}
		if dGet.Allowed {
			allowed++
		}
		if !dRef.Allowed && dRef.PolicyID == pre.V2PolicyID {
			denied++
			deniedPID, deniedHint = dRef.PolicyID, dRef.FixHint
		}
		time.Sleep(*interval)
	}

	st := c.State()
	v, retry, maxB, refundDenied, pid = snapshot(c)
	_ = pid
	post := PostState{
		Connected: st.Connected, SawDisconnect: sawDisconnect, Version: v, Source: st.Source,
		RetryBudgetRatio: retry, MaxMessageBytes: maxB, Updates: st.Updates,
		StaleRejected: st.StaleRejected, Reconnects: st.Reconnects,
		TotalChecks: checks, FailStaticChecks: failStatic, AllowedGetOrder: allowed,
		DeniedRefund: denied, DeniedRefundPolicyID: deniedPID, DeniedRefundFixHint: deniedHint,
		LastError: st.LastError,
	}
	res.Pre, res.Post = pre, post

	chk := res.Checks
	chk["v1_applied"] = pre.V1Retry == 0.10 && pre.V1MaxBytes == 4*1024*1024 && !pre.V1RefundDenied
	chk["v2_hot_updated"] = pre.V2Retry == 0.25 && pre.V2MaxBytes == 2*1024*1024 && pre.V2RefundDenied && pre.V2PolicyID == "pol-deny-refund-2026-12"
	chk["stale_rollback_rejected"] = pre.StaleRejected >= 1 && pre.VersionAfter == 2
	chk["disconnect_observed"] = post.SawDisconnect
	chk["policy_survived"] = post.Version == 2 && post.RetryBudgetRatio == 0.25 && post.MaxMessageBytes == 2*1024*1024 && post.Source == "last-known-good"
	chk["calls_continued_during_outage"] = post.FailStaticChecks > 0 && post.AllowedGetOrder > 0
	chk["deny_rule_still_enforced"] = post.DeniedRefund > 0 && post.DeniedRefundPolicyID == "pol-deny-refund-2026-12" && post.DeniedRefundFixHint != ""
	chk["no_policy_rollback"] = post.Updates == 2 && post.Version == 2
	res.Pass = true
	for _, ok := range chk {
		if !ok {
			res.Pass = false
		}
	}
	b, _ := json.MarshalIndent(res, "", "  ")
	_ = os.MkdirAll(filepath.Dir(*out), 0o755)
	_ = os.WriteFile(*out, b, 0o644)
	ev("RESULT", "pass=%v checks=%v", res.Pass, chk)
	if !res.Pass {
		os.Exit(1)
	}
}
