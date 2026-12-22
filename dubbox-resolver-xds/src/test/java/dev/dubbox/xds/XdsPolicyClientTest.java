package dev.dubbox.xds;

import static org.junit.jupiter.api.Assertions.*;
import com.google.protobuf.Any;
import dev.dubbox.core.gov.PolicyCache;
import dev.dubbox.core.gov.PolicySnapshot;
import dev.dubbox.xds.policy.v1.DubboxPolicy;
import io.envoyproxy.envoy.service.discovery.v3.AggregatedDiscoveryServiceGrpc;
import io.envoyproxy.envoy.service.discovery.v3.DeltaDiscoveryRequest;
import io.envoyproxy.envoy.service.discovery.v3.DeltaDiscoveryResponse;
import io.envoyproxy.envoy.service.discovery.v3.Resource;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class XdsPolicyClientTest {
    @TempDir Path dir;

    private static DubboxPolicy policy(int version, double ratio, long maxBytes, boolean denyRefund) {
        DubboxPolicy.Builder b = DubboxPolicy.newBuilder()
                .setVersion(version)
                .setRetryBudgetRatio(ratio)
                .addRetryableCodes(14)
                .setMaxMessageBytes(maxBytes)
                .putMethods("/shop.v1.OrderService/GetOrder", dev.dubbox.xds.policy.v1.MethodPolicy.getDefaultInstance());
        dev.dubbox.xds.policy.v1.MethodPolicy.Builder refund = dev.dubbox.xds.policy.v1.MethodPolicy.newBuilder();
        if (denyRefund) {
            refund.setDeny(true).setPolicyId("pol-deny-refund-2026-12")
                    .setFixHint("RefundOrder requires finance role");
        }
        b.putMethods("/shop.v1.OrderService/RefundOrder", refund.build());
        return b.build();
    }

    private static DeltaDiscoveryResponse response(int version, double ratio, long maxBytes,
                                                   boolean denyRefund, String nonce) {
        return DeltaDiscoveryResponse.newBuilder()
                .setTypeUrl(XdsPolicyClient.TYPE_URL)
                .setSystemVersionInfo(Integer.toString(version))
                .setNonce(nonce)
                .addResources(Resource.newBuilder()
                        .setName(XdsPolicyClient.RESOURCE_NAME)
                        .setVersion(Integer.toString(version))
                        .setResource(Any.pack(policy(version, ratio, maxBytes, denyRefund)))
                        .build())
                .build();
    }

    static final class FakeControlPlane extends AggregatedDiscoveryServiceGrpc.AggregatedDiscoveryServiceImplBase {
        final List<String> received = new CopyOnWriteArrayList<>();

        @Override
        public StreamObserver<DeltaDiscoveryRequest> deltaAggregatedResources(
                StreamObserver<DeltaDiscoveryResponse> out) {
            return new StreamObserver<>() {
                @Override public void onNext(DeltaDiscoveryRequest req) {
                    received.add("type=" + req.getTypeUrl() + " nonce=" + req.getResponseNonce()
                            + " err=" + (req.hasErrorDetail() ? req.getErrorDetail().getMessage() : ""));
                    if (!req.getResourceNamesSubscribeList().isEmpty()) {
                        out.onNext(response(1, 0.10, 4L * 1024 * 1024, false, "n-1"));
                        out.onNext(response(2, 0.25, 2L * 1024 * 1024, true, "n-2"));
                        out.onNext(response(1, 0.10, 4L * 1024 * 1024, false, "n-3-stale"));
                        out.onNext(DeltaDiscoveryResponse.newBuilder()
                                .setTypeUrl(XdsPolicyClient.TYPE_URL)
                                .setSystemVersionInfo("2")
                                .setNonce("n-4-removed")
                                .addRemovedResources(XdsPolicyClient.RESOURCE_NAME)
                                .build());
                    }
                }
                @Override public void onError(Throwable t) {}
                @Override public void onCompleted() { out.onCompleted(); }
            };
        }
    }

    @Test
    void appliesDeltaUpdatesRejectsStalePersistsLkgAndIgnoresDefaultRemoval() throws Exception {
        FakeControlPlane fake = new FakeControlPlane();
        Server server = ServerBuilder.forPort(0).addService(fake).build().start();
        Path lkg = dir.resolve("policy.lkg");
        ManagedChannel channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort())
                .usePlaintext().build();
        XdsPolicyClient client = null;
        try {
            client = new XdsPolicyClient(channel, lkg, "test-node", false).start();
            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline
                    && !(client.updates() >= 2 && client.nacks() >= 1 && client.removedIgnored() >= 1)) {
                Thread.sleep(20);
            }
            PolicySnapshot s = client.current();
            assertEquals(2, s.version());
            assertEquals(0.25, s.retryBudgetRatio(), 1e-9);
            assertEquals(2L * 1024 * 1024, s.maxMessageBytes());
            assertTrue(s.method("shop.v1.OrderService/RefundOrder").deny());
            assertEquals("pol-deny-refund-2026-12", s.method("shop.v1.OrderService/RefundOrder").policyId());
            assertFalse(s.method("shop.v1.OrderService/GetOrder").deny());
            assertEquals(1, client.policyCache().staleRejectedCount());
            assertEquals(1, client.nacks());
            assertEquals(1, client.removedIgnored());
            assertTrue(client.acks() >= 2);
            assertTrue(fake.received.stream().anyMatch(r -> r.contains("err=stale policy version 1")),
                    fake.received.toString());

            PolicyCache reloaded = new PolicyCache(lkg);
            assertEquals(2, reloaded.version());
            assertTrue(reloaded.current().method("shop.v1.OrderService/RefundOrder").deny());
        } finally {
            if (client != null) client.close();
            server.shutdownNow();
        }
    }
}
