package dev.dubbox.core.gov;

import java.util.Map;

/**
 * 策略评估点 SPI（白皮书 6.7）：在控制面下发的 {@link PolicySnapshot} 之外，
 * 按调用主体/方法/属性做外部策略决策（本地 YAML / OPA / Cedar 三种接入形态）。
 * 实现须在请求热路径上低延迟、失败关闭（或显式声明 fail-open），不阻塞也不缓存过期决策。
 */
@FunctionalInterface
public interface PolicyEngine {
    Decision evaluate(RequestContext context);

    /** 默认全放行（用于对照基线）。 */
    static PolicyEngine allowAll() { return ctx -> Decision.ALLOW; }

    record RequestContext(String method, String principal, String tenant, String intent,
                          int bodyBytes, Map<String, String> headers) {}

    record Decision(boolean allow, String policyId, String fixHint) {
        public static final Decision ALLOW = new Decision(true, null, null);

        public static Decision deny(String policyId, String fixHint) {
            return new Decision(false, policyId, fixHint);
        }
    }
}
