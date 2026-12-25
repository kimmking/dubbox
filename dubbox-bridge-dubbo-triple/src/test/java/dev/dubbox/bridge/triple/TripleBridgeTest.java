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
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * TripleBridge 单测（无 Dubbo 依赖）：protoset schema 加载、请求校验、错误矩阵全覆盖、
 * gRPC 客户端对假 gRPC 后端（H2Server gRPC 兼容形态）的状态/超时/传输/坏响应映射、
 * 以及 mTLS H2Server 桥端点端到端（无信封可通，spec §7.3）。真实 Dubbo 3.3 provider 见
 * {@link TripleBridgeRealProviderTest}。
 */
class TripleBridgeTest {
    private static final String HASH = "a4f44c04c3d9ec5208eb34f635373dc29bebf0ae76f1021011e656ddcb8b97ff";
    private static final byte[] EMPTY = new byte[0];

    private static H2Server fakeServer;
    private static int fakePort;
    private static ProtoSchema schema;
    private static SSLContext clientSsl;
    private static final String FAKE_URL_PREFIX = "https://127.0.0.1:";

    private static byte[] json(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static CallContext ctx() {
        return CallContext.builder(System.currentTimeMillis() + 60_000).schemaHash(HASH).build();
    }

    private static byte[] frame(byte[] message) {
        byte[] f = new byte[5 + message.length];
        f[1] = (byte) (message.length >>> 24);
        f[2] = (byte) (message.length >>> 16);
        f[3] = (byte) (message.length >>> 8);
        f[4] = (byte) message.length;
        System.arraycopy(message, 0, f, 5, message.length);
        return f;
    }

    private static int freePort() throws Exception {
        try (ServerSocket probe = new ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }

    private static void awaitPort(int port) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (java.net.Socket s = new java.net.Socket("127.0.0.1", port)) {
                return;
            } catch (Exception e) {
                Thread.sleep(20);
            }
        }
        throw new AssertionError("port not ready: " + port);
    }

    private static void startDaemon(H2Server server) {
        Thread t = new Thread(() -> {
            try {
                server.start();
            } catch (Exception ignored) {
            }
        });
        t.setDaemon(true);
        t.start();
    }

