package dev.dubbox.controlplane;

import dev.dubbox.core.Budget;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 预算令牌签发控制面参考实现（spec 0.8 §5.1）：
 * <ul>
 *   <li>只由控制面签发，签名口径与数据面验签共用 {@link Budget#canonical} + {@link Budget#sign}；</li>
 *   <li>每次签发先过 {@link IssuePolicy} 授权（默认拒绝，fail-closed）；</li>
 *   <li>无 active kid 时拒绝签发（不产生无签名令牌）；</li>
 *   <li>每次签发/拒绝写入结构化审计记录（内存 + 可选 JSONL 落盘，不落密钥）。</li>
 * </ul>
 * 线程安全：签发串行化（密钥环本身 synchronized）。
 */
public final class BudgetIssuer {
    /** 签发错误码（控制面 API 本地形态；非 Dubbox 数据面错误码）。 */
    public static final String ERR_DENIED = "CP_ISSUE_DENIED";
    public static final String ERR_INVALID = "CP_ISSUE_INVALID";
    public static final String ERR_NO_KEY = "CP_NO_ACTIVE_KEY";

    public record IssueRequest(String principal, String id, long calls, long bytes, long cost,
                               int depth, long ttlSeconds) {
        /** 按当前时间计算 exp（Unix 秒）。 */
        public long expAt(long nowEpochSec) {
            return nowEpochSec + ttlSeconds;
        }
    }

    public record IssueResult(boolean ok, String token, String kid, long expEpochSec, String tokenId,
                              String error, String reason) {
        static IssueResult ok(String token, String kid, long exp, String id) {
            return new IssueResult(true, token, kid, exp, id, null, null);
        }

        static IssueResult fail(String error, String reason) {
            return new IssueResult(false, null, null, 0, null, error, reason);
        }
    }

    public record AuditEntry(long tsMs, String action, String principal, String tokenId, String kid,
                             boolean ok, String error, String reason) {}

    private final KeyRing keyRing;
    private final IssuePolicy policy;
    private final java.util.List<AuditEntry> audit = new java.util.ArrayList<>();
    private final AtomicLong issued = new AtomicLong();
    private final AtomicLong denied = new AtomicLong();

    public BudgetIssuer(KeyRing keyRing, IssuePolicy policy) {
        this.keyRing = keyRing;
        this.policy = policy;
    }

    public KeyRing keyRing() { return keyRing; }

    public long issuedCount() { return issued.get(); }

    public long deniedCount() { return denied.get(); }

    public synchronized java.util.List<AuditEntry> audit() {
        return java.util.List.copyOf(audit);
    }

    /** 当前时间签发（便于测试注入 now：{@link #issueAt}）。 */
    public IssueResult issue(IssueRequest req) {
        return issueAt(req, System.currentTimeMillis() / 1000L);
    }

    /** 纯签发：不校验授权（供轮换演练/夹具直接签；生产路径走 {@link #issue}）。 */
    public synchronized String sign(String id, long calls, long bytes, long cost, int depth,
                                    long expEpochSec, String kid, byte[] key) {
        String payload = Budget.canonical(id, calls, bytes, cost, depth, expEpochSec, kid);
        return payload + ";sig=" + Budget.sign(payload, key);
    }

    @SuppressWarnings("unchecked")
    public synchronized IssueResult issueAt(IssueRequest req, long nowEpochSec) {
        String principal = req == null ? null : req.principal();
        String tokenId = req == null ? null : req.id();
        if (req == null || tokenId == null || tokenId.isEmpty() || tokenId.length() > 128
                || tokenId.indexOf(';') >= 0 || tokenId.indexOf('=') >= 0) {
            return record(req, nowEpochSec, IssueResult.fail(ERR_INVALID, "bad_token_id"));
        }
        if (req.calls() <= 0 || req.bytes() <= 0 || req.cost() <= 0 || req.depth() < 0 || req.ttlSeconds() <= 0) {
            return record(req, nowEpochSec, IssueResult.fail(ERR_INVALID, "bad_limits"));
        }
        if (Long.toString(req.calls()).length() > 18 || Long.toString(req.bytes()).length() > 18
                || Long.toString(req.cost()).length() > 18) {
            return record(req, nowEpochSec, IssueResult.fail(ERR_INVALID, "limit_digits_exceed_18"));
        }
        String why = policy == null ? "no_policy" : policy.check(
                principal, req.calls(), req.bytes(), req.cost(), req.depth(), req.ttlSeconds());
        if (why != null) {
            denied.incrementAndGet();
            return record(req, nowEpochSec, IssueResult.fail(ERR_DENIED, why));
        }
        String kid = keyRing.activeKid();
        byte[] key = keyRing.activeKey();
        if (kid == null || key == null) {
            return record(req, nowEpochSec, IssueResult.fail(ERR_NO_KEY, "no_active_kid"));
        }
        long exp = req.expAt(nowEpochSec);
        String payload = Budget.canonical(tokenId, req.calls(), req.bytes(), req.cost(), req.depth(), exp, kid);
        String token = payload + ";sig=" + Budget.sign(payload, key);
        issued.incrementAndGet();
        return record(req, nowEpochSec, IssueResult.ok(token, kid, exp, tokenId));
    }

    private synchronized IssueResult record(IssueRequest req, long nowEpochSec, IssueResult r) {
        audit.add(new AuditEntry(System.currentTimeMillis(), "issue",
                req == null ? null : req.principal(), req == null ? null : req.id(),
                r.kid(), r.ok(), r.error(), r.reason()));
        return r;
    }

    /** 渲染审计记录为 JSONL 行（不含密钥/令牌原文，仅 tokenId 与 kid）。 */
    public synchronized String auditJsonl() {
        StringBuilder b = new StringBuilder();
        for (AuditEntry e : audit) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ts_ms", e.tsMs());
            m.put("action", e.action());
            m.put("principal", e.principal());
            m.put("token_id", e.tokenId());
            m.put("kid", e.kid());
            m.put("ok", e.ok());
            m.put("error", e.error());
            m.put("reason", e.reason());
            b.append(toJson(m)).append('\n');
        }
        return b.toString();
    }

    static String toJson(Map<String, Object> m) {
        StringBuilder b = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> e : m.entrySet()) {
            if (!first) b.append(',');
            first = false;
            b.append(CpJson.quote(e.getKey())).append(':');
            Object v = e.getValue();
            if (v == null) b.append("null");
            else if (v instanceof Boolean || v instanceof Number) b.append(v);
            else b.append(CpJson.quote(String.valueOf(v)));
        }
        return b.append('}').toString();
    }
}
