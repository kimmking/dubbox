package dev.dubbox.core.gov;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 控制面下发的 DubboxPolicy 快照（不可变，版本严格单调）。
 * 字段与 E5 实验的 proto 对齐：retryBudgetRatio / retryableCodes / maxMessageBytes / methods。
 * 默认值：重试预算 10%、可重试状态码 {UNAVAILABLE=14}、单消息 4 MiB、无方法级拒绝。
 */
public final class PolicySnapshot {
    public static final double DEFAULT_RETRY_RATIO = 0.10;
    public static final long DEFAULT_MAX_MESSAGE_BYTES = 4L * 1024 * 1024;
    public static final Set<Integer> DEFAULT_RETRYABLE_CODES = Set.of(14);

    private static final PolicySnapshot DEFAULTS = new PolicySnapshot(
            0, DEFAULT_RETRY_RATIO, DEFAULT_RETRYABLE_CODES, DEFAULT_MAX_MESSAGE_BYTES, Map.of());

    private final long version;
    private final double retryBudgetRatio;
    private final Set<Integer> retryableCodes;
    private final long maxMessageBytes;
    private final Map<String, MethodPolicy> methods;

    public PolicySnapshot(long version, double retryBudgetRatio, Set<Integer> retryableCodes,
                          long maxMessageBytes, Map<String, MethodPolicy> methods) {
        this.version = version;
        this.retryBudgetRatio = clampRatio(retryBudgetRatio);
        this.retryableCodes = retryableCodes == null ? DEFAULT_RETRYABLE_CODES : Set.copyOf(retryableCodes);
        this.maxMessageBytes = maxMessageBytes <= 0 ? DEFAULT_MAX_MESSAGE_BYTES : maxMessageBytes;
        this.methods = methods == null ? Map.of() : Map.copyOf(methods);
    }

    private static double clampRatio(double r) {
        if (Double.isNaN(r) || r < 0) return 0;
        if (r > 1) return 1;
        return r;
    }

    public static PolicySnapshot defaults() { return DEFAULTS; }

    public static Builder builder(long version) { return new Builder(version); }

    public long version() { return version; }
    public double retryBudgetRatio() { return retryBudgetRatio; }
    public Set<Integer> retryableCodes() { return retryableCodes; }
    public long maxMessageBytes() { return maxMessageBytes; }
    public Map<String, MethodPolicy> methods() { return methods; }

    /**
     * @param method 形如 {@code pkg.Service/Method}（有无前导 {@code /} 均可，兼容控制面两种写法）；
     *               无策略返回 null（允许）。
     */
    public MethodPolicy method(String method) {
        if (method == null || methods.isEmpty()) return null; // 主题 15：空策略表零分配快路径（原实现对无前导 / 的方法每次拼接 "/" + method）
        MethodPolicy p = methods.get(method);
        if (p != null) return p;
        if (method.startsWith("/")) return methods.get(method.substring(1));
        return methods.get("/" + method);
    }

    public static final class Builder {
        private final long version;
        private double retryBudgetRatio = DEFAULT_RETRY_RATIO;
        private Set<Integer> retryableCodes = DEFAULT_RETRYABLE_CODES;
        private long maxMessageBytes = DEFAULT_MAX_MESSAGE_BYTES;
        private final Map<String, MethodPolicy> methods = new TreeMap<>();

        private Builder(long version) { this.version = version; }

        public Builder retryBudgetRatio(double v) { this.retryBudgetRatio = v; return this; }
        public Builder retryableCodes(Integer... codes) {
            this.retryableCodes = codes.length == 0 ? Set.of() : Set.of(codes);
            return this;
        }
        public Builder maxMessageBytes(long v) { this.maxMessageBytes = v; return this; }
        public Builder method(String method, MethodPolicy policy) {
            this.methods.put(method, policy);
            return this;
        }
        public Builder deny(String method, String policyId, String fixHint) {
            this.methods.put(method, MethodPolicy.deny(policyId, fixHint));
            return this;
        }
        public PolicySnapshot build() {
            return new PolicySnapshot(version, retryBudgetRatio, retryableCodes, maxMessageBytes, methods);
        }
    }
}
