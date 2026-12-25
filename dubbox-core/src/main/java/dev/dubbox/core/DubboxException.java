package dev.dubbox.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 两层错误模型（spec/dubbox-1.md §4）：
 * 基础码 = gRPC 状态码（生态兼容）；语义 reason = {@code DUBBOX_*} 字符串；
 * 每个错误 MUST 携带 {@code retryable}、{@code retry_after_ms}、{@code fix_hint}。
 */
public final class DubboxException extends RuntimeException {
    private final String code;
    private final String grpc;
    private final int grpcCode;
    private final int httpStatus;
    private final boolean retryable;
    private final long retryAfterMs;
    private final String fixHint;
    private final Map<String, String> details;

    private DubboxException(String code, String grpc, int grpcCode, int httpStatus,
                            boolean retryable, long retryAfterMs, String fixHint,
                            Map<String, String> details) {
        super(code + ": " + fixHint);
        this.code = code;
        this.grpc = grpc;
        this.grpcCode = grpcCode;
        this.httpStatus = httpStatus;
        this.retryable = retryable;
        this.retryAfterMs = retryAfterMs;
        this.fixHint = fixHint;
        this.details = Collections.unmodifiableMap(new LinkedHashMap<>(details));
    }

    public static DubboxException of(String code, String grpc, int grpcCode, int httpStatus,
                                     boolean retryable, long retryAfterMs, String fixHint,
                                     Map<String, String> details) {
        return new DubboxException(code, grpc, grpcCode, httpStatus, retryable, retryAfterMs, fixHint, details);
    }

    // ---- spec §4.2 注册表工厂 ----

    public static DubboxException versionRequired() {
        return of("DUBBOX_VERSION_REQUIRED", "invalid_argument", 3, 400, false, 0,
                "Add dubbox-version: 1 to the request headers.", Map.of());
    }

    public static DubboxException versionUnsupported(String version) {
        return of("DUBBOX_VERSION_UNSUPPORTED", "invalid_argument", 3, 400, false, 0,
                "Upgrade the client SDK to Dubbox/1.", Map.of("version", version));
    }

    public static DubboxException deadlineRequired() {
        return of("DUBBOX_DEADLINE_REQUIRED", "invalid_argument", 3, 400, false, 0,
                "Set dubbox-deadline to an absolute Unix millisecond timestamp.", Map.of());
    }

    public static DubboxException deadlineInvalid(String value) {
        return of("DUBBOX_DEADLINE_INVALID", "invalid_argument", 3, 400, false, 0,
                "dubbox-deadline must be a 10-digit decimal Unix millisecond timestamp.", Map.of("value", value));
    }

    public static DubboxException deadlineExpired(long deadlineMs) {
        return of("DUBBOX_DEADLINE_EXPIRED", "deadline_exceeded", 4, 504, false, 0,
                "Re-issue the call with a future dubbox-deadline.", Map.of("deadline_ms", Long.toString(deadlineMs)));
    }

    public static DubboxException schemaHashRequired() {
        return of("DUBBOX_SCHEMA_HASH_REQUIRED", "invalid_argument", 3, 400, false, 0,
                "Add dubbox-schema-hash (SHA-256 hex of the service descriptor).", Map.of());
    }

    public static DubboxException schemaMismatch(String expected, String actual) {
        return of("DUBBOX_SCHEMA_MISMATCH", "invalid_argument", 3, 400, false, 0,
                "Regenerate the client stub from the published descriptor.",
                Map.of("expected_hash", expected, "actual_hash", actual));
    }

    public static DubboxException idempotencyKeyRequired(String method) {
        return of("DUBBOX_IDEMPOTENCY_KEY_REQUIRED", "invalid_argument", 3, 400, false, 0,
                "Attach a stable dubbox-idempotency-key to make the write retry-safe.", Map.of("method", method));
    }

    public static DubboxException unknownHeader(String header) {
        return of("DUBBOX_UNKNOWN_HEADER", "invalid_argument", 3, 400, false, 0,
                "Remove the unknown dubbox-* header or upgrade the client SDK.", Map.of("header", header));
    }

    public static DubboxException principalClientSupplied() {
        return of("DUBBOX_PRINCIPAL_CLIENT_SUPPLIED", "permission_denied", 7, 403, false, 0,
                "Remove the header; principal is injected from the mTLS layer only.", Map.of());
    }

    public static DubboxException policyDenied(String policyId) {
        return policyDenied(policyId, null);
    }

