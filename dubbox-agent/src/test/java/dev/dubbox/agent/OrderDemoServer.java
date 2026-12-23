package dev.dubbox.agent;

import dev.dubbox.codec.Proto;
import dev.dubbox.codec.SchemaHash;
import dev.dubbox.core.DubboxException;
import dev.dubbox.transport.H2Server;
import dev.dubbox.transport.Pem;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 仅测试/手工 demo 用的最小 OrderService 服务端（H2Server + mTLS），
 * 给 {@link McpServer} 的真实 stdio 冒烟用；不是产品代码。
 *
 * <p>用法：{@code OrderDemoServer <port> <server.pem> <server.key> <ca.pem> <descriptor.pb>}</p>
 */
public final class OrderDemoServer {
    private OrderDemoServer() {}

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        javax.net.ssl.SSLContext ctx = Pem.context(args[1], args[2], args[3]);
        String hash = SchemaHash.of(Files.readAllBytes(Path.of(args[4])));
        H2Server server = new H2Server(port, hash, ctx);
        server.register("shop.v1.OrderService/GetOrder", (c, b) -> order(text(b, 1), "PAID"));
        server.registerWrite("shop.v1.OrderService/CreateOrder", (c, b) -> order(text(b, 1), "CREATED"));
        server.register("shop.v1.OrderService/Fail", (c, b) -> {
            throw DubboxException.of("DUBBOX_BUDGET_EXHAUSTED", "resource_exhausted", 8, 429, false, 1000,
                    "Do not retry this call; request a new budget token from the control plane.",
                    Map.of("scope", "calls", "limit", "3", "retry_after_ms", "1000"));
        });
        System.out.println("READY port=" + port);
        System.out.flush();
        server.start();
    }

    private static byte[] order(String id, String status) {
        return new Proto.Writer().string(1, id).string(2, "SKU-1").varint(3, 2).string(4, status).toBytes();
    }

    private static String text(byte[] body, int field) {
        try {
            Map<Integer, List<Object>> m = Proto.parse(body);
            List<Object> v = m.get(field);
            if (v == null || v.isEmpty()) return "";
            Object o = v.get(v.size() - 1);
            return o instanceof byte[] b ? new String(b, StandardCharsets.UTF_8) : String.valueOf(o);
        } catch (RuntimeException e) {
            return "";
        }
    }
}