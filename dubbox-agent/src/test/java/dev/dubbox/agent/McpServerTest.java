package dev.dubbox.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.dubbox.agent.DescriptorSchema.Service;
import dev.dubbox.codec.Proto;
import dev.dubbox.codec.SchemaHash;
import dev.dubbox.core.CallContext;
import dev.dubbox.core.Client;
import dev.dubbox.core.DubboxException;
import dev.dubbox.transport.H2Server;
import dev.dubbox.transport.HttpClientTransport;
import dev.dubbox.transport.Pem;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * MCP stdio 适配器端到端：JSON-RPC（initialize / tools/list / tools/call）→ Dubbox/1 信封调用
 * → 真实 H2Server（mTLS + 写方法幂等键校验 + 预算错误体）。
 */
class McpServerTest {
    private static final String CERTS = "../dubbox-transport-http/certs/";
    private static byte[] descriptor;
    private static String hash;
    private static Service service;
    private static H2Server server;
    private static McpServer mcp;
    private static Thread serverThread;

    @BeforeAll static void start() throws Exception {
        descriptor = DescriptorSchemaTest.resource("shop-orders.pb");
        hash = SchemaHash.of(descriptor);
        service = DescriptorSchema.parse(descriptor, "shop.v1.OrderService");
        javax.net.ssl.SSLContext serverCtx = Pem.context(CERTS + "server.pem", CERTS + "server.key", CERTS + "ca.pem");
        javax.net.ssl.SSLContext clientCtx = Pem.context(CERTS + "client.pem", CERTS + "client.key", CERTS + "ca.pem");
        int port;
        try (ServerSocket probe = new ServerSocket(0)) { port = probe.getLocalPort(); }
        server = new H2Server(port, hash, serverCtx);
        server.register("shop.v1.OrderService/GetOrder", (ctx, body) -> order("ord-1", "SKU-1", 2, "PAID"));
        server.registerWrite("shop.v1.OrderService/CreateOrder", (ctx, body) -> order("ord-2", "SKU-2", 1, "CREATED"));
        server.register("shop.v1.OrderService/Fail", (ctx, body) -> {
            throw DubboxException.of("DUBBOX_BUDGET_EXHAUSTED", "resource_exhausted", 8, 429, false, 1000,
                    "Do not retry this call; request a new budget token from the control plane.",
                    Map.of("scope", "calls", "limit", "3", "retry_after_ms", "1000"));
        });
        serverThread = new Thread(() -> {
            try { server.start(); } catch (Exception ignored) { /* 测试线程收尾 */ }
        });
        serverThread.start();
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (Socket probe = new Socket("127.0.0.1", port)) { break; }
            catch (Exception e) { Thread.sleep(50); }
        }
        mcp = new McpServer(new HttpClientTransport("https://127.0.0.1:" + port, clientCtx), service, hash,
                null, "task-42", "acme", 5000);
    }

    @AfterAll static void stop() {
        server.stop();
        serverThread.interrupt();
    }

    private static byte[] order(String id, String sku, int qty, String status) {
        return new Proto.Writer().string(1, id).string(2, sku).varint(3, qty).string(4, status).toBytes();
    }

    private static Map<String, Object> rpc(McpServer server, String line) {
        String resp = server.handleLine(line);
        assertNotNull(resp, "expected a JSON-RPC response");
        return Json.obj(Json.parse(resp));
    }

    private static Map<String, Object> invoke(McpServer server, String tool, Map<String, Object> args) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", tool);
        params.put("arguments", args);
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("jsonrpc", "2.0");
        req.put("id", 7);
        req.put("method", "tools/call");
        req.put("params", params);
        Map<String, Object> resp = rpc(server, Json.compact(req));
        assertNull(resp.get("error"), "unexpected JSON-RPC error: " + resp.get("error"));
        return Json.obj(resp.get("result"));
    }

    private static Map<String, Object> payload(Map<String, Object> toolResult) {
        List<Object> content = Json.arr(toolResult.get("content"));
        String text = (String) Json.obj(content.get(0)).get("text");
        return Json.obj(Json.parse(text));
    }

    // ---- JSON-RPC 层 ----

    @Test void initializeEchoesProtocolVersionAndAdvertisesTools() {
        Map<String, Object> r = rpc(mcp,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}");
        Map<String, Object> result = Json.obj(r.get("result"));
        assertEquals("2025-06-18", result.get("protocolVersion"));
        assertEquals("dubbox-mcp", Json.obj(result.get("serverInfo")).get("name"));
        assertNotNull(Json.obj(result.get("capabilities")).get("tools"));
    }

    @Test void initializeFallsBackToDefaultProtocolVersion() {
        Map<String, Object> r = rpc(mcp, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\",\"params\":{}}");
        assertEquals(McpServer.DEFAULT_PROTOCOL_VERSION, Json.obj(r.get("result")).get("protocolVersion"));
    }

    @Test void toolsListComesFromDescriptorWithComments() {
        Map<String, Object> r = rpc(mcp, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}");
        List<Object> tools = Json.arr(Json.obj(r.get("result")).get("tools"));
        assertEquals(3, tools.size());
        Map<String, Object> first = Json.obj(tools.get(0));
        assertEquals("shop_v1_OrderService_GetOrder", first.get("name"));
        assertEquals("读取一笔订单。只读方法（safe），不要求幂等键。", first.get("description"));
        assertNotNull(first.get("inputSchema"));
    }

    @Test void pingNotificationAndUnknownMethod() {
        Map<String, Object> ping = rpc(mcp, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"ping\"}");
        assertNotNull(ping.get("result"));
        assertNull(mcp.handleLine("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"));
        Map<String, Object> unknown = rpc(mcp, "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"nope\"}");
        assertEquals(-32601L, ((Number) Json.obj(unknown.get("error")).get("code")).longValue());
        Map<String, Object> garbage = rpc(mcp, "{not json");
        assertEquals(-32700L, ((Number) Json.obj(garbage.get("error")).get("code")).longValue());
    }

    // ---- tools/call → 真实内核 ----

    @Test void getOrderRoundTripsThroughEnvelopeAndDecodesResponse() {
        Map<String, Object> result = invoke(mcp, "shop_v1_OrderService_GetOrder", Map.of("orderId", "ord-1"));
        assertEquals(Boolean.FALSE, result.get("isError"));
        Map<String, Object> p = payload(result);
        assertEquals("ord-1", p.get("orderId"));
        assertEquals("SKU-1", p.get("sku"));
        assertEquals(2L, ((Number) p.get("qty")).longValue());
        assertEquals("PAID", p.get("status"));
    }

    /** 服务端 registerWrite：缺 dubbox-idempotency-key 会被信封校验拒绝；成功证明宿主侧已生成。 */
    @Test void createOrderSucceedsBecauseHostSupplyIdempotencyKey() {
        Map<String, Object> result = invoke(mcp, "shop_v1_OrderService_CreateOrder",
                Map.of("orderId", "ord-2", "sku", "SKU-2", "qty", 1));
        assertEquals(Boolean.FALSE, result.get("isError"));
        assertEquals("CREATED", payload(result).get("status"));
    }

    @Test void budgetErrorBecomesMachineReadableToolError() {
        Map<String, Object> result = invoke(mcp, "shop_v1_OrderService_Fail", Map.of("grpcCode", 8));
        assertEquals(Boolean.TRUE, result.get("isError"));
        Map<String, Object> p = payload(result);
        assertEquals("DUBBOX_BUDGET_EXHAUSTED", p.get("code"));
        assertEquals("resource_exhausted", p.get("grpc"));
        assertEquals(8L, ((Number) p.get("grpc_code")).longValue());
        assertEquals(429L, ((Number) p.get("http_status")).longValue());
        assertEquals(Boolean.FALSE, p.get("retryable"));
        assertEquals(1000L, ((Number) p.get("retry_after_ms")).longValue());
        assertNotNull(p.get("fix_hint"));
        assertEquals("calls", Json.obj(p.get("details")).get("scope"));
    }

    @Test void unknownToolAndInvalidArgsAreToolErrorsNotRpcErrors() {
        Map<String, Object> unknown = invoke(mcp, "nope", Map.of());
        assertEquals(Boolean.TRUE, unknown.get("isError"));
        assertEquals("UNKNOWN_TOOL", payload(unknown).get("code"));

        Map<String, Object> bad = invoke(mcp, "shop_v1_OrderService_CreateOrder", Map.of("qty", "abc"));
        assertEquals(Boolean.TRUE, bad.get("isError"));
        assertEquals("INVALID_ARGS", payload(bad).get("code"));
    }

    @Test void serveLoopReadsLinesAndWritesOneResponsePerRequest() throws Exception {
        String input = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}\n"
                + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":"
                + "{\"name\":\"shop_v1_OrderService_GetOrder\",\"arguments\":{\"orderId\":\"ord-1\"}}}\n";
        java.io.ByteArrayInputStream in = new java.io.ByteArrayInputStream(
                input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        mcp.serve(in, out);
        String[] lines = out.toString(java.nio.charset.StandardCharsets.UTF_8).split("\n");
        assertEquals(2, lines.length, "notification 不得产生响应行");
        assertTrue(lines[0].contains("shop_v1_OrderService_GetOrder"));
        assertTrue(lines[1].contains("PAID"));
    }

    // ---- 信封字段：注入 fake Client 直接看 CallContext ----

    @Test void envelopeCarriesSchemaHashIntentTenantAndHostGeneratedKeyOnlyForWrites() {
        Map<String, CallContext> seen = new LinkedHashMap<>();
        Client fake = (method, ctx, body) -> {
            seen.put(method, ctx);
            return order("x", "y", 1, "PAID");
        };
        McpServer local = new McpServer(fake, service, "hash-abc", "v1;id=tok-1;calls=3", "task-42", "acme", 5000);
        invoke(local, "shop_v1_OrderService_GetOrder", Map.of("orderId", "o"));
        invoke(local, "shop_v1_OrderService_CreateOrder", Map.of("orderId", "o", "sku", "s", "qty", 1));

        CallContext read = seen.get("shop.v1.OrderService/GetOrder");
        CallContext write = seen.get("shop.v1.OrderService/CreateOrder");
        assertNull(read.idempotencyKey(), "read 不带幂等键");
        assertFalse(read.write());
        assertNotNull(write.idempotencyKey(), "write 的幂等键由宿主生成");
        assertTrue(write.idempotencyKey().startsWith("mcp-"));
        assertTrue(write.write());
        assertEquals("hash-abc", write.schemaHash());
        assertEquals("task-42", write.intent());
        assertEquals("acme", write.tenant());
        assertEquals("v1;id=tok-1;calls=3", write.budgetToken());
        assertTrue(write.deadlineMs() > System.currentTimeMillis());
    }
}