package dev.dubbox.xds;

import dev.dubbox.core.gov.MethodPolicy;
import dev.dubbox.core.gov.PolicyCache;
import dev.dubbox.core.gov.PolicySnapshot;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** 验证探针：连控制面、等策略推进、打印结果 JSON（供 bench-host 上对 E5 Go 控制面做端到端演练）。 */
public final class XdsPolicyProbe {
    private XdsPolicyProbe() {}

    public static void main(String[] args) throws Exception {
        String address = "127.0.0.1:50061";
        String lkg = null;
        String node = "dubbox-xds-probe-1";
        long windowMs = 3000;
        boolean reconnect = true;
        boolean staticOnly = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "-addr" -> address = args[++i];
                case "-lkg" -> lkg = args[++i];
                case "-node" -> node = args[++i];
                case "-window" -> windowMs = Long.parseLong(args[++i]);
                case "-no-reconnect" -> reconnect = false;
                case "-static" -> staticOnly = true;
                default -> throw new IllegalArgumentException("unknown arg: " + args[i]);
            }
        }
        if (staticOnly) {
            PolicyCache cache = new PolicyCache(lkg == null ? null : Path.of(lkg));
            PolicySnapshot s = cache.current();
            System.out.println("STATIC " + summarize(address, s, cache.staleRejectedCount(), 0, 0, 0, s.version()));
            return;
        }
        ManagedChannel channel = ManagedChannelBuilder.forTarget(address).usePlaintext().build();
        AtomicInteger transitions = new AtomicInteger();
        try (XdsPolicyClient client = new XdsPolicyClient(channel, lkg == null ? null : Path.of(lkg), node, reconnect)) {
            client.watch(snapshot -> {
                transitions.incrementAndGet();
                System.out.println("EVENT version=" + snapshot.version()
                        + " retry=" + snapshot.retryBudgetRatio()
                        + " max_bytes=" + snapshot.maxMessageBytes());
                System.out.flush();
            });
            client.start();
            long until = System.currentTimeMillis() + windowMs;
            while (System.currentTimeMillis() < until) {
                Thread.sleep(50);
            }
            PolicySnapshot s = client.current();
            String summary = summarize(address, s, client.policyCache().staleRejectedCount(),
                    client.updates(), client.acks(), client.nacks(), transitions.get());
            System.out.println("RESULT " + summary.substring(0, summary.length() - 1)
                    + ",\"reconnects\":" + client.reconnects()
                    + ",\"removed_ignored\":" + client.removedIgnored()
                    + ",\"lkg_version\":" + client.policyCache().version() + "}");
            System.out.flush();
        } finally {
            channel.awaitTermination(1, TimeUnit.SECONDS);
        }
    }

    private static String summarize(String address, PolicySnapshot s, long staleRejected,
                                    long updates, long acks, long nacks, long transitions) {
        MethodPolicy refund = s.method("shop.v1.OrderService/RefundOrder");
        boolean deny = refund != null && refund.deny();
        StringBuilder b = new StringBuilder(300).append('{');
        b.append("\"address\":\"").append(address).append("\",");
        b.append("\"version\":").append(s.version()).append(',');
        b.append("\"retry_budget_ratio\":").append(s.retryBudgetRatio()).append(',');
        b.append("\"max_message_bytes\":").append(s.maxMessageBytes()).append(',');
        b.append("\"refund_denied\":").append(deny).append(',');
        b.append("\"refund_policy_id\":").append(refund == null ? "null" : "\"" + refund.policyId() + "\"").append(',');
        b.append("\"refund_fix_hint\":").append(refund == null ? "null" : "\"" + escape(refund.fixHint()) + "\"").append(',');
        b.append("\"stale_rejected\":").append(staleRejected).append(',');
        b.append("\"updates\":").append(updates).append(',');
        b.append("\"acks\":").append(acks).append(',');
        b.append("\"nacks\":").append(nacks).append(',');
        b.append("\"transitions\":").append(transitions).append('}');
        return b.toString();
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
