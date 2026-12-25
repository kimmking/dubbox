package dev.dubbox.bridge.triple;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.CallContext;
import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Request;
import dev.dubbox.core.Response;
import dev.dubbox.transport.H2Server;
import dev.dubbox.transport.HttpClientTransport;
import dev.dubbox.transport.Pem;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import javax.net.ssl.SSLContext;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 真实 Dubbo 3.3.8 Triple provider 直连验证（ROADMAP 主题 7 验收「真实 3.3 provider 直连通过」）：
 * 进程内起 Dubbo 3.3.8 Triple 服务（gRPC 兼容形态，明文 h2c），TripleBridge 用 JDK HttpClient 直连；
 * 覆盖成功回显、业务异常（Dubbo 映射 grpc-status 2 UNKNOWN → DUBBOX_INTERNAL）、未知方法（12 → UNKNOWN_METHOD），
 * 以及 mTLS H2Server 桥端点端到端。
 */
class TripleBridgeRealProviderTest {
    private static final String HASH = "f68924144f6a6112383e0e3287dfb9452a591fde4f20353684e325eebef359cc";
    private static final String SERVICE = "dubbox.bridge.triple.v1.BridgeEcho";

    private static DubboBootstrap bootstrap;
    private static int providerPort;
    private static ProtoSchema schema;

    private static byte[] json(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static CallContext ctx() {
        return CallContext.builder(System.currentTimeMillis() + 60_000).schemaHash(HASH).build();
    }

    private static int freePort() throws Exception {
        try (ServerSocket probe = new ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }

    private static void awaitPort(int port) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            try (java.net.Socket s = new java.net.Socket("127.0.0.1", port)) {
                return;
            } catch (Exception e) {
                Thread.sleep(30);
            }
        }
        throw new AssertionError("provider port not ready: " + port);
    }

    @BeforeAll
    static void startProvider() throws Exception {
        providerPort = freePort();
        bootstrap = TripleEchoProvider.start(providerPort, new BridgeEchoImpl());
        awaitPort(providerPort);
        schema = ProtoSchema.load(Path.of("src/test/resources/bridge_echo.protoset"));
    }

    @AfterAll
    static void stopProvider() {
        if (bootstrap != null) bootstrap.destroy();
    }

    @Test
    void echoThroughRealDubbo33TripleProvider() {
        TripleBridge bridge = new TripleBridge(schema, new GrpcTripleClient("http://127.0.0.1:" + providerPort), SERVICE);
        byte[] out = bridge.handle(ctx(), json("{\"method\":\"echo\",\"message\":{\"payload\":\"hello-3.3.8\"}}"));
        assertEquals("{\"result\":{\"payload\":\"hello-3.3.8\"}}", new String(out, StandardCharsets.UTF_8));

        // 空消息（无 message 字段）也走通：proto3 全默认值 → 空响应消息 → {} 
        byte[] empty = bridge.handle(ctx(), json("{\"method\":\"echo\"}"));
        assertEquals("{\"result\":{}}", new String(empty, StandardCharsets.UTF_8));
    }

    @Test
    void bizExceptionMapsToStructuredInternal() {
        TripleBridge bridge = new TripleBridge(schema, new GrpcTripleClient("http://127.0.0.1:" + providerPort), SERVICE);
        DubboxException e = assertThrows(DubboxException.class,
                () -> bridge.handle(ctx(), json("{\"method\":\"fail\",\"message\":{\"message\":\"boom-33\"}}")));
        assertEquals("DUBBOX_INTERNAL", e.code());
        assertEquals(13, e.grpcCode());
        assertEquals(500, e.httpStatus());
        assertFalse(e.retryable());
        assertEquals("biz", e.details().get("cause"));
        assertEquals("2", e.details().get("grpc_status"), "Dubbo 3.3 把业务异常映射为 grpc-status 2 (UNKNOWN)");
        assertTrue(e.details().get("grpc_message").contains("boom-33"), "grpc_message=" + e.details().get("grpc_message"));
        assertEquals("dubbo-triple", e.details().get("backend"));
        assertEquals("/dubbox.bridge.triple.v1.BridgeEcho/fail", e.details().get("method"));
    }

    @Test
    void unknownMethodOnRealProviderMapsToUnknownMethod() {
        GrpcTripleClient client = new GrpcTripleClient("http://127.0.0.1:" + providerPort);
        DubboxException e = assertThrows(DubboxException.class,
                () -> client.call("/" + SERVICE + "/nope", new byte[0], 2000));
        assertEquals("DUBBOX_UNKNOWN_METHOD", e.code());
        assertEquals(5, e.grpcCode());
        assertEquals(404, e.httpStatus());
        assertEquals("12", e.details().get("grpc_status"), "Dubbo 3.3 未知方法为 12 UNIMPLEMENTED");
        assertTrue(e.details().get("grpc_message").contains("unimplemented"));
    }

    @Test
    void bridgeServedOverMtlsH2ServerTalksToRealProvider() throws Exception {
        SSLContext serverCtx = Pem.context("../dubbox-transport-http/certs/server.pem",
                "../dubbox-transport-http/certs/server.key", "../dubbox-transport-http/certs/ca.pem");
        SSLContext clientCtx = Pem.context("../dubbox-transport-http/certs/client.pem",
                "../dubbox-transport-http/certs/client.key", "../dubbox-transport-http/certs/ca.pem");
        int port = freePort();
        H2Server server = new H2Server(port, HASH, serverCtx);
        server.registerBridge(TripleBridge.DEFAULT_PATH,
                new TripleBridge(schema, new GrpcTripleClient("http://127.0.0.1:" + providerPort), SERVICE));
        Thread t = new Thread(() -> {
            try {
                server.start();
            } catch (Exception ignored) {
            }
        });
        t.setDaemon(true);
        t.start();
        awaitPort(port);
        HttpClientTransport client = new HttpClientTransport("https://127.0.0.1:" + port, clientCtx);
        try {
            Response resp = client.send(new Request("/" + TripleBridge.DEFAULT_PATH, Map.of(),
                    json("{\"method\":\"echo\",\"message\":{\"payload\":\"via-h2-mtls\"}}")));
            assertTrue(resp.ok());
            assertEquals("{\"result\":{\"payload\":\"via-h2-mtls\"}}", new String(resp.body(), StandardCharsets.UTF_8));

            DubboxException e = assertThrows(DubboxException.class, () -> client.send(
                    new Request("/" + TripleBridge.DEFAULT_PATH, Map.of(),
                            json("{\"method\":\"fail\",\"message\":{\"message\":\"boom-mtls\"}}"))));
            assertEquals("DUBBOX_INTERNAL", e.code());
            assertEquals("biz", e.details().get("cause"));
        } finally {
            server.stop();
        }
    }
}