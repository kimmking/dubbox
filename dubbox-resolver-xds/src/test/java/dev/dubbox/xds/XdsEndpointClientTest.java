package dev.dubbox.xds;

import static org.junit.jupiter.api.Assertions.*;
import com.google.protobuf.Any;
import com.google.protobuf.UInt32Value;
import dev.dubbox.core.CallContext;
import dev.dubbox.core.Response;
import dev.dubbox.core.gov.Endpoint;
import dev.dubbox.core.gov.EndpointSet;
import dev.dubbox.core.gov.GovernedClient;
import dev.dubbox.core.gov.RoundRobinBalancer;
import io.envoyproxy.envoy.config.core.v3.Address;
import io.envoyproxy.envoy.config.core.v3.HealthStatus;
import io.envoyproxy.envoy.config.core.v3.Locality;
import io.envoyproxy.envoy.config.core.v3.SocketAddress;
import io.envoyproxy.envoy.config.endpoint.v3.ClusterLoadAssignment;
import io.envoyproxy.envoy.config.endpoint.v3.LbEndpoint;
import io.envoyproxy.envoy.config.endpoint.v3.LocalityLbEndpoints;
import io.envoyproxy.envoy.service.discovery.v3.AggregatedDiscoveryServiceGrpc;
import io.envoyproxy.envoy.service.discovery.v3.DeltaDiscoveryRequest;
import io.envoyproxy.envoy.service.discovery.v3.DeltaDiscoveryResponse;
import io.envoyproxy.envoy.service.discovery.v3.Resource;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * P1.3 delta xDS EDS 端点解析：CLA → EndpointSet 映射（zone/权重/健康）、
 * v1→v2 更新、stale 版本 NACK、removed 清空、以及作为 Resolver 驱动 GovernedClient 换端点。
 */
class XdsEndpointClientTest {
    private static final String SERVICE = "shop.v1.OrderService";

    private static LbEndpoint lb(String host, int port, HealthStatus health, int weight) {
        LbEndpoint.Builder b = LbEndpoint.newBuilder()
                .setEndpoint(io.envoyproxy.envoy.config.endpoint.v3.Endpoint.newBuilder()
                        .setAddress(Address.newBuilder().setSocketAddress(
                                SocketAddress.newBuilder().setAddress(host).setPortValue(port))))
                .setHealthStatus(health);
        if (weight > 0) b.setLoadBalancingWeight(UInt32Value.of(weight));
        return b.build();
    }

    private static ClusterLoadAssignment cla(String service, LocalityLbEndpoints... localities) {
        ClusterLoadAssignment.Builder b = ClusterLoadAssignment.newBuilder().setClusterName(service);
        for (LocalityLbEndpoints l : localities) b.addEndpoints(l);
        return b.build();
    }

    private static LocalityLbEndpoints locality(String zone, int zoneWeight, LbEndpoint... endpoints) {
        LocalityLbEndpoints.Builder b = LocalityLbEndpoints.newBuilder()
                .setLocality(Locality.newBuilder().setZone(zone));
        if (zoneWeight > 0) b.setLoadBalancingWeight(UInt32Value.of(zoneWeight));
        for (LbEndpoint e : endpoints) b.addLbEndpoints(e);
        return b.build();
    }

    private static DeltaDiscoveryResponse update(ClusterLoadAssignment cla, String version, String nonce) {
        return DeltaDiscoveryResponse.newBuilder()
                .setTypeUrl(XdsEndpointClient.TYPE_URL)
                .setSystemVersionInfo(version)
                .setNonce(nonce)
                .addResources(Resource.newBuilder()
                        .setName(SERVICE)
                        .setVersion(version)
                        .setResource(Any.pack(cla))
                        .build())
                .build();
    }

    static final class FakeEdsControlPlane extends AggregatedDiscoveryServiceGrpc.AggregatedDiscoveryServiceImplBase {
        final List<String> received = new CopyOnWriteArrayList<>();
        final AtomicReference<StreamObserver<DeltaDiscoveryResponse>> out = new AtomicReference<>();

        @Override
        public StreamObserver<DeltaDiscoveryRequest> deltaAggregatedResources(
                StreamObserver<DeltaDiscoveryResponse> responses) {
            out.set(responses);
            return new StreamObserver<>() {
                @Override public void onNext(DeltaDiscoveryRequest req) {
                    received.add("type=" + req.getTypeUrl() + " sub=" + req.getResourceNamesSubscribeList()
                            + " nonce=" + req.getResponseNonce()
                            + " err=" + (req.hasErrorDetail() ? req.getErrorDetail().getMessage() : ""));
                }
                @Override public void onError(Throwable t) {}
                @Override public void onCompleted() { responses.onCompleted(); }
            };
        }

        void send(DeltaDiscoveryResponse response) {
            out.get().onNext(response);
        }
    }

