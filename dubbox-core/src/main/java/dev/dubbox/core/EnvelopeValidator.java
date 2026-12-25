package dev.dubbox.core;

import java.util.Map;
import java.util.Set;

/**
 * 信封校验（spec/dubbox-1.md §3，规则以 E1 50/50 断言为准）：
 * 未知 {@code dubbox-*} 头 MUST 拒绝；deadline 必填且未过期；写方法幂等键必填；
 * {@code dubbox-principal} 只由传输层注入。校验失败抛 {@link DubboxException}。
 */
public final class EnvelopeValidator {
    public static final Set<String> KNOWN_HEADERS = Set.of(
            "dubbox-version", "dubbox-deadline", "dubbox-schema-hash",
            "dubbox-idempotency-key", "dubbox-budget", "dubbox-principal",
            "dubbox-tenant", "dubbox-intent", "dubbox-delegation", "dubbox-retry-budget");

    private EnvelopeValidator() {}

    /**
     * @param headers            请求头集（小写头名）
     * @param method             调用路径，如 {@code /pkg.Service/Method}（用于幂等键缺失的 metadata）
     * @param write              是否写方法
     * @param expectedSchemaHash 服务端期望的 descriptor 哈希；{@code null} 表示不校验
     * @param nowMs              当前 Unix 毫秒
     *
     * <p>判定顺序（spec 0.6 §3 处理规则 5，GA-22）：客户端自设 principal → 未知 dubbox-* 头 →
     * version → deadline（必填/非法/过期）→ schema-hash → 写方法幂等键。路由存在性（UNKNOWN_METHOD）、
     * 预算令牌验签（BUDGET_INVALID）、策略 deny、max_message_bytes、max_qps_per_principal 由传输层按顺序在
     * 本校验前后执行（见 spec §4.5 与 §3 规则 5）。同一调用只报第一个命中项。</p>
     */
    public static void validate(Map<String, String> headers, String method, boolean write,
                                String expectedSchemaHash, long nowMs) {
        // 1) principal 客户端自设即拒绝（传输层注入的值由服务端单独写入，不走此校验）
        if (headers.containsKey("dubbox-principal")) throw DubboxException.principalClientSupplied();
        // 2) 未知 dubbox-* 头拒绝（非 dubbox- 前缀的未知头忽略）
        for (String name : headers.keySet()) {
            if (name.startsWith("dubbox-") && !KNOWN_HEADERS.contains(name)) {
                throw DubboxException.unknownHeader(name);
            }
        }
        // 3) version 必填且为 1
        String version = headers.get("dubbox-version");
        if (version == null) throw DubboxException.versionRequired();
        if (!"1".equals(version)) throw DubboxException.versionUnsupported(version);
        // 4) deadline 必填、为整数、未过期
        String dl = headers.get("dubbox-deadline");
        if (dl == null) throw DubboxException.deadlineRequired();
        long deadlineMs;
        try {
            deadlineMs = Long.parseLong(dl);
        } catch (NumberFormatException e) {
            throw DubboxException.deadlineInvalid(dl);
        }
        if (deadlineMs <= nowMs) throw DubboxException.deadlineExpired(deadlineMs);
        // 5) schema-hash 必填且与服务端期望一致
        String hash = headers.get("dubbox-schema-hash");
        if (hash == null) throw DubboxException.schemaHashRequired();
        if (expectedSchemaHash != null && !expectedSchemaHash.equals(hash)) {
            throw DubboxException.schemaMismatch(expectedSchemaHash, hash);
        }
        // 6) 写方法幂等键必填
        if (write && (headers.get("dubbox-idempotency-key") == null
                || headers.get("dubbox-idempotency-key").isBlank())) {
            throw DubboxException.idempotencyKeyRequired(method);
        }
    }
}
