package dev.dubbox.xds;

import com.google.rpc.Status;
import dev.dubbox.core.gov.Endpoint;
import dev.dubbox.core.gov.EndpointSet;
import dev.dubbox.core.gov.Resolver;
import io.envoyproxy.envoy.config.endpoint.v3.ClusterLoadAssignment;
import io.envoyproxy.envoy.config.endpoint.v3.LbEndpoint;
import io.envoyproxy.envoy.config.endpoint.v3.LocalityLbEndpoints;
import io.envoyproxy.envoy.config.core.v3.SocketAddress;
import io.envoyproxy.envoy.config.core.v3.Node;
import io.envoyproxy.envoy.service.discovery.v3.AggregatedDiscoveryServiceGrpc;
import io.envoyproxy.envoy.service.discovery.v3.DeltaDiscoveryRequest;
import io.envoyproxy.envoy.service.discovery.v3.DeltaDiscoveryResponse;
import io.envoyproxy.envoy.service.discovery.v3.Resource;
import io.grpc.ManagedChannel;
import io.grpc.stub.StreamObserver;
import java.util.ArrayList;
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
 * 可选 artifact：delta xDS（ADS）EDS 端点解析（P1.3）。
 * 订阅 {@code type.googleapis.com/envoy.config.endpoint.v3.ClusterLoadAssignment}，资源名 = 服务名；
 * 把 locality/zone、端点权重、健康状态、socket address 映射为内核的 {@link EndpointSet}/{@link Endpoint}。
 *
 * <p>语义（与 XdsPolicyClient 一致）：资源版本严格递增（回退/相同版本 NACK）、
 * 控制面断连时保持 last-known-good（不清空端点）并在后台重连、按 initial_resource_versions 续传；
 * 与策略不同：{@code removed_resources} 会**清空**该服务端点集（EDS 里移除即下线，不是保留 LKG）。
 */
public final class XdsEndpointClient implements Resolver, AutoCloseable {
    public static final String TYPE_URL = "type.googleapis.com/envoy.config.endpoint.v3.ClusterLoadAssignment";

    private static final class ServiceState {
        volatile EndpointSet current;
        volatile long version;
        /** 最近一次应用的原始版本串（istiod 的 system_version_info 是时间戳串，不能转 long；
         *  续传时按原样回送给控制面）。 */
        volatile String rawVersion = "";
        boolean subscribed;
        final List<Consumer<EndpointSet>> watchers = new CopyOnWriteArrayList<>();
    }

