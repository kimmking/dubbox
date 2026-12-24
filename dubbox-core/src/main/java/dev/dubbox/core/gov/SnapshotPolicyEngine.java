package dev.dubbox.core.gov;

/**
 * 本地策略引擎：读 {@link PolicySource}（xDS 下发 / LKG {@link PolicyCache}）的方法级 deny 规则。
 * 与内核既有语义一致：`deny=true` → {@code DUBBOX_POLICY_DENIED}，其余放行（限额由内核路径单独执行）。
 */
public final class SnapshotPolicyEngine implements PolicyEngine {
    private final PolicySource source;

    public SnapshotPolicyEngine(PolicySource source) {
        if (source == null) throw new IllegalArgumentException("policySource required");
        this.source = source;
    }

    @Override
    public Decision evaluate(Input input) {
        PolicySnapshot snap = source.current();
        MethodPolicy mp = snap.method(input.method());
        if (mp != null && mp.deny()) {
            return Decision.deny(mp.policyId(), mp.fixHint());
        }
        return Decision.allowed();
    }
}