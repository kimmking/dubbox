package dev.dubbox.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.dubbox.agent.DescriptorSchema.Service;
import dev.dubbox.codec.Proto;
import dev.dubbox.codec.SchemaHash;
import dev.dubbox.transport.H2Server;
import dev.dubbox.transport.HttpClientTransport;
import dev.dubbox.transport.Pem;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * MCP Streamable HTTP 端到端：HTTP 端点 → McpServer JSON-RPC 分发 → Dubbox/1 信封调用 → 真实 H2Server（mTLS）。
 * 覆盖：initialize 会话下发、缺 session 拒绝、tools/list、tools/call（读/写）、SSE 响应形态、
 * 通知 202、DELETE 终止会话、GET 405、批量 400。
 */
class McpHttpServerTest {
    private static final String CERTS = "../dubbox-transport-http/certs/";
    private static H2Server kernelServer;
    private static Thread serverThread;
    private static McpServer mcp;
    private static McpHttpServer http;
    private static HttpClient client;
    private static String sessionId;

    @BeforeAll static void start() throws Exception {
        byte[] descriptor = DescriptorSchemaTest.resource("shop-orders.pb");
        String hash = SchemaHash.of(descriptor);
        Service service = DescriptorSchema.parse(descriptor, "shop.v1.OrderService");
        javax.net.ssl.SSLContext serverCtx = Pem.context(CERTS + "server.pem", CERTS + "server.key", CERTS + "ca.pem");
        javax.net.ssl.SSLContext clientCtx = Pem.context(CERTS + "client.pem", CERTS + "client.key", CERTS + "ca.pem");
        int port;
        try (ServerSocket probe = new ServerSocket(0)) { port = probe.getLocalPort(); }
        kernelServer = new H2Server(port, hash, serverCtx);
        kernelServer.register("shop.v1.OrderService/GetOrder", (ctx, body) -> order("ord-1", "SKU-1", 2, "PAID"));
        kernelServer.registerWrite("shop.v1.OrderService/CreateOrder", (ctx, body) -> order("ord-2", "SKU-2", 1, "CREATED"));
        serverThread = new Thread(() -> {
            try { kernelServer.start(); } catch (Exception ignored) { /* 测试收尾 */ }
        });
        serverThread.start();
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (Socket probe = new Socket("127.0.0.1", port)) { break; }
            catch (Exception e) { Thread.sleep(50); }
        }
        mcp = new McpServer(new HttpClientTransport("https://127.0.0.1:" + port, clientCtx), service, hash,
                null, "task-http", "acme", 5000);
        http = new McpHttpServer(mcp, "127.0.0.1", 0, "/mcp");
        http.start();
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        sessionId = initialize();
    }

    @AfterAll static void stop() {
        if (http != null) http.stop();
        if (kernelServer != null) kernelServer.stop();
        if (serverThread != null) serverThread.interrupt();
    }

    private static byte[] order(String id, String sku, int qty, String status) {
        return new Proto.Writer().string(1, id).string(2, sku).varint(3, qty).string(4, status).toBytes();
    }

    private static HttpResponse<String> post(String body, String session, String accept) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(http.endpointUrl()))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (accept != null) b.header("Accept", accept);
        if (session != null) b.header(McpHttpServer.SESSION_HEADER, session);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String initialize() throws Exception {
        HttpResponse<String> r = post(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}",
                null, "application/json, text/event-stream");
        assertEquals(200, r.statusCode(), r.body());
        String sid = r.headers().firstValue(McpHttpServer.SESSION_HEADER).orElse(null);
        assertNotNull(sid, "initialize must return Mcp-Session-Id");
        assertFalse(sid.isBlank());
        Map<String, Object> resp = Json.obj(Json.parse(r.body()));
        Map<String, Object> result = Json.obj(resp.get("result"));
        assertEquals("2025-06-18", result.get("protocolVersion"));
        return sid;
    }

    @Test void sessionIsRequiredAfterInitialize() throws Exception {
        HttpResponse<String> r = post("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}",
                null, "application/json");
        assertEquals(400, r.statusCode(), r.body());
        Map<String, Object> err = Json.obj(Json.obj(Json.parse(r.body())).get("error"));
        assertEquals(-32000, ((Number) err.get("code")).intValue());

        // 未知 session 同样拒绝
        HttpResponse<String> bad = post("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}",
                "deadbeef", "application/json");
        assertEquals(400, bad.statusCode());
    }

    @Test void toolsListOverHttp() throws Exception {
        HttpResponse<String> r = post("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/list\"}",
                sessionId, "application/json");
        assertEquals(200, r.statusCode(), r.body());
        Map<String, Object> result = Json.obj(Json.obj(Json.parse(r.body())).get("result"));
        List<Object> tools = Json.arr(result.get("tools"));
        assertEquals(3, tools.size());
        assertEquals("shop_v1_OrderService_GetOrder", Json.obj(tools.get(0)).get("name"));
    }

    @Test void toolsCallReadAndWriteOverHttp() throws Exception {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("orderId", "ord-1");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", "shop_v1_OrderService_GetOrder");
        params.put("arguments", args);
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("jsonrpc", "2.0");
        req.put("id", 5);
        req.put("method", "tools/call");
        req.put("params", params);
        HttpResponse<String> r = post(Json.compact(req), sessionId, "application/json");
        assertEquals(200, r.statusCode(), r.body());
        Map<String, Object> result = Json.obj(Json.obj(Json.parse(r.body())).get("result"));
        assertEquals(false, result.get("isError"));
        String text = (String) Json.obj(Json.arr(result.get("content")).get(0)).get("text");
        assertTrue(text.contains("PAID"), text);

        // 写方法：幂等键由宿主生成，调用成功
        Map<String, Object> wargs = new LinkedHashMap<>();
        wargs.put("orderId", "ord-2");
        wargs.put("sku", "SKU-2");
        wargs.put("qty", 1);
        params.put("name", "shop_v1_OrderService_CreateOrder");
        params.put("arguments", wargs);
        req.put("id", 6);
        HttpResponse<String> w = post(Json.compact(req), sessionId, "application/json");
        assertEquals(200, w.statusCode(), w.body());
        Map<String, Object> wres = Json.obj(Json.obj(Json.parse(w.body())).get("result"));
        assertEquals(false, wres.get("isError"));
        String wtext = (String) Json.obj(Json.arr(wres.get("content")).get(0)).get("text");
        assertTrue(wtext.contains("CREATED"), wtext);
    }

    @Test void sseResponseWhenClientAcceptsOnlyEventStream() throws Exception {
        HttpResponse<String> r = post("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/list\"}",
                sessionId, "text/event-stream");
        assertEquals(200, r.statusCode());
        String ct = r.headers().firstValue("Content-Type").orElse("");
        assertTrue(ct.startsWith("text/event-stream"), ct);
        String body = r.body();
        assertTrue(body.startsWith("event: message\ndata: "), body);
        String json = body.substring("event: message\ndata: ".length()).strip();
        Map<String, Object> resp = Json.obj(Json.parse(json));
        assertEquals(7, ((Number) resp.get("id")).intValue());
        assertNotNull(Json.obj(resp.get("result")).get("tools"));
    }

    @Test void notificationReturns202WithoutBody() throws Exception {
        HttpResponse<String> r = post("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}",
                sessionId, "application/json");
        assertEquals(202, r.statusCode());
        assertEquals("", r.body());
    }

    @Test void getIs405AndBatchIs400() throws Exception {
        HttpRequest get = HttpRequest.newBuilder(URI.create(http.endpointUrl())).GET().build();
        HttpResponse<String> r = client.send(get, HttpResponse.BodyHandlers.ofString());
        assertEquals(405, r.statusCode());
        assertEquals("POST, DELETE", r.headers().firstValue("Allow").orElse(""));

        HttpResponse<String> batch = post("[{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"tools/list\"}]",
                sessionId, "application/json");
        assertEquals(400, batch.statusCode());
    }

    @Test void deleteTerminatesSession() throws Exception {
        // 单独建一个会话，避免影响其它测试共享的 sessionId
        HttpResponse<String> init = post(
                "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}",
                null, "application/json");
        String sid = init.headers().firstValue(McpHttpServer.SESSION_HEADER).orElseThrow();
        HttpRequest del = HttpRequest.newBuilder(URI.create(http.endpointUrl()))
                .header(McpHttpServer.SESSION_HEADER, sid).DELETE().build();
        HttpResponse<String> d = client.send(del, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, d.statusCode());
        // 已删除的会话不能再用
        HttpResponse<String> after = post("{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"tools/list\"}",
                sid, "application/json");
        assertEquals(400, after.statusCode());
        // 删除不存在的会话 → 404
        HttpResponse<String> again = client.send(del, HttpResponse.BodyHandlers.ofString());
        assertEquals(404, again.statusCode());
    }
}