    private static void await(BooleanSupplier cond, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) return;
            Thread.sleep(10);
        }
        fail("timeout waiting for " + what);
    }

    @Test
    void mapsClaToEndpointSetAppliesDeltaRejectsStaleAndClearsOnRemove() throws Exception {
        FakeEdsControlPlane fake = new FakeEdsControlPlane();
        Server server = ServerBuilder.forPort(0).addService(fake).build().start();
        ManagedChannel channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort())
                .usePlaintext().build();
        List<EndpointSet> events = new CopyOnWriteArrayList<>();
        try (XdsEndpointClient client = new XdsEndpointClient(channel, "eds-test", false)) {
            client.watch(SERVICE, events::add);
            await(() -> !fake.received.isEmpty(), "EDS subscribe request");
            assertTrue(fake.received.get(0).contains("sub=[" + SERVICE + "]"), fake.received.get(0));

            // v1：zone-a 两个端点（1 健康权重 3、1 不健康），zone-b 一个 UNKNOWN（视为健康）
            fake.send(update(cla(SERVICE,
                    locality("zone-a", 2,
                            lb("10.0.0.1", 8443, HealthStatus.HEALTHY, 3),
                            lb("10.0.0.2", 8443, HealthStatus.UNHEALTHY, 0)),
                    locality("zone-b", 0,
                            lb("10.0.0.3", 8443, HealthStatus.UNKNOWN, 0))), "1", "n-1"));
            await(() -> client.updates() == 1, "v1 applied");
            EndpointSet v1 = client.resolve(SERVICE);
            assertEquals(1, v1.version());
            assertEquals(3, v1.endpoints().size());
            assertEquals(2, v1.healthy().size());
            Endpoint first = v1.endpoints().get(0);
            assertEquals("https://10.0.0.1:8443", first.address());
            assertEquals("zone-a", first.zone());
            assertEquals(3, first.weight());
            assertTrue(first.healthy());
            assertEquals("zone-b", v1.endpoints().get(2).zone());
            assertEquals(2, v1.endpoints().get(1).weight(), "无端点权重时回落 locality 权重 2");
            assertEquals(1, v1.endpoints().get(2).weight(), "无端点权重也无 locality 权重时回落 1");
            assertTrue(v1.endpoints().get(2).healthy());
            assertFalse(v1.endpoints().get(1).healthy());
            assertEquals(1, events.size());

            // v2：改为单个新端点
            fake.send(update(cla(SERVICE, locality("zone-c", 0,
                    lb("10.0.0.9", 9443, HealthStatus.HEALTHY, 0))), "2", "n-2"));
            await(() -> client.updates() == 2, "v2 applied");
            EndpointSet v2 = client.resolve(SERVICE);
            assertEquals(2, v2.version());
            assertEquals(1, v2.endpoints().size());
            assertEquals("https://10.0.0.9:9443", v2.endpoints().get(0).address());
            assertEquals(2, events.size());

            // stale v1：NACK，当前保持 v2
            fake.send(update(cla(SERVICE, locality("zone-a", 0,
                    lb("10.0.0.1", 8443, HealthStatus.HEALTHY, 0))), "1", "n-3-stale"));
            await(() -> client.nacks() == 1, "stale NACK");
            assertEquals(2, client.resolve(SERVICE).version());
            await(() -> fake.received.stream().anyMatch(r -> r.contains("err=stale endpoint version 1")),
                    "stale NACK request recorded");

            // removed_resources：EDS 里移除即下线 → 端点集清空（不回退 LKG）
            fake.send(DeltaDiscoveryResponse.newBuilder()
                    .setTypeUrl(XdsEndpointClient.TYPE_URL)
                    .setSystemVersionInfo("3")
                    .setNonce("n-4-removed")
                    .addRemovedResources(SERVICE)
                    .build());
            await(() -> client.removals() == 1, "removed applied");
            assertTrue(client.resolve(SERVICE).endpoints().isEmpty());
            assertTrue(client.acks() >= 3, "v1/v2/removed 都应 ACK");

            // 全流程 ACK 计数与请求日志（ACK 计数在客户端本地先增，请求到达 fake 有网络时延，需等待）
            await(() -> fake.received.stream().anyMatch(r -> r.contains("nonce=n-1") && r.contains("err=")),
                    "ACK for n-1 recorded by control plane");
        } finally {
            server.shutdownNow();
        }
    }

    @Test
    void resolverDrivesGovernedClientAndSwitchesEndpointAfterUpdate() throws Exception {
        FakeEdsControlPlane fake = new FakeEdsControlPlane();
        Server server = ServerBuilder.forPort(0).addService(fake).build().start();
        ManagedChannel channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort())
                .usePlaintext().build();
        try (XdsEndpointClient client = new XdsEndpointClient(channel, "eds-gov", false)) {
            client.watch(SERVICE, set -> {});
            await(() -> !fake.received.isEmpty(), "EDS subscribe request");
            fake.send(update(cla(SERVICE, locality("z", 0,
                    lb("10.0.0.1", 8443, HealthStatus.HEALTHY, 0))), "1", "n-1"));
            await(() -> client.updates() == 1, "v1 applied");

            List<String> used = new CopyOnWriteArrayList<>();
            GovernedClient gov = GovernedClient.builder(client, ep -> req -> {
                        used.add(ep.address());
                        return new Response(200, "ok", 0, java.util.Map.of(), new byte[]{9});
                    })
                    .balancer(new RoundRobinBalancer())
                    .backoff(0, 0)
                    .build();
            CallContext ctx = CallContext.builder(System.currentTimeMillis() + 60_000)
                    .schemaHash("f68924144f6a6112383e0e3287dfb9452a591fde4f20353684e325eebef359cc").build();
            gov.call(SERVICE + "/GetOrder", ctx, new byte[]{1});

            fake.send(update(cla(SERVICE, locality("z", 0,
                    lb("10.0.0.9", 9443, HealthStatus.HEALTHY, 0))), "2", "n-2"));
            await(() -> client.resolve(SERVICE).version() == 2, "v2 applied");
            gov.call(SERVICE + "/GetOrder", ctx, new byte[]{1});

            assertEquals(List.of("https://10.0.0.1:8443", "https://10.0.0.9:9443"), used);
        } finally {
            server.shutdownNow();
        }
    }
}