package dev.dubbox.core.gov;

import dev.dubbox.core.Hashes;

/**
 * Call Ledger 记录：元数据 + 分类/哈希，不落 payload 原文（白皮书 6.9 / 6.11）。
 * 一次调用一条（含重试次数、选中的端点、结果码、延迟、payload 摘要）。
 */
public final class CallRecord {
    private final long timestampMs;
    private final String side;
    private final String method;
    private final String principal;
    private final String tenant;
    private final String intent;
    private final String delegationHash;
    private final String schemaHash;
    private final String budgetId;
    private final int attempts;
    private final String endpoint;
    private final String status;
    private final int grpcCode;
    private final long latencyNanos;
    private final int requestBytes;
    private final byte[] requestBody;
    private volatile String requestSha256;
    private final String policyId;

    private CallRecord(Builder b) {
        this.timestampMs = b.timestampMs;
        this.side = b.side;
        this.method = b.method;
        this.principal = b.principal;
        this.tenant = b.tenant;
        this.intent = b.intent;
        this.delegationHash = b.delegationHash;
        this.schemaHash = b.schemaHash;
        this.budgetId = b.budgetId;
        this.attempts = b.attempts;
        this.endpoint = b.endpoint;
        this.status = b.status;
        this.grpcCode = b.grpcCode;
        this.latencyNanos = b.latencyNanos;
        this.requestBytes = b.requestBytes;
        this.requestBody = b.requestBody;
        this.requestSha256 = b.requestSha256;
        this.policyId = b.policyId;
    }

    private static final ThreadLocal<Builder> TL_BUILDER = ThreadLocal.withInitial(Builder::new);

    public static Builder builder() { return new Builder(); }

    /**
     * 热路径复用当前线程的 Builder（build() 会立即拷贝全部字段到不可变 CallRecord，
     * 不保留 Builder 引用），省去每次调用的对象分配。
     */
    public static Builder threadLocalBuilder() {
        Builder b = TL_BUILDER.get();
        b.reset();
        return b;
    }

    public long timestampMs() { return timestampMs; }
    public String side() { return side; }
    public String method() { return method; }
    public String principal() { return principal; }
    public String tenant() { return tenant; }
    public String intent() { return intent; }
    public String delegationHash() { return delegationHash; }
    public String schemaHash() { return schemaHash; }
    public String budgetId() { return budgetId; }
    public int attempts() { return attempts; }
    public String endpoint() { return endpoint; }
    public String status() { return status; }
    public int grpcCode() { return grpcCode; }
    public long latencyNanos() { return latencyNanos; }
    public int requestBytes() { return requestBytes; }
    /** 惰性摘要：异步 sink 在后台写线程计算，热路径不付 SHA-256 成本。 */
    public String requestSha256() {
        String v = requestSha256;
        if (v == null && requestBody != null) {
            v = Hashes.sha256Hex(requestBody);
            requestSha256 = v;
        }
        return v;
    }
    public String policyId() { return policyId; }

    /** 从预算令牌取 {@code id=} 段（不验签；验签在数据面 Budget 类）。 */
    public static String budgetIdOf(String token) {
        if (token == null) return null;
        for (String part : token.split(";")) {
            if (part.startsWith("id=")) return part.substring(3);
        }
        return null;
    }

    public String toJson() {
        StringBuilder b = new StringBuilder(320);
        b.append('{');
        Json.field(b, true, "ts_ms", timestampMs);
        Json.field(b, false, "side", side);
        Json.field(b, false, "method", method);
        Json.field(b, false, "principal", principal);
        Json.field(b, false, "tenant", tenant);
        Json.field(b, false, "intent", intent);
        Json.field(b, false, "delegation_sha256", delegationHash);
        Json.field(b, false, "schema_hash", schemaHash);
        Json.field(b, false, "budget_id", budgetId);
        Json.field(b, false, "attempts", attempts);
        Json.field(b, false, "endpoint", endpoint);
        Json.field(b, false, "status", status);
        Json.field(b, false, "grpc_code", grpcCode);
        Json.field(b, false, "latency_us", latencyNanos / 1000.0);
        Json.field(b, false, "request_bytes", requestBytes);
        Json.field(b, false, "request_sha256", requestSha256());
        Json.field(b, false, "policy_id", policyId);
        b.append('}');
        return b.toString();
    }

    public static final class Builder {
        private long timestampMs = System.currentTimeMillis();
        private String side;
        private String method;
        private String principal;
        private String tenant;
        private String intent;
        private String delegationHash;
        private String schemaHash;
        private String budgetId;
        private int attempts;
        private String endpoint;
        private String status;
        private int grpcCode;
        private long latencyNanos;
        private int requestBytes;
        private byte[] requestBody;
        private String requestSha256;
        private String policyId;

        public Builder timestampMs(long v) { this.timestampMs = v; return this; }
        public Builder side(String v) { this.side = v; return this; }
        public Builder method(String v) { this.method = v; return this; }
        public Builder principal(String v) { this.principal = v; return this; }
        public Builder tenant(String v) { this.tenant = v; return this; }
        public Builder intent(String v) { this.intent = v; return this; }
        public Builder delegationHash(String v) { this.delegationHash = v; return this; }
        public Builder schemaHash(String v) { this.schemaHash = v; return this; }
        public Builder budgetId(String v) { this.budgetId = v; return this; }
        public Builder attempts(int v) { this.attempts = v; return this; }
        public Builder endpoint(String v) { this.endpoint = v; return this; }
        public Builder status(String v) { this.status = v; return this; }
        public Builder grpcCode(int v) { this.grpcCode = v; return this; }
        public Builder latencyNanos(long v) { this.latencyNanos = v; return this; }
        public Builder requestBytes(int v) { this.requestBytes = v; return this; }
        /** 仅传原始 body 引用，摘要延迟到写线程/首次访问时计算。 */
        public Builder requestBody(byte[] v) { this.requestBody = v; return this; }
        public Builder requestSha256(String v) { this.requestSha256 = v; return this; }
        public Builder policyId(String v) { this.policyId = v; return this; }
        public CallRecord build() { return new CallRecord(this); }

        private void reset() {
            timestampMs = System.currentTimeMillis();
            side = null;
            method = null;
            principal = null;
            tenant = null;
            intent = null;
            delegationHash = null;
            schemaHash = null;
            budgetId = null;
            attempts = 0;
            endpoint = null;
            status = null;
            grpcCode = 0;
            latencyNanos = 0;
            requestBytes = 0;
            requestBody = null;
            requestSha256 = null;
            policyId = null;
        }
    }
}