    private final ManagedChannel channel;
    private final AggregatedDiscoveryServiceGrpc.AggregatedDiscoveryServiceStub stub;
    private final String nodeId;
    private final boolean reconnect;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "dubbox-xds-eds");
        t.setDaemon(true);
        return t;
    });
    private final Object streamLock = new Object();
    private StreamObserver<DeltaDiscoveryRequest> requests;
    private final Map<String, ServiceState> states = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean reconnectScheduled = new AtomicBoolean();
    private final AtomicLong acks = new AtomicLong();
    private final AtomicLong nacks = new AtomicLong();
    private final AtomicLong updates = new AtomicLong();
    private final AtomicLong removals = new AtomicLong();
    private final AtomicLong reconnects = new AtomicLong();
    private volatile long reconnectBackoffMs = 100;

    public XdsEndpointClient(ManagedChannel channel, String nodeId) {
        this(channel, nodeId, true);
    }

    public XdsEndpointClient(ManagedChannel channel, String nodeId, boolean reconnect) {
        this.channel = channel;
        this.stub = AggregatedDiscoveryServiceGrpc.newStub(channel);
        this.nodeId = nodeId == null || nodeId.isBlank() ? "dubbox-xds-eds-client" : nodeId;
        this.reconnect = reconnect;
    }

    public long acks() { return acks.get(); }
    public long nacks() { return nacks.get(); }
    public long updates() { return updates.get(); }
    public long removals() { return removals.get(); }
    public long reconnects() { return reconnects.get(); }

    @Override
    public EndpointSet resolve(String service) {
        ServiceState s = states.get(service);
        return s == null ? null : s.current;
    }

    @Override
    public void watch(String service, Consumer<EndpointSet> listener) {
        ServiceState s = states.computeIfAbsent(service, k -> new ServiceState());
        s.watchers.add(listener);
        boolean send;
        synchronized (s) {
            send = !s.subscribed;
            s.subscribed = true;
        }
        if (send) subscribe(service);
        if (s.current != null) listener.accept(s.current);
    }

    private Node node() {
        return Node.newBuilder().setId(nodeId)
                .setUserAgentName("dubbox-resolver-xds")
                .setUserAgentVersion("0.2.0")
                .build();
    }

    private void subscribe(String service) {
        StreamObserver<DeltaDiscoveryRequest> stream;
        String raw;
        synchronized (streamLock) { stream = requests; }
        ServiceState st = states.get(service);
        raw = st == null ? "" : st.rawVersion;
        if (stream == null) {
            connect();
            return;
        }
        DeltaDiscoveryRequest.Builder b = DeltaDiscoveryRequest.newBuilder()
                .setNode(node())
                .setTypeUrl(TYPE_URL)
                .addResourceNamesSubscribe(service);
        if (raw != null && !raw.isEmpty()) b.putInitialResourceVersions(service, raw);
        try {
            stream.onNext(b.build());
        } catch (RuntimeException ignored) {
            // 流已关闭：由 onError/onCompleted 触发重连，重连时按已订阅集合续传
        }
    }

    private void connect() {
        if (closed.get()) return;
        try {
            StreamObserver<DeltaDiscoveryResponse> responses = new StreamObserver<>() {
                @Override public void onNext(DeltaDiscoveryResponse response) { handle(response); }
                @Override public void onError(Throwable t) { streamClosed(); }
                @Override public void onCompleted() { streamClosed(); }
            };
            StreamObserver<DeltaDiscoveryRequest> stream = stub.deltaAggregatedResources(responses);
            synchronized (streamLock) { requests = stream; }
            DeltaDiscoveryRequest.Builder initial = DeltaDiscoveryRequest.newBuilder()
                    .setNode(node())
                    .setTypeUrl(TYPE_URL);
            for (Map.Entry<String, ServiceState> e : states.entrySet()) {
                if (!e.getValue().subscribed) continue;
                initial.addResourceNamesSubscribe(e.getKey());
                String raw = e.getValue().rawVersion;
                if (raw != null && !raw.isEmpty()) initial.putInitialResourceVersions(e.getKey(), raw);
            }
            if (initial.getResourceNamesSubscribeCount() == 0) return; // 尚无订阅：等 watch() 再发
            stream.onNext(initial.build());
        } catch (RuntimeException e) {
            scheduleReconnect();
        }
    }

    private void streamClosed() {
        synchronized (streamLock) { requests = null; }
        if (!closed.get() && reconnect) scheduleReconnect();
    }

    private void scheduleReconnect() {
        if (closed.get() || !reconnect) return;
        if (!reconnectScheduled.compareAndSet(false, true)) return;
        long delay = reconnectBackoffMs;
        reconnectBackoffMs = Math.min(2000, Math.max(100, reconnectBackoffMs * 2));
        scheduler.schedule(() -> {
            reconnectScheduled.set(false);
            if (closed.get()) return;
            reconnects.incrementAndGet();
            connect();
        }, delay, TimeUnit.MILLISECONDS);
    }

    private void handle(DeltaDiscoveryResponse response) {
        if (closed.get()) return;
        reconnectBackoffMs = 100;
        String typeUrl = response.getTypeUrl();
        if (!typeUrl.isEmpty() && !typeUrl.equals(TYPE_URL)) {
            nack(response.getNonce(), "unexpected type_url: " + typeUrl);
            return;
        }
        String error = null;
        for (Resource resource : response.getResourcesList()) {
            ServiceState s = states.get(resource.getName());
            if (s == null) continue; // 未订阅的服务名：忽略
            try {
                String raw = rawVersion(resource.getVersion(), response.getSystemVersionInfo());
                synchronized (s) {
                    // 真实 istiod 会重复下发同一 system_version_info（幂等重推）：相同原串 → 静默 ACK（不重复上抛、不 NACK）
                    if (s.current != null && raw.equals(s.rawVersion)) {
                        continue;
                    }
                    long version = resolveVersion(raw, s);
                    if (version < 0) {
                        error = "stale endpoint version " + raw + " (current " + s.rawVersion + ")";
                        break;
                    }
                    ClusterLoadAssignment cla = resource.getResource().unpack(ClusterLoadAssignment.class);
                    EndpointSet next = toEndpointSet(resource.getName(), cla, version);
                    s.current = next;
                    s.version = version;
                    s.rawVersion = raw;
                    updates.incrementAndGet();
                    notifyWatchers(s, next);
                }
            } catch (Exception e) {
                error = "invalid ClusterLoadAssignment payload: " + e.getMessage();
            }
        }
        for (String removed : response.getRemovedResourcesList()) {
            ServiceState s = states.get(removed);
            if (s == null) continue;
            synchronized (s) {
                long nextVersion = s.version + 1;
                EndpointSet next = new EndpointSet(removed, nextVersion, List.of());
                s.current = next;
                s.version = nextVersion;
                removals.incrementAndGet();
                updates.incrementAndGet();
                notifyWatchers(s, next);
            }
        }
        if (error != null) nack(response.getNonce(), error);
        else ack(response.getNonce());
    }

    private static void notifyWatchers(ServiceState s, EndpointSet next) {
        for (Consumer<EndpointSet> w : s.watchers) {
            try {
                w.accept(next);
            } catch (RuntimeException ignored) {
                // 监听器异常不影响 xDS 更新
            }
        }
    }

    /** 取本次响应的原始版本串（Resource.version 优先，空则用 system_version_info）。 */
    private static String rawVersion(String resourceVersion, String systemVersion) {
        String v = resourceVersion == null || resourceVersion.isEmpty() ? systemVersion : resourceVersion;
        if (v == null || v.isEmpty()) throw new IllegalArgumentException("missing resource version");
        return v;
    }

    /**
     * 把原始版本串归约成 EndpointSet 的单调 long 版本：
     * <ul>
     *   <li>控制面给数字版本（自有 Go 控制面 / 测试假控制面）：直接按 long 比较，回退即 stale（返回 -1）；</li>
     *   <li>真实 istiod 的 {@code system_version_info} 是 {@code <RFC3339 时间戳>/<序号>} 非数字串：
     *       与上次相同 → 视为重复（返回 -1，不 NACK 但也不重复上抛）；不同 → 单调 +1 并记住原串。</li>
     * </ul>
     * 返回 -1 表示「不比当前新」，调用方据此 NACK + 保留当前端点集。
     */
    private static long resolveVersion(String raw, ServiceState s) {
        Long numeric = tryParseLong(raw);
        if (numeric != null) {
            if (s.current != null && numeric <= s.version) return -1;
            return numeric;
        }
        // 非数字版本串（istiod）：按原始串是否变化判定新旧
        if (s.current != null && raw.equals(s.rawVersion)) return -1;
        return s.version + 1;
    }

    private static Long tryParseLong(String v) {
        if (v == null || v.isEmpty()) return null;
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c < '0' || c > '9') return null;
        }
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** CLA → EndpointSet：zone 取 locality.zone；权重端点优先、否则 locality 权重、否则 1；UNHEALTHY/DEGRADED/TIMEOUT 视为不健康。 */
    static EndpointSet toEndpointSet(String service, ClusterLoadAssignment cla, long version) {
        List<Endpoint> endpoints = new ArrayList<>();
        for (LocalityLbEndpoints locality : cla.getEndpointsList()) {
            String zone = locality.getLocality().getZone();
            int zoneWeight = locality.hasLoadBalancingWeight() ? locality.getLoadBalancingWeight().getValue() : 0;
            for (LbEndpoint lbe : locality.getLbEndpointsList()) {
                SocketAddress sa = lbe.getEndpoint().getAddress().getSocketAddress();
                if (sa.getAddress().isEmpty() || sa.getPortValue() <= 0) continue;
                int weight = lbe.hasLoadBalancingWeight() ? lbe.getLoadBalancingWeight().getValue()
                        : (zoneWeight > 0 ? zoneWeight : 1);
                boolean healthy = switch (lbe.getHealthStatus()) {
                    case UNHEALTHY, DEGRADED, TIMEOUT -> false;
                    default -> true; // UNKNOWN / HEALTHY
                };
                endpoints.add(new Endpoint("https://" + sa.getAddress() + ":" + sa.getPortValue(),
                        zone, weight, healthy, null, Map.of()));
            }
        }
        return new EndpointSet(service, version, endpoints);
    }

    private void ack(String nonce) {
        send(nonce, null);
        acks.incrementAndGet();
    }

    private void nack(String nonce, String message) {
        send(nonce, message);
        nacks.incrementAndGet();
    }

    private void send(String nonce, String error) {
        StreamObserver<DeltaDiscoveryRequest> stream;
        synchronized (streamLock) { stream = requests; }
        if (stream == null) return;
        DeltaDiscoveryRequest.Builder b = DeltaDiscoveryRequest.newBuilder()
                .setNode(node())
                .setTypeUrl(TYPE_URL)
                .setResponseNonce(nonce == null ? "" : nonce);
        if (error != null) {
            b.setErrorDetail(Status.newBuilder().setCode(9).setMessage(error).build()); // FAILED_PRECONDITION
        }
        try {
            stream.onNext(b.build());
        } catch (RuntimeException ignored) {
            // 流已关闭：由 onError/onCompleted 触发重连
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        StreamObserver<DeltaDiscoveryRequest> stream;
        synchronized (streamLock) {
            stream = requests;
            requests = null;
        }
        if (stream != null) {
            try { stream.onCompleted(); } catch (RuntimeException ignored) {}
        }
        scheduler.shutdownNow();
        channel.shutdownNow();
    }
}