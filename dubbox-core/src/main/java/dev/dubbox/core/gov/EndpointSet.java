package dev.dubbox.core.gov;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 一个服务的端点集快照（不可变）：Resolver 按 watch 增量替换整个快照。
 *
 * <p>主题 15（性能残留收口）：健康端点列表在构造时一次性过滤并缓存，{@link #healthy()}
 * 热路径零分配（原实现每次调用新建 {@code ArrayList} 并迭代）。</p>
 */
public final class EndpointSet {
    private final String service;
    private final long version;
    private final List<Endpoint> endpoints;
    private final List<Endpoint> healthy;

    public EndpointSet(String service, long version, List<Endpoint> endpoints) {
        if (service == null || service.isBlank()) throw new IllegalArgumentException("service required");
        this.service = service;
        this.version = version;
        this.endpoints = endpoints == null ? List.of() : List.copyOf(endpoints);
        List<Endpoint> h = new ArrayList<>(this.endpoints.size());
        for (Endpoint e : this.endpoints) {
            if (e.healthy()) h.add(e);
        }
        this.healthy = List.copyOf(h);
    }

    public static EndpointSet of(String service, Endpoint... endpoints) {
        return new EndpointSet(service, 1, List.of(endpoints));
    }

    public String service() { return service; }

    public long version() { return version; }

    public List<Endpoint> endpoints() { return endpoints; }

    /** 只返回健康端点；按权重展开吗？不——权重由均衡器消费，这里只过滤健康（预计算缓存，零分配）。 */
    public List<Endpoint> healthy() {
        return healthy;
    }

    @Override public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof EndpointSet that)) return false;
        return version == that.version && service.equals(that.service) && endpoints.equals(that.endpoints);
    }

    @Override public int hashCode() {
        return Objects.hash(service, version, endpoints);
    }

    @Override public String toString() {
        return "EndpointSet[service=" + service + ", version=" + version + ", endpoints=" + endpoints + "]";
    }
}
