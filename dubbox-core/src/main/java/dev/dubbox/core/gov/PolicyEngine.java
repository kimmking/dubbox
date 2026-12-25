package dev.dubbox.core.gov;

import java.util.Map;

/**
 * 策略评估引擎 SPI（白皮书 6.7 / ROADMAP 主题 5）：把「可插拔的策略判定点」从内核热路径解耦。
 *
 * <p>实现（零第三方依赖）：
 * <ul>
 *   <li>{@link SnapshotPolicyEngine} —— 本地策略快照（xDS {@link PolicySource} / LKG PolicyCache）；</li>
 *   <li>{@link LocalYamlPolicyEngine} —— 本地 YAML 规则；</li>
 *   <li>{@link HttpPolicyEngine#opa} / {@link OpaPolicyEngine} —— OPA REST Data API；</li>
 *   <li>{@link HttpPolicyEngine#cedar} / {@link CedarPolicyEngine} —— Cedar authorize API。</li>
 * </ul>
 * 远端引擎失败（超时 / 非 200 / 解析不了）一律 fail-closed 返回 deny；是否把 deny 变成错误由调用方决定。
 * 两套输入形态（{@link Input} 供 GovernedClient 热路径、{@link RequestContext} 供完整上下文评估）
 * 通过 default 方法互桥，实现对端兼容。
 */
public interface PolicyEngine {
    Decision evaluate(Input input);

    /** 完整上下文形态（method/principal/tenant/intent/bodyBytes/headers）。 */
    default Decision evaluate(RequestContext context) {
        return evaluate(Input.of(context.method(), context.principal(), false, context.bodyBytes(), System.currentTimeMillis()));
    }

    /** 默认全放行（用于对照基线）。 */
    static PolicyEngine allowAll() { return ctx -> Decision.ALLOW; }

    /** 判定输入（只读快照；不含 payload 原文，避免把请求体带进远端策略引擎）。 */
    record Input(String method, String principal, boolean write, int bodyBytes, long nowMs) {
        public static Input of(String method, String principal, boolean write, int bodyBytes, long nowMs) {
            return new Input(method == null ? "" : method, principal == null ? "" : principal, write, bodyBytes, nowMs);
        }
    }

    record RequestContext(String method, String principal, String tenant, String intent,
                          int bodyBytes, Map<String, String> headers) {}

    record Decision(boolean allow, String policyId, String fixHint) {
        public static final Decision ALLOW = new Decision(true, null, null);

        public static Decision allowed() {
            return ALLOW;
        }

        public static Decision deny(String policyId, String fixHint) {
            return new Decision(false, policyId == null ? "" : policyId, fixHint == null ? "" : fixHint);
        }
    }
}
