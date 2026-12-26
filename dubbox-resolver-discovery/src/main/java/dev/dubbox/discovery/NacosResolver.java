package dev.dubbox.discovery;

import dev.dubbox.core.gov.Endpoint;
import dev.dubbox.core.gov.EndpointSet;
import dev.dubbox.core.gov.Resolver;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Nacos 服务发现解析（主题 18 残余；零额外依赖：仅 JDK HttpClient + 模块内极简 JSON）：
 * 轮询 Nacos OpenAPI {@code GET /nacos/v1/ns/instance/list?serviceName=<svc>[&groupName=..]}
 * 把 {@code hosts[]} 映射为内核 {@link EndpointSet}：
 * <ul>
 *   <li>{@code ip:port} → {@code http(s)://ip:port}（scheme 可选，默认按 {@link #scheme}）；</li>
 *   <li>{@code weight} → Endpoint.weight；{@code healthy && enabled} → Endpoint.healthy；</li>
 *   <li>{@code metadata.zone}（或 {@code clusterName}）→ Endpoint.zone；</li>
 *   <li>{@code metadata.schemaHash} → Endpoint.schemaHash。</li>
 * </ul>
 *
 * <p>fail-static：Nacos 不可达/解析失败时保留 last-known-good 端点集（与 xDS Resolver 同语义），
 * 计数 {@link #pollErrors()}；仅当服务确实被注销为空列表时更新为空集。
 * 轮询周期 {@link #pollMillis} 默认 1000 ms（Nacos 客户端长轮询的简化等价；本类专注数据面端点映射，
 * 热更新语义由轮询 + 变更检测（canonical 比较）保证，仅变化时回调 watcher）。</p>
 */
public final class NacosResolver implements Resolver, AutoCloseable {
    private static final class State {
        volatile EndpointSet current;
        volatile String lastKey;
        final List<Consumer<EndpointSet>> watchers = new CopyOnWriteArrayList<>();
    }

    private final String baseUrl;
    private final String scheme;
    private final String groupName;
    private final long pollMillis;
    private final HttpClient http;
    private final Map<String, State> states = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "dubbox-nacos-resolver");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicLong polls = new AtomicLong();
    private final AtomicLong pollErrors = new AtomicLong();
    private final AtomicLong updates = new AtomicLong();

    public NacosResolver(String baseUrl) {
        this(baseUrl, null, 1000);
    }

    /** @param baseUrl 形如 {@code http://127.0.0.1:8848}；{@code hostScheme} 可空（http/https，默认 http） */
    public NacosResolver(String baseUrl, String hostScheme, long pollMillis) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.scheme = hostScheme == null || hostScheme.isBlank() ? "http" : hostScheme;
        this.groupName = null;
        this.pollMillis = Math.max(100, pollMillis);
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }

    public long polls() { return polls.get(); }
    public long pollErrors() { return pollErrors.get(); }
    public long updates() { return updates.get(); }

    @Override
    public EndpointSet resolve(String service) {
        State s = states.get(service);
        return s == null ? null : s.current;
    }

    @Override
    public void watch(String service, Consumer<EndpointSet> listener) {
        State s = states.computeIfAbsent(service, k -> {
            State st = new State();
            schedulePoll(service, st, 0);
            return st;
        });
        s.watchers.add(listener);
        EndpointSet cur = s.current;
        if (cur != null) listener.accept(cur);
    }

    /** 立即拉取一次（测试/首调可用）。 */
    public EndpointSet pollOnce(String service) {
        State s = states.computeIfAbsent(service, k -> new State());
        doPoll(service, s);
        return s.current;
    }

    private void schedulePoll(String service, State state, long delayMs) {
        if (closed.get()) return;
        scheduler.schedule(() -> {
            if (closed.get()) return;
            doPoll(service, state);
            schedulePoll(service, state, pollMillis);
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    void doPoll(String service, State state) {
        polls.incrementAndGet();
        try {
            String url = baseUrl + "/nacos/v1/ns/instance/list?serviceName="
                    + java.net.URLEncoder.encode(service, java.nio.charset.StandardCharsets.UTF_8)
                    + (groupName == null ? "" : "&groupName=" + java.net.URLEncoder.encode(groupName,
                    java.nio.charset.StandardCharsets.UTF_8));
            HttpResponse<String> resp = http.send(HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(Math.max(500, pollMillis)))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                pollErrors.incrementAndGet();
                return; // fail-static：保留 LKG
            }
            EndpointSet next = parse(service, resp.body());
            apply(service, state, next);
        } catch (Exception e) {
            pollErrors.incrementAndGet();
            // fail-static：保留 LKG
        }
    }

    private void apply(String service, State state, EndpointSet next) {
        String key = canonical(next);
        if (key.equals(state.lastKey)) return; // 未变化：不回调（变更检测）
        EndpointSet prev = state.current;
        state.lastKey = key;
        state.current = next;
        if (prev != null) updates.incrementAndGet();
        for (Consumer<EndpointSet> w : state.watchers) {
            try { w.accept(next); } catch (RuntimeException ignored) { }
        }
    }

    private static String canonical(EndpointSet set) {
        StringBuilder b = new StringBuilder();
        for (Endpoint e : set.endpoints()) {
            b.append(e.address()).append('|').append(e.zone()).append('|').append(e.weight()).append('|')
                    .append(e.healthy()).append(';');
        }
        return b.toString();
    }

    /** Nacos 实例列表 JSON → EndpointSet（纯函数，便于单测）。 */
    EndpointSet parse(String service, String json) {
        Map<String, Object> root = DiscoveryJson.asObj(DiscoveryJson.parse(json));
        List<Object> hosts = DiscoveryJson.asList(root.get("hosts"));
        List<Endpoint> out = new ArrayList<>();
        for (Object h : hosts) {
            Map<String, Object> m = DiscoveryJson.asObj(h);
            String ip = str(m.get("ip"));
            if (ip == null || ip.isBlank()) continue;
            long port = num(m.get("port"));
            if (port <= 0 || port > 65535) continue;
            double weightD = dbl(m.get("weight"), 1.0);
            int weight = Math.max(1, (int) Math.round(weightD));
            boolean healthy = !Boolean.FALSE.equals(m.get("healthy")) && !Boolean.FALSE.equals(m.get("enabled"));
            Map<String, Object> meta = DiscoveryJson.asObj(m.get("metadata"));
            String zone = str(meta.get("zone"));
            if (zone == null || zone.isBlank()) zone = str(m.get("clusterName"));
            if (zone == null) zone = "";
            String schemaHash = str(meta.get("schemaHash"));
            Map<String, String> tags = new LinkedHashMap<>();
            String version = str(meta.get("version"));
            if (version != null) tags.put("version", version);
            out.add(new Endpoint(scheme + "://" + ip + ":" + port, zone, weight, healthy, schemaHash, tags));
        }
        return new EndpointSet(service, 1, out);
    }

    private static String str(Object o) { return o instanceof String s ? s : null; }
    private static long num(Object o) { return o instanceof Number n ? n.longValue() : 0; }
    private static double dbl(Object o, double dflt) { return o instanceof Number n ? n.doubleValue() : dflt; }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        scheduler.shutdownNow();
    }
}
