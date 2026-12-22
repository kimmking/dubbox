package dev.dubbox.xds;

import com.google.rpc.Status;
import dev.dubbox.core.gov.MethodPolicy;
import dev.dubbox.core.gov.PolicyCache;
import dev.dubbox.core.gov.PolicySnapshot;
import dev.dubbox.core.gov.PolicySource;
import io.envoyproxy.envoy.config.core.v3.Node;
import io.envoyproxy.envoy.service.discovery.v3.AggregatedDiscoveryServiceGrpc;
import io.envoyproxy.envoy.service.discovery.v3.DeltaDiscoveryRequest;
import io.envoyproxy.envoy.service.discovery.v3.DeltaDiscoveryResponse;
import io.envoyproxy.envoy.service.discovery.v3.Resource;
import io.grpc.ManagedChannel;
import io.grpc.stub.StreamObserver;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 可选 artifact：delta xDS（ADS DeltaAggregatedResources）DubboxPolicy 客户端。
 * 与 E5 实验的 Go 客户端同语义：资源名 {@code default}、type URL {@code dubbox.policy.v1.DubboxPolicy}、
 * 版本严格递增（回退/相同版本 NACK）、原子落盘 LKG、控制面断连后缓存保持 last-known-good 并在后台重连。
 *
 * <p>依赖（grpc-java / protobuf / controlplane api）只存在于本模块，不传递给 dubbox-core。
 */
public final class XdsPolicyClient implements PolicySource, AutoCloseable {
    public static final String TYPE_URL = "dubbox.policy.v1.DubboxPolicy";
    public static final String RESOURCE_NAME = "default";

    private final ManagedChannel channel;
    private final AggregatedDiscoveryServiceGrpc.AggregatedDiscoveryServiceStub stub;
    private final PolicyCache cache;
    private final String nodeId;
    private final boolean reconnect;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "dubbox-xds-policy");
        t.setDaemon(true);
        return t;
    });
    private final Object streamLock = new Object();
    private StreamObserver<DeltaDiscoveryRequest> requests;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean reconnectScheduled = new AtomicBoolean();
    private final AtomicLong acks = new AtomicLong();
    private final AtomicLong nacks = new AtomicLong();
    private final AtomicLong updates = new AtomicLong();
    private final AtomicLong removedIgnored = new AtomicLong();
    private final AtomicLong reconnects = new AtomicLong();
    private volatile long reconnectBackoffMs = 100;

    public XdsPolicyClient(ManagedChannel channel, Path lkgPath, String nodeId) {
        this(channel, lkgPath, nodeId, true);
    }

    public XdsPolicyClient(ManagedChannel channel, Path lkgPath, String nodeId, boolean reconnect) {
        this.channel = channel;
        this.stub = AggregatedDiscoveryServiceGrpc.newStub(channel);
        this.cache = new PolicyCache(lkgPath);
        this.nodeId = nodeId == null || nodeId.isBlank() ? "dubbox-xds-client" : nodeId;
        this.reconnect = reconnect;
    }

    public XdsPolicyClient start() {
        if (started.compareAndSet(false, true)) connect();
        return this;
    }

    @Override
    public PolicySnapshot current() { return cache.current(); }

    @Override
    public void watch(Consumer<PolicySnapshot> listener) { cache.watch(listener); }

    public PolicyCache policyCache() { return cache; }
    public long acks() { return acks.get(); }
    public long nacks() { return nacks.get(); }
    public long updates() { return updates.get(); }
    public long removedIgnored() { return removedIgnored.get(); }
    public long reconnects() { return reconnects.get(); }

    private Node node() {
        return Node.newBuilder().setId(nodeId)
                .setUserAgentName("dubbox-resolver-xds")
                .setUserAgentVersion("0.1.0")
                .build();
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
                    .setTypeUrl(TYPE_URL)
                    .addResourceNamesSubscribe(RESOURCE_NAME);
            long version = cache.version();
            if (version > 0) {
                initial.putInitialResourceVersions(RESOURCE_NAME, Long.toString(version));
            }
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
        if (!typeUrl.isEmpty() && !typeUrl.equals(TYPE_URL) && !typeUrl.endsWith("/" + TYPE_URL)) {
            nack(response.getNonce(), "unexpected type_url: " + typeUrl);
            return;
        }
        String error = null;
        for (Resource resource : response.getResourcesList()) {
            if (!RESOURCE_NAME.equals(resource.getName())) continue;
            try {
                dev.dubbox.xds.policy.v1.DubboxPolicy policy =
                        dev.dubbox.xds.policy.v1.DubboxPolicy.parseFrom(resource.getResource().getValue());
                String resourceVersion = resource.getVersion();
                if (!resourceVersion.isEmpty() && !resourceVersion.equals(Long.toString(policy.getVersion()))) {
                    error = "resource version " + resourceVersion + " != policy version " + policy.getVersion();
                    break;
                }
                PolicySnapshot snapshot = toSnapshot(policy);
                if (cache.apply(snapshot)) {
                    updates.incrementAndGet();
                } else {
                    error = "stale policy version " + policy.getVersion() + " (current " + cache.version() + ")";
                }
            } catch (Exception e) {
                error = "invalid DubboxPolicy payload: " + e.getMessage();
            }
        }
        for (String removed : response.getRemovedResourcesList()) {
            if (RESOURCE_NAME.equals(removed)) {
                removedIgnored.incrementAndGet(); // 保 LKG：默认资源不允许被 delta 移除
            }
        }
        if (error != null) nack(response.getNonce(), error);
        else ack(response.getNonce());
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

    private static PolicySnapshot toSnapshot(dev.dubbox.xds.policy.v1.DubboxPolicy p) {
        Set<Integer> codes = new HashSet<>(p.getRetryableCodesList());
        Map<String, MethodPolicy> methods = new LinkedHashMap<>();
        for (Map.Entry<String, dev.dubbox.xds.policy.v1.MethodPolicy> e : p.getMethodsMap().entrySet()) {
            String name = e.getKey().startsWith("/") ? e.getKey().substring(1) : e.getKey();
            dev.dubbox.xds.policy.v1.MethodPolicy m = e.getValue();
            long qps = m.getMaxQpsPerPrincipal();
            methods.put(name, new MethodPolicy(m.getDeny(), m.getPolicyId(), m.getFixHint(),
                    (int) Math.max(0, Math.min(Integer.MAX_VALUE, qps))));
        }
        return new PolicySnapshot(p.getVersion(), p.getRetryBudgetRatio(), codes,
                p.getMaxMessageBytes(), methods);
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
