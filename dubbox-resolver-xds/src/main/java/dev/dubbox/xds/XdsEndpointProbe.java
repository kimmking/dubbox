package dev.dubbox.xds;

import dev.dubbox.core.gov.Endpoint;
import dev.dubbox.core.gov.EndpointSet;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;

/**
 * P1.3 EDS 演练探针：连 Go 控制面（experiments/e5-xds/cmd/controlplane）的 EDS 脚本
 * （v1 → v2 → stale v1 → removed），打印每次 watch 回调与最终状态。
 * 用法：XdsEndpointProbe -addr 127.0.0.1:50061 -service shop.v1.OrderService -window 3500
 */
public final class XdsEndpointProbe {
    public static void main(String[] args) throws Exception {
        String addr = "127.0.0.1:50061";
        String service = "shop.v1.OrderService";
        long windowMs = 4000;
        String node = "drill-eds";
        for (int i = 0; i < args.length - 1; i++) {
            switch (args[i]) {
                case "-addr" -> addr = args[i + 1];
                case "-service" -> service = args[i + 1];
                case "-window" -> windowMs = Long.parseLong(args[i + 1]);
                case "-node" -> node = args[i + 1];
                default -> { }
            }
        }
        int colon = addr.lastIndexOf(':');
        String host = addr.substring(0, colon);
        int port = Integer.parseInt(addr.substring(colon + 1));
        ManagedChannel channel = ManagedChannelBuilder.forAddress(host, port).usePlaintext().build();
        XdsEndpointClient client = new XdsEndpointClient(channel, node, false);
        client.watch(service, set -> System.out.println("EVENT version=" + set.version()
                + " endpoints=" + set.endpoints().size() + " healthy=" + set.healthy().size()
                + " " + describe(set)));
        Thread.sleep(windowMs);
        EndpointSet cur = client.resolve(service);
        System.out.println("RESULT service=" + service
                + " version=" + (cur == null ? -1 : cur.version())
                + " endpoints=" + (cur == null ? -1 : cur.endpoints().size())
                + " acks=" + client.acks() + " nacks=" + client.nacks()
                + " updates=" + client.updates() + " removals=" + client.removals());
        client.close();
    }

    private static String describe(EndpointSet set) {
        StringBuilder b = new StringBuilder("[");
        boolean first = true;
        for (Endpoint e : set.endpoints()) {
            if (!first) b.append(", ");
            first = false;
            b.append(e.address()).append("(zone=").append(e.zone()).append(",w=").append(e.weight())
                    .append(",healthy=").append(e.healthy()).append(')');
        }
        return b.append(']').toString();
    }
}