    @BeforeAll
    static void startFakeBackend() throws Exception {
        SSLContext serverCtx = Pem.context("../dubbox-transport-http/certs/server.pem",
                "../dubbox-transport-http/certs/server.key", "../dubbox-transport-http/certs/ca.pem");
        clientSsl = Pem.context("../dubbox-transport-http/certs/client.pem",
                "../dubbox-transport-http/certs/client.key", "../dubbox-transport-http/certs/ca.pem");
        fakePort = freePort();
        // 假 gRPC 后端走本模块的 mTLS H2Server（H2Server 只收 prior-knowledge h2，JDK HttpClient 明文走 h2c upgrade，
        // 真实 Dubbo 3.3 provider 支持 upgrade——见 TripleBridgeRealProviderTest；Dubbox H2Server 用 TLS+ALPN h2）
        fakeServer = new H2Server(fakePort, null, serverCtx);
        // 假 gRPC 后端：echo 原样回帧；err:<code> 抛带指定 grpc 码的 DubboxException（H2Server 回 trailers-only 头）
        fakeServer.registerBridge("fake.Echo/ok", (c, b) -> frame(Arrays.copyOfRange(b, 5, b.length)));
        // schema 里的真实方法路径（TripleBridge 按 descriptor 生成 /<package.Service>/<method>）
        fakeServer.registerBridge("dubbox.bridge.triple.v1.BridgeEcho/echo", (c, b) -> frame(Arrays.copyOfRange(b, 5, b.length)));
        fakeServer.registerBridge("dubbox.bridge.triple.v1.BridgeEcho/fail", (c, b) -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return frame(EMPTY);
        });
        fakeServer.registerBridge("fake.Echo/slow", (c, b) -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return frame(EMPTY);
        });
        fakeServer.registerBridge("fake.Echo/garbage", (c, b) -> new byte[]{9, 9, 9});
        for (int code : new int[]{1, 2, 3, 4, 5, 7, 8, 12, 13, 14, 16}) {
            fakeServer.registerBridge("fake.Echo/err" + code, (c, b) -> {
                throw DubboxException.of("FAKE", "fake", code, 500, false, 0, "fake-" + code, Map.of());
            });
        }
        startDaemon(fakeServer);
        awaitPort(fakePort);
        schema = ProtoSchema.load(Path.of("src/test/resources/bridge_echo.protoset"));
    }

    @AfterAll
    static void stopFakeBackend() {
        fakeServer.stop();
    }

    @Test
    void loadsProtosetAndResolvesDescriptors() {
        assertEquals("[dubbox.bridge.triple.v1.BridgeEcho]", schema.serviceNames().toString());
        assertEquals("dubbox.bridge.triple.v1.BridgeEcho", schema.defaultService());
        assertEquals("EchoRequest", schema.method(null, "echo").getInputType().getName());
        assertEquals("EchoReply", schema.method(null, "echo").getOutputType().getName());
        assertThrows(IllegalArgumentException.class, () -> schema.method(null, "nope"));
        assertThrows(IllegalArgumentException.class, () -> schema.method("x.Y", "echo"));
        assertThrows(IllegalArgumentException.class, () -> ProtoSchema.fromBytes(new byte[]{1, 2, 3}));
    }

    @Test
    void rejectsMalformedBridgeRequest() {
        TripleBridge bridge = new TripleBridge(schema, new GrpcTripleClient(FAKE_URL_PREFIX + fakePort, clientSsl));
        for (byte[] bad : new byte[][]{
                EMPTY,
                json("not json"),
                json("[1,2]"),
                json("{\"message\":{\"payload\":\"x\"}}"),
                json("{\"method\":\"\"}"),
                json("{\"method\":\"nope\"}"),
                json("{\"method\":\"echo\",\"message\":{\"nope\":1}}"),
                json("{\"method\":\"echo\",\"message\":\"not-object\"}"),
                json("{\"method\":\"echo\",\"timeout_ms\":0}"),
        }) {
            DubboxException e = assertThrows(DubboxException.class, () -> bridge.handle(ctx(), bad));
            assertEquals("DUBBOX_BRIDGE_BAD_REQUEST", e.code());
            assertEquals(3, e.grpcCode());
            assertEquals(400, e.httpStatus());
            assertFalse(e.retryable());
            assertEquals("dubbo-triple", e.details().get("backend"));
            assertEquals("dubbox-bridge-dubbo-triple", e.details().get("bridge"));
        }
    }

    @Test
    void errorMatrixCoversAllGrpcStatuses() {
        // 逐条核对 README / P7-RESULTS 的错误码矩阵：gRPC status → DUBBOX_*（reason / grpc / http / retryable / cause）
        Object[][] expected = {
                {1, "DUBBOX_UNAVAILABLE", 14, 503, true, "cancelled"},
                {2, "DUBBOX_INTERNAL", 13, 500, false, "biz"},
                {3, "DUBBOX_BRIDGE_BAD_REQUEST", 3, 400, false, "invalid_argument"},
                {4, "DUBBOX_UNAVAILABLE", 14, 503, true, "timeout"},
                {5, "DUBBOX_UNKNOWN_METHOD", 5, 404, false, "unknown_method"},
                {7, "DUBBOX_POLICY_DENIED", 7, 403, false, "denied"},
                {8, "DUBBOX_RATE_LIMITED", 8, 429, true, "resource_exhausted"},
                {12, "DUBBOX_UNKNOWN_METHOD", 5, 404, false, "unknown_method"},
                {13, "DUBBOX_INTERNAL", 13, 500, false, "biz"},
                {14, "DUBBOX_UNAVAILABLE", 14, 503, true, "transport"},
                {16, "DUBBOX_POLICY_DENIED", 7, 403, false, "unauthenticated"},
                {6, "DUBBOX_INTERNAL", 13, 500, false, "grpc_6"},
                {9, "DUBBOX_INTERNAL", 13, 500, false, "grpc_9"},
                {10, "DUBBOX_INTERNAL", 13, 500, false, "grpc_10"},
                {11, "DUBBOX_INTERNAL", 13, 500, false, "grpc_11"},
                {15, "DUBBOX_INTERNAL", 13, 500, false, "grpc_15"},
        };
        for (Object[] row : expected) {
            int grpc = (Integer) row[0];
            DubboxException e = TripleErrors.mapStatus(grpc, "msg-" + grpc, "svc/echo");
            assertEquals(row[1], e.code(), "grpc=" + grpc);
            assertEquals(row[2], e.grpcCode(), "grpc=" + grpc);
            assertEquals(row[3], e.httpStatus(), "grpc=" + grpc);
            assertEquals(row[4], e.retryable(), "grpc=" + grpc);
            assertEquals(row[5], e.details().get("cause"), "grpc=" + grpc);
            assertEquals(Integer.toString(grpc), e.details().get("grpc_status"));
            assertEquals("msg-" + grpc, e.details().get("grpc_message"));
            assertEquals("dubbo-triple", e.details().get("backend"));
            assertEquals("svc/echo", e.details().get("method"));
        }
    }

    @Test
    void clientMapsTrailersOnlyErrorsFromFakeGrpcBackend() {
        GrpcTripleClient client = new GrpcTripleClient(FAKE_URL_PREFIX + fakePort, clientSsl);
        byte[] ok = client.call("/fake.Echo/ok", new byte[]{1, 2, 3}, 2000);
        assertArrayEquals(new byte[]{1, 2, 3}, ok);

        int[] codes = {1, 2, 3, 4, 5, 7, 8, 12, 13, 14, 16};
        for (int code : codes) {
            DubboxException e = assertThrows(DubboxException.class,
                    () -> client.call("/fake.Echo/err" + code, EMPTY, 2000), "grpc=" + code);
            DubboxException expected = TripleErrors.mapStatus(code, "fake-" + code, "/fake.Echo/err" + code);
            assertEquals(expected.code(), e.code(), "grpc=" + code);
            assertEquals(expected.grpcCode(), e.grpcCode(), "grpc=" + code);
            assertEquals("fake-" + code, e.details().get("grpc_message"), "grpc=" + code);
        }
    }

    @Test
    void clientMapsTimeoutTransportAndBadResponse() {
        GrpcTripleClient client = new GrpcTripleClient(FAKE_URL_PREFIX + fakePort, clientSsl);
        DubboxException timeout = assertThrows(DubboxException.class,
                () -> client.call("/fake.Echo/slow", EMPTY, 100));
        assertEquals("DUBBOX_UNAVAILABLE", timeout.code());
        assertEquals("timeout", timeout.details().get("cause"));
        assertEquals("100", timeout.details().get("timeout_ms"));
        assertTrue(timeout.retryable());

        DubboxException bad = assertThrows(DubboxException.class,
                () -> client.call("/fake.Echo/garbage", EMPTY, 2000));
        assertEquals("DUBBOX_INTERNAL", bad.code());
        assertEquals("bad_response", bad.details().get("cause"));

        int closed;
        try {
            closed = freePort();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        GrpcTripleClient dead = new GrpcTripleClient(FAKE_URL_PREFIX + closed, clientSsl);
        DubboxException transport = assertThrows(DubboxException.class, () -> dead.call("/fake.Echo/ok", EMPTY, 2000));
        assertEquals("DUBBOX_UNAVAILABLE", transport.code());
        assertTrue(transport.retryable());
        assertEquals("transport", transport.details().get("cause"));
    }

    @Test
    void bridgeEndToEndOverMtlsH2ServerWithFakeBackend() throws Exception {
        SSLContext serverCtx = Pem.context("../dubbox-transport-http/certs/server.pem",
                "../dubbox-transport-http/certs/server.key", "../dubbox-transport-http/certs/ca.pem");
        SSLContext clientCtx = Pem.context("../dubbox-transport-http/certs/client.pem",
                "../dubbox-transport-http/certs/client.key", "../dubbox-transport-http/certs/ca.pem");
        int port = freePort();
        H2Server server = new H2Server(port, HASH, serverCtx);
        server.registerBridge(TripleBridge.DEFAULT_PATH,
                new TripleBridge(schema, new GrpcTripleClient(FAKE_URL_PREFIX + fakePort, clientSsl)));
        startDaemon(server);
        awaitPort(port);
        HttpClientTransport client = new HttpClientTransport("https://127.0.0.1:" + port, clientCtx);
        try {
            // 桥端点：无信封头也可通（spec §7.3），JSON → protobuf → gRPC → JSON
            Response resp = client.send(new Request("/" + TripleBridge.DEFAULT_PATH, Map.of(),
                    json("{\"method\":\"echo\",\"message\":{\"payload\":\"hi-bridge\"}}")));
            assertTrue(resp.ok());
            assertEquals("{\"result\":{\"payload\":\"hi-bridge\"}}", new String(resp.body(), StandardCharsets.UTF_8));

            // 桥端点透传下游超时：假后端 fail 路径 sleep 600ms，桥 timeout_ms=100 → UNAVAILABLE/timeout（结构化错误体）
            DubboxException e = assertThrows(DubboxException.class, () -> client.send(
                    new Request("/" + TripleBridge.DEFAULT_PATH, Map.of(),
                            json("{\"method\":\"fail\",\"message\":{\"message\":\"slow\"},\"timeout_ms\":100}"))));
            assertEquals("DUBBOX_UNAVAILABLE", e.code());
            assertEquals("timeout", e.details().get("cause"));
        } finally {
            server.stop();
        }
    }

    @Test
    void helpersParsePercentEncodedMessagesAndStatuses() {
        assertEquals("unimplemented method:nope", GrpcTripleClient.percentDecode("unimplemented%20method%3Anope"));
        assertEquals("plain", GrpcTripleClient.percentDecode("plain"));
        assertEquals(12, GrpcTripleClient.parseGrpcStatus("12"));
        assertEquals(2, GrpcTripleClient.parseGrpcStatus("abc"));
        assertEquals(2, GrpcTripleClient.parseGrpcStatus("99"));
        assertEquals(0, GrpcTripleClient.parseGrpcStatus(null));
    }
}