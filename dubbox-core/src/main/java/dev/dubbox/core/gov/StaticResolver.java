package dev.dubbox.core.gov;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** 静态（可显式更新）解析器：内存端点表 + watch 通知；P1 的无控制面模式实现。 */
public final class StaticResolver implements Resolver {
    private final Map<String, EndpointSet> table = new ConcurrentHashMap<>();
    private final Map<String, List<Consumer<EndpointSet>>> watchers = new ConcurrentHashMap<>();
    private final AtomicLong versions = new AtomicLong();

    public StaticResolver() {}

    public StaticResolver put(String service, Endpoint... endpoints) {
        update(service, List.of(endpoints));
        return this;
    }

    public StaticResolver update(String service, List<Endpoint> endpoints) {
        EndpointSet next = new EndpointSet(service, versions.incrementAndGet(), endpoints);
        table.put(service, next);
        for (Consumer<EndpointSet> l : watchers.getOrDefault(service, List.of())) {
            l.accept(next);
        }
        return this;
    }

    @Override
    public EndpointSet resolve(String service) {
        return table.get(service);
    }

    @Override
    public void watch(String service, Consumer<EndpointSet> listener) {
        watchers.computeIfAbsent(service, k -> new CopyOnWriteArrayList<>()).add(listener);
        EndpointSet cur = table.get(service);
        if (cur != null) listener.accept(cur);
    }
}
