package dev.dubbox.core.gov;

import dev.dubbox.core.DubboxException;
import java.util.List;

/**
 * 均衡器扩展点（仅 3 个内置：pick_first / round_robin / ewma_least_loaded）。
 * 输入已过滤健康的端点列表；无可用端点返回 {@code null}。
 */
public interface Balancer {
    String name();

    Endpoint pick(List<Endpoint> healthyEndpoints);

    /** 选中后、发起尝试前调用（ewma 用于 in-flight 计数）。 */
    default void onStart(Endpoint endpoint) {}

    /** 尝试结束回调；成功 error 为 null。 */
    default void onResult(Endpoint endpoint, long latencyNanos, DubboxException error) {}
}