    public static DubboxException policyDenied(String policyId, String fixHint) {
        String hint = (fixHint == null || fixHint.isBlank())
                ? "Request an exemption via the control plane (policy_id below)."
                : fixHint;
        Map<String, String> md = new LinkedHashMap<>();
        md.put("policy_id", policyId == null ? "" : policyId);
        md.put("fix_hint", hint);
        return of("DUBBOX_POLICY_DENIED", "permission_denied", 7, 403, false, 0, hint, md);
    }

    public static DubboxException budgetExhausted(String scope, long limit, long retryAfterMs) {
        return of("DUBBOX_BUDGET_EXHAUSTED", "resource_exhausted", 8, 429, false, retryAfterMs,
                "Do not retry this call; request a new budget token from the control plane.",
                Map.of("scope", scope, "limit", Long.toString(limit), "retry_after_ms", Long.toString(retryAfterMs)));
    }

    /** 预算令牌验签/过期/未知 kid/格式非法（spec 0.6 §5，GA-16）：3/400，不重试；details 带 cause（+ token_id）。 */
    public static DubboxException budgetInvalid(String cause, String tokenId) {
        Map<String, String> md = new LinkedHashMap<>();
        md.put("cause", cause == null ? "malformed" : cause);
        if (tokenId != null && !tokenId.isBlank()) md.put("token_id", tokenId);
        return of("DUBBOX_BUDGET_INVALID", "invalid_argument", 3, 400, false, 0,
                "Request a fresh dubbox-budget token from the control plane; do not edit or reuse expired tokens.", md);
    }

    /** 幂等键冲突：同一键携带不同 payload（spec 0.6 §6.1，GA-23）：6/409，不重试；details 带 method/key。 */
    public static DubboxException idempotencyConflict(String method, String key) {
        Map<String, String> md = new LinkedHashMap<>();
        md.put("method", method == null ? "" : method);
        md.put("key", key == null ? "" : key);
        return of("DUBBOX_IDEMPOTENCY_CONFLICT", "already_exists", 6, 409, false, 0,
                "Use a new dubbox-idempotency-key for a different request payload.", md);
    }

    public static DubboxException unknownMethod(String method) {
        return of("DUBBOX_UNKNOWN_METHOD", "not_found", 5, 404, false, 0,
                "Check the service name and method name against the published descriptor.", Map.of("method", method));
    }

    /** 客户端侧可重试失败：无健康端点、建连失败、连接中断等（UNAVAILABLE / 503 / retryable=true）。 */
    public static DubboxException unavailable(String method) {
        Map<String, String> md = method == null || method.isBlank() ? Map.of() : Map.of("method", method);
        return of("DUBBOX_UNAVAILABLE", "unavailable", 14, 503, true, 100,
                "Retry with backoff or pick another endpoint; check endpoint health and dubbox-deadline.", md);
    }

    /** 策略 max_message_bytes 超限（spec §4.5）：413 / RESOURCE_EXHAUSTED，不重试。 */
    public static DubboxException messageTooLarge(long limitBytes, long actualBytes) {
        Map<String, String> md = new LinkedHashMap<>();
        md.put("limit_bytes", Long.toString(limitBytes));
        md.put("actual_bytes", Long.toString(actualBytes));
        return of("DUBBOX_MESSAGE_TOO_LARGE", "resource_exhausted", 8, 413, false, 0,
                "Split the payload or raise policy max_message_bytes via the control plane.", md);
    }

    /** 策略 max_qps_per_principal 超限（spec §4.5）：429 / RESOURCE_EXHAUSTED，可重试。 */
    public static DubboxException rateLimited(long limitQps, long retryAfterMs) {
        Map<String, String> md = new LinkedHashMap<>();
        md.put("limit_qps", Long.toString(limitQps));
        md.put("retry_after_ms", Long.toString(retryAfterMs));
        return of("DUBBOX_RATE_LIMITED", "resource_exhausted", 8, 429, true, retryAfterMs,
                "Back off for retry_after_ms, then retry; reduce the call rate for this method/principal.", md);
    }

    public static DubboxException internal(String message) {
        return of("DUBBOX_INTERNAL", "internal", 13, 500, true, 0, message, Map.of());
    }

    public String code() { return code; }
    public String grpc() { return grpc; }
    public int grpcCode() { return grpcCode; }
    public int httpStatus() { return httpStatus; }
    public boolean retryable() { return retryable; }
    public long retryAfterMs() { return retryAfterMs; }
    public String fixHint() { return fixHint; }
    public Map<String, String> details() { return details; }
}
