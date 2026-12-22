package dev.dubbox.core.gov;

import java.util.ArrayList;
import java.util.List;

/** 一个服务的端点集快照（不可变）：Resolver 按 watch 增量替换整个快照。 */
public record EndpointSet(String service, long version, List<Endpoint> endpoints) {
    public EndpointSet {
        if (service == null || service.isBlank()) throw new IllegalArgumentException("service required");
        endpoints = endpoints == null ? List.of() : List.copyOf(endpoints);
    }

    public static EndpointSet of(String service, Endpoint... endpoints) {
        return new EndpointSet(service, 1, List.of(endpoints));
    }

    /** 只返回健康端点；按权重展开吗？不——权重由均衡器消费，这里只过滤健康。 */
    public List<Endpoint> healthy() {
        List<Endpoint> out = new ArrayList<>(endpoints.size());
        for (Endpoint e : endpoints) {
            if (e.healthy()) out.add(e);
        }
        return out;
    }
}
