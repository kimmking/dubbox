package dev.dubbox.core;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一次调用的信封（spec/dubbox-1.md §3）：不可变，deadline 必填；
 * {@code principal} 只由传输层注入，客户端自设即拒绝（由 {@link EnvelopeValidator} 表达）。
 */
public final class CallContext {
    public static final String VERSION = "1";

    private final long deadlineMs;
    private final String schemaHash;
    private final String idempotencyKey;
    private final String tenant;
    private final String intent;
    private final String delegation;
    private final String budgetToken;
    private final String principal;
    private final int retryBudgetPct;
    private final boolean write;
    // 服务端 handler 可在重放命中时标记：传输层据此在响应 HEADERS 追加 dubbox-idempotent-replay: true（spec 0.6 §6.1）
    private boolean idempotentReplay;
    // 主题 15：toHeaders() 结果缓存（CallContext 其余字段不可变；传输层只读该 Map）
    private Map<String, String> headers;

    private CallContext(Builder b) {
        this.deadlineMs = b.deadlineMs;
        this.schemaHash = b.schemaHash;
        this.idempotencyKey = b.idempotencyKey;
        this.tenant = b.tenant;
        this.intent = b.intent;
        this.delegation = b.delegation;
        this.budgetToken = b.budgetToken;
        this.principal = b.principal;
        this.retryBudgetPct = b.retryBudgetPct;
        this.write = b.write;
    }

    public static Builder builder(long deadlineMs) {
        return new Builder(deadlineMs);
    }

    public long deadlineMs() { return deadlineMs; }
    public String schemaHash() { return schemaHash; }
    public String idempotencyKey() { return idempotencyKey; }
    public String tenant() { return tenant; }
    public String intent() { return intent; }
    public String delegation() { return delegation; }
    public String budgetToken() { return budgetToken; }
    public String principal() { return principal; }
    public int retryBudgetPct() { return retryBudgetPct; }
    public boolean write() { return write; }

    /** 标记本次响应为首个成功结果的重放（由服务端幂等层在 handler 内调用）。 */
    public void markIdempotentReplay() { this.idempotentReplay = true; }

    public boolean idempotentReplay() { return idempotentReplay; }

    /**
     * 序列化为 HTTP 头集（小写头名）。principal 只在传输层注入时才写。
     *
     * <p>主题 15：结果按 CallContext 实例缓存（CallContext 除 idempotentReplay 标记外不可变）；
     * 调用方 MUST NOT 修改返回的 Map（传输层只读）。</p>
     */
    public Map<String, String> toHeaders() {
        Map<String, String> cached = this.headers;
        if (cached != null) return cached;
        Map<String, String> h = new LinkedHashMap<>();
        h.put("dubbox-version", VERSION);
        h.put("dubbox-deadline", Long.toString(deadlineMs));
        if (schemaHash != null) h.put("dubbox-schema-hash", schemaHash);
        if (idempotencyKey != null) h.put("dubbox-idempotency-key", idempotencyKey);
        if (budgetToken != null) h.put("dubbox-budget", budgetToken);
        if (tenant != null) h.put("dubbox-tenant", tenant);
        if (intent != null) h.put("dubbox-intent", intent);
        if (delegation != null) h.put("dubbox-delegation", delegation);
        if (retryBudgetPct != 10) h.put("dubbox-retry-budget", retryBudgetPct + "%");
        if (principal != null) h.put("dubbox-principal", principal);
        this.headers = h;
        return h;
    }

    /** 从 HTTP 头集解析（仅用于服务端读取；校验由 EnvelopeValidator 负责）。快路径：直赋字段。 */
    public static CallContext fromHeaders(Map<String, String> headers) {
        Builder b = new Builder(0);
        String dl = headers.get("dubbox-deadline");
        b.deadlineMs = dl == null ? 0 : Long.parseLong(dl);
        b.schemaHash = headers.get("dubbox-schema-hash");
        b.idempotencyKey = headers.get("dubbox-idempotency-key");
        b.tenant = headers.get("dubbox-tenant");
        b.intent = headers.get("dubbox-intent");
        b.delegation = headers.get("dubbox-delegation");
        b.budgetToken = headers.get("dubbox-budget");
        b.principal = headers.get("dubbox-principal");
        String rb = headers.get("dubbox-retry-budget");
        if (rb != null) b.retryBudgetPct = Integer.parseInt(rb.replace("%", ""));
        return new CallContext(b);
    }

    /**
     * 服务端从线上头集构造信封，并注入传输层得到的 principal（mTLS SPIFFE ID）。
     * {@code principal} 只来自 TLS 对端证书，不来自可被客户端伪造的 header。
     */
    public static CallContext fromWire(Map<String, String> headers, String injectedPrincipal) {
        Builder b = new Builder(0);
        String dl = headers.get("dubbox-deadline");
        b.deadlineMs = dl == null ? 0 : Long.parseLong(dl);
        b.schemaHash = headers.get("dubbox-schema-hash");
        b.idempotencyKey = headers.get("dubbox-idempotency-key");
        b.tenant = headers.get("dubbox-tenant");
        b.intent = headers.get("dubbox-intent");
        b.delegation = headers.get("dubbox-delegation");
        b.budgetToken = headers.get("dubbox-budget");
        b.principal = injectedPrincipal;
        String rb = headers.get("dubbox-retry-budget");
        if (rb != null) {
            try { b.retryBudgetPct = Integer.parseInt(rb.replace("%", "")); }
            catch (NumberFormatException ignored) { /* 由 EnvelopeValidator 之外保持默认 */ }
        }
        return new CallContext(b);
    }

    /** 轻量解析：只取 handler 实际需要的字段（deadline + schemaHash），跳过其余头。 */
    public static CallContext fromHeadersFast(Map<String, String> headers) {
        Builder b = new Builder(0);
        String dl = headers.get("dubbox-deadline");
        b.deadlineMs = dl == null ? 0 : Long.parseLong(dl);
        b.schemaHash = headers.get("dubbox-schema-hash");
        return new CallContext(b);
    }

    public static final class Builder {
        private long deadlineMs;
        private String schemaHash;
        private String idempotencyKey;
        private String tenant;
        private String intent;
        private String delegation;
        private String budgetToken;
        private String principal;
        private int retryBudgetPct = 10;
        private boolean write;

        private Builder(long deadlineMs) { this.deadlineMs = deadlineMs; }

        public Builder schemaHash(String v) { this.schemaHash = v; return this; }
        public Builder idempotencyKey(String v) { this.idempotencyKey = v; return this; }
        public Builder tenant(String v) { this.tenant = v; return this; }
        public Builder intent(String v) { this.intent = v; return this; }
        public Builder delegation(String v) { this.delegation = v; return this; }
        public Builder budgetToken(String v) { this.budgetToken = v; return this; }
        public Builder principal(String v) { this.principal = v; return this; }
        public Builder retryBudgetPct(int v) { this.retryBudgetPct = v; return this; }
        public Builder write(boolean v) { this.write = v; return this; }
        public CallContext build() { return new CallContext(this); }
    }
}
