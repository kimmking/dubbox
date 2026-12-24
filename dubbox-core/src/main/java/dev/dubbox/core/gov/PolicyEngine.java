package dev.dubbox.core.gov;

/**
 * 策略评估引擎 SPI（ROADMAP 主题 5）：把「可插拔的策略判定点」从内核热路径解耦。
 *
 * <p>实现（零第三方依赖）：
 * <ul>
 *   <li>{@link SnapshotPolicyEngine} —— 本地策略快照（xDS {@link PolicySource} / LKG PolicyCache）；</li>
 *   <li>{@link HttpPolicyEngine#opa} —— OPA（`POST /v1/data/{path}`，读 {@code result}）；</li>
 *   <li>{@link HttpPolicyEngine#cedar} —— Cedar（`POST /v1/is_authorized`，读 {@code decision}）。</li>
 * </ul>
 * 远端引擎失败（超时 / 非 200 / 解析不了）一律 fail-closed 返回 deny；是否把 deny 变成错误由调用方决定。
 */
public interface PolicyEngine {
    Decision evaluate(Input input);

    /** 判定输入（只读快照；不含 payload 原文，避免把请求体带进远端策略引擎）。 */
    record Input(String method, String principal, boolean write, int bodyBytes, long nowMs) {
        public static Input of(String method, String principal, boolean write, int bodyBytes, long nowMs) {
            return new Input(method == null ? "" : method, principal == null ? "" : principal, write, bodyBytes, nowMs);
        }
    }

    record Decision(boolean allow, String policyId, String fixHint) {
        public static Decision allowed() {
            return new Decision(true, null, null);
        }

        public static Decision deny(String policyId, String fixHint) {
            return new Decision(false, policyId == null ? "" : policyId, fixHint == null ? "" : fixHint);
        }
    }
}