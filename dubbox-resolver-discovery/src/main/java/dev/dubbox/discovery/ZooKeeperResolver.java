package dev.dubbox.discovery;

import dev.dubbox.core.gov.Endpoint;
import dev.dubbox.core.gov.EndpointSet;
import dev.dubbox.core.gov.Resolver;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.apache.curator.framework.CuratorFramework;
import org.apache.curator.framework.CuratorFrameworkFactory;
import org.apache.curator.framework.recipes.cache.PathChildrenCache;
import org.apache.curator.retry.ExponentialBackoffRetry;

/**
 * ZooKeeper 服务发现解析（主题 18 残余；Curator {@code PathChildrenCache} 监听，热更新）：
 *
 * <p>ZNode 布局约定：{@code /dubbox/<service>/<instance-key>} 的<b>子节点数据</b>为实例描述：</p>
 * <ul>
 *   <li>简单形式：{@code host:port}（如 {@code 10.0.0.7:8443}）；</li>
 *   <li>JSON 形式：{@code {"host":"10.0.0.7","port":8443,"weight":2,"healthy":true,"zone":"az1",
 *       "scheme":"https","schemaHash":"..."}}（字段除 host 外均可选）。</li>
 * </ul>
 *
 * <p>子节点增/删/改实时触发 watcher（{@link PathChildrenCache}）；服务路径不存在时 {@link #resolve}
 * 返回 null（由 {@code GovernedClient} 判 UNAVAILABLE）。fail-static：连接断开时保留 LKG（缓存不清空）；
 * 重连后 PathChildrenCache 自动重新同步。</p>
 */
public final class ZooKeeperResolver implements Resolver, AutoCloseable {
    public static final String DEFAULT_ROOT = "/dubbox";
    private static final class State {
        volatile EndpointSet current;
        final List<Consumer<EndpointSet>> watchers = new CopyOnWriteArrayList<>();
        volatile PathChildrenCache cache;
    }

    private final CuratorFramework client;
    private final boolean ownsClient;
    private final String root;
    private final String scheme;
    private final Map<String, State> states = new ConcurrentHashMap<>();

    /** 连接外部 ZooKeeper（如 {@code 127.0.0.1:2181}）。 */
    public ZooKeeperResolver(String connectString) {
        this(CuratorFrameworkFactory.newClient(connectString,
                new ExponentialBackoffRetry(200, 5)), true, DEFAULT_ROOT, "https");
    }

    /** 复用已有 Curator 客户端（{@code ownsClient=false} 时 close 不关闭它）。 */
    public ZooKeeperResolver(CuratorFramework client, String root, String scheme) {
        this(client, false, root, scheme);
    }

    private ZooKeeperResolver(CuratorFramework client, boolean ownsClient, String root, String scheme) {
        this.client = client;
        this.ownsClient = ownsClient;
        String r = root == null || root.isBlank() ? DEFAULT_ROOT : root;
        this.root = r.endsWith("/") ? r.substring(0, r.length() - 1) : r;
        this.scheme = scheme == null || scheme.isBlank() ? "https" : scheme;
        client.start();
    }

    @Override
    public EndpointSet resolve(String service) {
        State s = states.get(service);
        return s == null ? null : s.current;
    }

    @Override
    public void watch(String service, Consumer<EndpointSet> listener) {
        State st = states.computeIfAbsent(service, k -> new State());
        st.watchers.add(listener);
        EndpointSet cur = st.current;
        if (cur != null) listener.accept(cur);
    }

    /**
     * 开始监听某服务的实例变化（阻塞到 PathChildrenCache 启动完成）。
     * 未调用时 {@link #resolve} 返回 null（与 xDS 的按需订阅语义一致）。
     */
    public void subscribe(String service) throws Exception {
        State st = states.computeIfAbsent(service, k -> new State());
        synchronized (st) {
            if (st.cache != null) return;
            String path = root + "/" + service;
            PathChildrenCache cache = new PathChildrenCache(client, path, true);
            cache.getListenable().addListener((c, event) -> {
                switch (event.getType()) {
                    case CHILD_ADDED, CHILD_UPDATED, CHILD_REMOVED, INITIALIZED -> rebuild(service, st, cache);
                    default -> { }
                }
            });
            st.cache = cache;
            cache.start(PathChildrenCache.StartMode.BUILD_INITIAL_CACHE);
            rebuild(service, st, cache);
        }
    }

    /** 供测试：立即重新从当前缓存构建一次。 */
    public EndpointSet refresh(String service) throws Exception {
        State st = states.computeIfAbsent(service, k -> new State());
        if (st.cache == null) subscribe(service);
        rebuild(service, st, st.cache);
        return st.current;
    }

    private void rebuild(String service, State st, PathChildrenCache cache) {
        List<Endpoint> out = new ArrayList<>();
        List<org.apache.curator.framework.recipes.cache.ChildData> children = cache.getCurrentData();
        if (children != null) {
            for (var cd : children) {
                Endpoint e = parseEndpoint(cd.getPath(), cd.getData());
                if (e != null) out.add(e);
            }
        }
        EndpointSet next = new EndpointSet(service, 1, out);
        EndpointSet prev = st.current;
        st.current = next;
        if (prev != null || !out.isEmpty()) {
            for (Consumer<EndpointSet> w : st.watchers) {
                try { w.accept(next); } catch (RuntimeException ignored) { }
            }
        }
    }

    /** 解析单个实例节点：{@code host:port} 或 JSON（见类注释）。 */
    static Endpoint parseEndpoint(String path, byte[] data) {
        if (data == null || data.length == 0) return null;
        String text = new String(data, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) return null;
        if (text.startsWith("{")) {
            Map<String, Object> m = DiscoveryJson.asObj(DiscoveryJson.parse(text));
            String host = str(m.get("host"));
            if ((host == null || host.isBlank()) && m.get("address") instanceof String a) host = a;
            if (host == null || host.isBlank()) return null;
            // 支持 host 字段已含 scheme（https://h:p）或裸 host
            String s = str(m.get("scheme"));
            long port = m.get("port") instanceof Number n ? n.longValue() : 0;
            int weight = m.get("weight") instanceof Number n ? Math.max(1, n.intValue()) : 1;
            boolean healthy = !Boolean.FALSE.equals(m.get("healthy"));
            String zone = str(m.get("zone"));
            String schemaHash = str(m.get("schemaHash"));
            String address = host.contains("://") ? host
                    : (s == null || s.isBlank() ? "https" : s) + "://" + host + (port > 0 ? ":" + port : "");
            return new Endpoint(address, zone == null ? "" : zone, weight, healthy, schemaHash, Map.of());
        }
        // 简单形式 host:port（可能带 scheme）
        String address = text.contains("://") ? text : "https://" + text;
        return Endpoint.of(address);
    }

    private static String str(Object o) { return o instanceof String s ? s : null; }

    @Override
    public void close() {
        for (State st : states.values()) {
            PathChildrenCache c = st.cache;
            if (c != null) {
                try { c.close(); } catch (Exception ignored) { }
            }
        }
        states.clear();
        if (ownsClient) client.close();
    }
}
