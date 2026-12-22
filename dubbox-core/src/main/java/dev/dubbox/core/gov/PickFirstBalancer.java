package dev.dubbox.core.gov;

import java.util.List;

/** 均衡器 1/3：总是选第一个健康端点（单实例或主备）。 */
public final class PickFirstBalancer implements Balancer {
    @Override
    public String name() { return "pick_first"; }

    @Override
    public Endpoint pick(List<Endpoint> healthyEndpoints) {
        return healthyEndpoints == null || healthyEndpoints.isEmpty() ? null : healthyEndpoints.get(0);
    }
}
