package dev.dubbox.core.gov;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** 均衡器 2/3：无状态轮询（健康端点集变化时索引对当前长度取模，自然重排）。 */
public final class RoundRobinBalancer implements Balancer {
    private final AtomicInteger next = new AtomicInteger();

    @Override
    public String name() { return "round_robin"; }

    @Override
    public Endpoint pick(List<Endpoint> healthyEndpoints) {
        if (healthyEndpoints == null || healthyEndpoints.isEmpty()) return null;
        int i = Math.floorMod(next.getAndIncrement(), healthyEndpoints.size());
        return healthyEndpoints.get(i);
    }
}
