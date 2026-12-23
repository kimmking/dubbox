package dev.dubbox.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.dubbox.agent.DescriptorSchema.Service;
import dev.dubbox.codec.Proto;
import dev.dubbox.codec.SchemaHash;
import dev.dubbox.core.DubboxException;
import dev.dubbox.transport.H2Server;
import dev.dubbox.transport.HttpClientTransport;
import dev.dubbox.transport.Pem;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A2A 任务协议端到端：Agent Card well-known + JSON-RPC（message/send、message/stream、tasks/get、tasks/cancel）
 * → McpServer.callTool → Dubbox/1 信封调用 → 真实 H2Server（mTLS）。
 */
class A2aServerTest {
    private static final String CERTS = "../dubbox-transport-http/certs/";
    private static H2Server kernelServer;
    private static Thread serverThread;
    private static A2aServer a2a;
    private static HttpClient client;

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
        kernelServer.register("shop.v1.OrderService/Fail", (ctx, body) -> {
            throw DubboxException.of("DUBBOX_BUDGET_EXHAUSTED", "resource_exhausted", 8, 429, false, 1000,
                    "Do not retry this call; request a new budget token from the control plane.",
                    Map.of("scope", "calls", "limit", "3", "retry_after_ms", "1000"));
        });
        serverThread = new Thread(() -> {
            try { kernelServer.start(); } catch (Exception ignored) { /* 测试收尾 */ }
        });
        serverThread.start();
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (Socket probe = new Socket("127.0.0.1", port)) { break; }
            catch (Exception e) { Thread.sleep(50); }
        }
        McpServer mcp = new McpServer(new HttpClientTransport("https://127.0.0.1:" + port, clientCtx), service, hash,
                null, "task-a2a", "acme", 5000);
        a2a = new A2aServer(mcp, service, "https://agent.example.com/a2a", "0.1.0", "/a2a");
        a2a.start("127.0.0.1", 0);
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    }

    @AfterAll static void stop() {
        if (a2a != null) a2a.stop();
        if (kernelServer != null) kernelServer.stop();
        if (serverThread != null) serverThread.interrupt();
    }

    private static byte[] order(String id, String sku, int qty, String status) {
        return new Proto.Writer().string(1, id).string(2, sku).varint(3, qty).string(4, status).toBytes();
    }

    private static HttpResponse<String> post(String json) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(a2a.endpointUrl()))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static Map<String, Object> rpc(String method, Object params) throws Exception {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("jsonrpc", "2.0");
        req.put("id", 1);
        req.put("method", method);
        if (params != null) req.put("params", params);
        HttpResponse<String> r = post(Json.compact(req));
        assertEquals(200, r.statusCode(), r.body());
        return Json.obj(Json.parse(r.body()));
    }

    private static Map<String, Object> messageSend(String skill, Map<String, Object> args, boolean asText) throws Exception {
        Map<String, Object> skillDoc = new LinkedHashMap<>();
        skillDoc.put("skill", skill);
        skillDoc.put("arguments", args);
        Map<String, Object> part = new LinkedHashMap<>();
        if (asText) {
            part.put("kind", "text");
            part.put("text", Json.compact(skillDoc));
        } else {
            part.put("kind", "data");
            part.put("data", skillDoc);
        }
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("kind", "message");
        msg.put("role", "user");
        msg.put("messageId", "msg-user-1");
        msg.put("parts", List.of(part));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("message", msg);
        Map<String, Object> resp = rpc("message/send", params);
        assertNotNull(resp.get("result"), "unexpected error: " + resp.get("error") + " body=" + resp);
        return Json.obj(resp.get("result"));
    }

    @Test void agentCardServedAtWellKnown() throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(a2a.cardUrl())).GET().build();
        HttpResponse<String> r = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        Map<String, Object> card = Json.obj(Json.parse(r.body()));
        assertEquals("shop.v1.OrderService", card.get("name"));
        assertEquals("0.3.0", card.get("protocolVersion"));
        assertEquals(3, Json.arr(card.get("skills")).size());
    }

    @Test void messageSendDataPartCompletesTaskWithArtifact() throws Exception {
        Map<String, Object> task = messageSend("shop_v1_OrderService_GetOrder", Map.of("orderId", "ord-1"), false);
        assertEquals("completed", Json.obj(task.get("status")).get("state"));
        assertEquals("task", task.get("kind"));
        assertNotNull(task.get("contextId"));
        List<Object> artifacts = Json.arr(task.get("artifacts"));
        assertEquals(1, artifacts.size());
        String text = (String) Json.obj(Json.arr(Json.obj(artifacts.get(0)).get("parts")).get(0)).get("text");
        assertTrue(text.contains("PAID"), text);
        assertEquals(2, Json.arr(task.get("history")).size());

        // tasks/get 返回同一任务
        Map<String, Object> got = rpc("tasks/get", Map.of("id", task.get("id")));
        Map<String, Object> gtask = Json.obj(got.get("result"));
        assertEquals(task.get("id"), gtask.get("id"));
        assertEquals("completed", Json.obj(gtask.get("status")).get("state"));
    }

    @Test void messageSendTextPartInvokesWriteMethod() throws Exception {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("orderId", "ord-2");
        args.put("sku", "SKU-2");
        args.put("qty", 1);
        Map<String, Object> task = messageSend("shop_v1_OrderService_CreateOrder", args, true);
        assertEquals("completed", Json.obj(task.get("status")).get("state"), task.toString());
        List<Object> artifacts = Json.arr(task.get("artifacts"));
        String text = (String) Json.obj(Json.arr(Json.obj(artifacts.get(0)).get("parts")).get(0)).get("text");
        assertTrue(text.contains("CREATED"), text);
    }

    @Test void failedCallEndsTaskFailedWithErrorBody() throws Exception {
        Map<String, Object> task = messageSend("shop_v1_OrderService_Fail", Map.of(), false);
        Map<String, Object> status = Json.obj(task.get("status"));
        assertEquals("failed", status.get("state"));
        String text = (String) Json.obj(Json.arr(Json.obj(status.get("message")).get("parts")).get(0)).get("text");
        assertTrue(text.contains("DUBBOX_BUDGET_EXHAUSTED"), text);
        assertTrue(text.contains("fix_hint"), text);
        assertTrue(Json.arr(task.get("artifacts")).isEmpty());
    }

    @Test void unknownSkillFailsTaskUnknownTool() throws Exception {
        Map<String, Object> task = messageSend("shop_v1_OrderService_NoSuch", Map.of(), false);
        Map<String, Object> status = Json.obj(task.get("status"));
        assertEquals("failed", status.get("state"));
        String text = (String) Json.obj(Json.arr(Json.obj(status.get("message")).get("parts")).get(0)).get("text");
        assertTrue(text.contains("UNKNOWN_TOOL"), text);
    }

    @Test void invalidMessageIsJsonRpcError() throws Exception {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("kind", "message");
        msg.put("role", "user");
        msg.put("messageId", "m-1");
        msg.put("parts", List.of(Map.of("kind", "text", "text", "not json")));
        Map<String, Object> resp = rpc("message/send", Map.of("message", msg));
        Map<String, Object> err = Json.obj(resp.get("error"));
        assertEquals(-32602, ((Number) err.get("code")).intValue());
    }

    @Test void tasksGetAndCancelErrors() throws Exception {
        Map<String, Object> unknown = rpc("tasks/get", Map.of("id", "task-does-not-exist"));
        assertEquals(-32001, ((Number) Json.obj(unknown.get("error")).get("code")).intValue());

        Map<String, Object> task = messageSend("shop_v1_OrderService_GetOrder", Map.of("orderId", "ord-1"), false);
        Map<String, Object> cancel = rpc("tasks/cancel", Map.of("id", task.get("id")));
        assertEquals(-32002, ((Number) Json.obj(cancel.get("error")).get("code")).intValue());
    }

    @Test void messageStreamReturnsSseLifecycleEvents() throws Exception {
        Map<String, Object> skillDoc = new LinkedHashMap<>();
        skillDoc.put("skill", "shop_v1_OrderService_GetOrder");
        skillDoc.put("arguments", Map.of("orderId", "ord-1"));
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("kind", "message");
        msg.put("role", "user");
        msg.put("messageId", "msg-stream-1");
        msg.put("parts", List.of(Map.of("kind", "data", "data", skillDoc)));
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("jsonrpc", "2.0");
        req.put("id", 9);
        req.put("method", "message/stream");
        req.put("params", Map.of("message", msg));
        HttpResponse<String> r = post(Json.compact(req));
        assertEquals(200, r.statusCode(), r.body());
        String ct = r.headers().firstValue("Content-Type").orElse("");
        assertTrue(ct.startsWith("text/event-stream"), ct);
        List<Map<String, Object>> events = new ArrayList<>();
        for (String line : r.body().split("\n")) {
            if (line.startsWith("data: ")) {
                Map<String, Object> resp = Json.obj(Json.parse(line.substring(6)));
                events.add(Json.obj(resp.get("result")));
            }
        }
        assertEquals(3, events.size(), events.toString());
        assertEquals("status-update", events.get(0).get("kind"));
        assertEquals("working", Json.obj(events.get(0).get("status")).get("state"));
        assertEquals(false, events.get(0).get("final"));
        assertEquals("artifact-update", events.get(1).get("kind"));
        assertEquals("status-update", events.get(2).get("kind"));
        assertEquals("completed", Json.obj(events.get(2).get("status")).get("state"));
        assertEquals(true, events.get(2).get("final"));
    }
}
