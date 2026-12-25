package dev.dubbox.bridge.dubbo;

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
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.service.GenericService;
import org.junit.jupiter.api.Test;

/**
 * 迁移桥测试（不依赖注册中心与真实 provider）：泛化调用参数/类型推断、返回序列化、
 * 后端异常 → 结构化错误体（timeout / biz / transport）、请求体非法、以及挂在真实
 * mTLS H2Server 桥端点上无信封可通的端到端调用。
 */
class DubboBridgeTest {
    private static final String HASH = "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc";
    private static final byte[] EMPTY_CTX = new byte[0];

    private static CallContext ctx() {
        return CallContext.builder(System.currentTimeMillis() + 60_000).schemaHash(HASH).build();
    }

    private static byte[] json(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void invokesGenericServiceWithExplicitTypes() {
        AtomicReference<String> seenMethod = new AtomicReference<>();
        AtomicReference<String[]> seenTypes = new AtomicReference<>();
        AtomicReference<Object[]> seenArgs = new AtomicReference<>();
        GenericService svc = (method, types, args) -> {
            seenMethod.set(method);
            seenTypes.set(types);
            seenArgs.set(args);
            return "hello world";
        };
        DubboBridge bridge = new DubboBridge(svc);
        byte[] out = bridge.handle(ctx(), json(
                "{\"method\":\"sayHello\",\"types\":[\"java.lang.String\"],\"args\":[\"world\"]}"));
        assertEquals("sayHello", seenMethod.get());
        assertArrayEquals(new String[]{"java.lang.String"}, seenTypes.get());
        assertEquals("world", seenArgs.get()[0]);
        assertEquals("{\"result\":\"hello world\"}", new String(out, StandardCharsets.UTF_8));
    }

    @Test
    void infersTypesFromJsonArgs() {
        AtomicReference<String[]> seenTypes = new AtomicReference<>();
        AtomicReference<Object[]> seenArgs = new AtomicReference<>();
        GenericService svc = (method, types, args) -> {
            seenTypes.set(types);
            seenArgs.set(args);
            return args.length;
        };
        DubboBridge bridge = new DubboBridge(svc);
        byte[] out = bridge.handle(ctx(), json(
                "{\"method\":\"mix\",\"args\":[1,\"a\",true,2.5,null]}"));
        assertArrayEquals(new String[]{"java.lang.Integer", "java.lang.String", "java.lang.Boolean",
                "java.lang.Double", "java.lang.Object"}, seenTypes.get());
        assertEquals(1L, seenArgs.get()[0]);
        assertEquals("a", seenArgs.get()[1]);
        assertEquals(true, seenArgs.get()[2]);
        assertEquals(2.5, seenArgs.get()[3]);
        assertNull(seenArgs.get()[4]);
        assertEquals("{\"result\":5}", new String(out, StandardCharsets.UTF_8));
    }

    @Test
    void mapsRpcExceptionTimeoutToUnavailable() {
        GenericService svc = (method, types, args) -> {
            throw new RpcException(RpcException.TIMEOUT_EXCEPTION, "timeout waiting for provider");
        };
        DubboBridge bridge = new DubboBridge(svc);
        DubboxException e = assertThrows(DubboxException.class,
                () -> bridge.handle(ctx(), json("{\"method\":\"slow\",\"args\":[]}")));
        assertEquals("DUBBOX_UNAVAILABLE", e.code());
        assertEquals(14, e.grpcCode());
        assertEquals(503, e.httpStatus());
        assertTrue(e.retryable());
        assertEquals(100, e.retryAfterMs());
        assertEquals("timeout", e.details().get("cause"));
        assertEquals("slow", e.details().get("method"));
        assertEquals("dubbo", e.details().get("backend"));
    }

    @Test
    void mapsBusinessExceptionToInternal() {
        GenericService svc = (method, types, args) -> {
            throw new RpcException(RpcException.BIZ_EXCEPTION, "provider business failure");
        };
        DubboBridge bridge = new DubboBridge(svc);
        DubboxException e = assertThrows(DubboxException.class,
                () -> bridge.handle(ctx(), json("{\"method\":\"boom\",\"args\":[]}")));
        assertEquals("DUBBOX_INTERNAL", e.code());
        assertEquals(13, e.grpcCode());
        assertEquals(500, e.httpStatus());
        assertFalse(e.retryable());
        assertEquals("biz", e.details().get("cause"));
        assertEquals("boom", e.details().get("method"));
        assertNotNull(e.details().get("error_class"));
    }

    @Test
    void mapsTransportExceptionToUnavailable() {
        GenericService svc = (method, types, args) -> {
            throw new RpcException(RpcException.NETWORK_EXCEPTION, "no provider available");
        };
        DubboBridge bridge = new DubboBridge(svc);
        DubboxException e = assertThrows(DubboxException.class,
                () -> bridge.handle(ctx(), json("{\"method\":\"x\",\"args\":[]}")));
        assertEquals("DUBBOX_UNAVAILABLE", e.code());
        assertTrue(e.retryable());
        assertEquals("transport", e.details().get("cause"));
    }

    @Test
    void rejectsMalformedBridgeRequest() {
        GenericService svc = (method, types, args) -> "unused";
        DubboBridge bridge = new DubboBridge(svc);
        for (byte[] bad : new byte[][]{
                EMPTY_CTX,
                json("not json"),
                json("[1,2,3]"),
                json("{\"args\":[\"x\"]}"),
                json("{\"method\":\"m\",\"types\":[\"java.lang.String\"],\"args\":[]}"),
        }) {
            DubboxException e = assertThrows(DubboxException.class, () -> bridge.handle(ctx(), bad));
            assertEquals("DUBBOX_BRIDGE_BAD_REQUEST", e.code());
            assertEquals(3, e.grpcCode());
            assertEquals(400, e.httpStatus());
            assertFalse(e.retryable());
        }
    }

    @Test
    void bridgeIsServedOverMtlsH2WithoutEnvelope() throws Exception {
        SSLContext serverCtx = Pem.context("../dubbox-transport-http/certs/server.pem",
                "../dubbox-transport-http/certs/server.key", "../dubbox-transport-http/certs/ca.pem");
        SSLContext clientCtx = Pem.context("../dubbox-transport-http/certs/client.pem",
                "../dubbox-transport-http/certs/client.key", "../dubbox-transport-http/certs/ca.pem");
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        GenericService svc = (method, types, args) -> "ok:" + method + ":" + args.length;
        H2Server server = new H2Server(port, HASH, serverCtx);
        server.registerBridge(DubboBridge.DEFAULT_PATH, new DubboBridge(svc));
        server.registerBridge("dubbox.bridge.v1.DubboBridge/Timeout", (c, b) -> {
            throw DubboErrors.map(new RpcException(RpcException.TIMEOUT_EXCEPTION, "timeout"), "slow");
        });
        Thread t = new Thread(() -> {
            try { server.start(); } catch (Exception ignored) { }
        });
        t.start();
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (java.net.Socket s = new java.net.Socket("127.0.0.1", port)) {
                break;
            } catch (Exception e) {
                Thread.sleep(50);
            }
        }
        HttpClientTransport client = new HttpClientTransport("https://127.0.0.1:" + port, clientCtx);
        try {
            // 桥端点：无信封头也可通（spec §7.3）
            Response resp = client.send(new Request("/" + DubboBridge.DEFAULT_PATH, Map.of(),
                    json("{\"method\":\"sayHello\",\"args\":[\"world\"]}")));
            assertTrue(resp.ok());
            assertEquals("{\"result\":\"ok:sayHello:1\"}", new String(resp.body(), StandardCharsets.UTF_8));

            // 后端超时 → 结构化错误体（trailers-only 头带 DUBBOX_* 字段）
            DubboxException e = assertThrows(DubboxException.class, () -> client.send(
                    new Request("/dubbox.bridge.v1.DubboBridge/Timeout", Map.of(), EMPTY_CTX)));
            assertEquals("DUBBOX_UNAVAILABLE", e.code());
            assertEquals(14, e.grpcCode());
        } finally {
            server.stop();
            t.interrupt();
        }
    }
}
