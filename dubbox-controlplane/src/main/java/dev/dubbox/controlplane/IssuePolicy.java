package dev.dubbox.controlplane;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 签发授权策略（spec 0.7 §5.1，非规范性部署细节的参考实现）：
 * 只有显式登记的 principal 前缀/全名可申请令牌，且申请额度不得超过配置上限。
 * 默认拒绝（fail-closed）：未登记的 principal 一律拒绝。
 */
public final class IssuePolicy {
    private final Set<String> allowedPrincipals = new LinkedHashSet<>();
    private final Set<String> allowedPrefixes = new LinkedHashSet<>();
    private long maxCalls = 100_000;
    private long maxBytes = 64L * 1024 * 1024;
    private long maxCost = 10_000_000;
    private int maxDepth = 8;
    private long maxTtlSeconds = 3600;

    public IssuePolicy allow(String principal) {
        allowedPrincipals.add(principal);
        return this;
    }

    public IssuePolicy allowPrefix(String prefix) {
        allowedPrefixes.add(prefix);
        return this;
    }

    public IssuePolicy caps(long maxCalls, long maxBytes, long maxCost, int maxDepth, long maxTtlSeconds) {
        this.maxCalls = maxCalls;
        this.maxBytes = maxBytes;
        this.maxCost = maxCost;
        this.maxDepth = maxDepth;
        this.maxTtlSeconds = maxTtlSeconds;
        return this;
    }

    public long maxCalls() { return maxCalls; }
    public long maxBytes() { return maxBytes; }
    public long maxCost() { return maxCost; }
    public int maxDepth() { return maxDepth; }
    public long maxTtlSeconds() { return maxTtlSeconds; }

    /** 返回 null 表示允许；否则返回拒绝原因（用于审计与错误体 details.reason）。 */
    public String check(String principal, long calls, long bytes, long cost, int depth, long ttlSeconds) {
        if (principal == null || principal.isBlank()) return "principal_missing";
        boolean ok = allowedPrincipals.contains(principal);
        if (!ok) {
            for (String p : allowedPrefixes) {
                if (principal.startsWith(p)) { ok = true; break; }
            }
        }
        if (!ok) return "principal_not_allowed";
        if (calls <= 0 || calls > maxCalls) return "calls_exceeds_cap";
        if (bytes <= 0 || bytes > maxBytes) return "bytes_exceeds_cap";
        if (cost <= 0 || cost > maxCost) return "cost_exceeds_cap";
        if (depth < 0 || depth > maxDepth) return "depth_exceeds_cap";
        if (ttlSeconds <= 0 || ttlSeconds > maxTtlSeconds) return "ttl_exceeds_cap";
        return null;
    }
}
