package dev.dubbox.bridge.triple;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.DubboxException;
import dev.dubbox.transport.H2Server;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** B8 反向桥：Dubbo 3.3 Triple / gRPC 兼容消费端 → Dubbox 服务端（无 dubbox-* 信封）。 */
class TripleInboundBridgeTest {
    private static H2Server server;
    private static GrpcTripleClient client;
    private static int port;

    @BeforeAll
    static void start() throws Exception {
        try (ServerSocket probe = new ServerSocket(0)) { port = probe.getLocalPort(); }
        server = TripleInboundBridge.install(port, null, null, Map.of(
                "/dubbox.bridge.triple.v1.Reverse/Echo", (c, b) -> b,
                "/dubbox.bridge.triple.v1.Reverse/Deny", (c, b) -> {
                    throw DubboxException.policyDenied("pol-deny-pii-region", "denied");
                },
                "/dubbox.bridge.triple.v1.Reverse/Deadline", (c, b) ->
                        Long.toString(c == null ? 0 : c.deadlineMs()).getBytes(StandardCharsets.US_ASCII)));
        Thread t = new Thread(() -> {
            try { server.start(); } catch (Exception ignored) { }
        });
        t.setDaemon(true);
        t.start();
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (Socket s = new Socket("127.0.0.1", port)) { break; }
            catch (Exception e) { Thread.sleep(20); }
        }
        client = new GrpcTripleClient("http://127.0.0.1:" + port);
    }

    @AfterAll
    static void stop() {
        client.close();
        server.stop();
    }

    @Test
    void tripleConsumerWithoutEnvelopeEchoes() {
        byte[] msg = "triple-inbound".getBytes(StandardCharsets.US_ASCII);
        assertArrayEquals(msg, client.call("/dubbox.bridge.triple.v1.Reverse/Echo", msg, 3000));
    }

    @Test
    void multiFramePayloadOverLeanH2cConnection() {
        byte[] msg = new byte[30 * 1024]; // 跨多个 16 KiB DATA 帧，且 ≤ lean 客户端 32 KiB 阈值
        for (int i = 0; i < msg.length; i++) msg[i] = (byte) i;
        assertArrayEquals(msg, client.call("/dubbox.bridge.triple.v1.Reverse/Echo", msg, 5000));
    }

    @Test
    void dubboxErrorMapsToGrpcStatusForTripleConsumer() {
        DubboxException e = assertThrows(DubboxException.class,
                () -> client.call("/dubbox.bridge.triple.v1.Reverse/Deny", new byte[]{1}, 3000));
        assertEquals(7, e.grpcCode(), "DUBBOX_POLICY_DENIED → grpc-status 7");
    }

    @Test
    void grpcTimeoutBecomesCallContextDeadline() {
        long before = System.currentTimeMillis();
        byte[] out = client.call("/dubbox.bridge.triple.v1.Reverse/Deadline", new byte[]{1}, 1500);
        long deadline = Long.parseLong(new String(out, StandardCharsets.US_ASCII));
        assertTrue(deadline >= before + 1400 && deadline <= before + 3500,
                "grpc-timeout 应映射为 CallContext.deadlineMs(): " + deadline + " / before=" + before);
    }

    @Test
    void malformedGrpcFrameRejected() {
        assertThrows(DubboxException.class, () -> TripleInboundBridge.unframe(new byte[]{0, 0, 1}));
        assertThrows(DubboxException.class, () -> TripleInboundBridge.unframe(new byte[]{1, 0, 0, 0, 0, 1}));
        assertThrows(DubboxException.class, () -> TripleInboundBridge.unframe(new byte[]{0, 0, 0, 0, 9, 1}));
    }
}
