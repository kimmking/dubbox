package dev.dubbox.core.gov;

/** 单方法策略（来自控制面 DubboxPolicy.methods[method]）：deny 优先于一切。 */
public record MethodPolicy(boolean deny, String policyId, String fixHint, int maxQpsPerPrincipal) {
    public MethodPolicy {
        if (policyId == null) policyId = "";
        if (fixHint == null) fixHint = "";
        if (maxQpsPerPrincipal < 0) maxQpsPerPrincipal = 0;
    }

    public static MethodPolicy allow() { return new MethodPolicy(false, "", "", 0); }

    public static MethodPolicy deny(String policyId, String fixHint) {
        return new MethodPolicy(true, policyId, fixHint, 0);
    }
}
