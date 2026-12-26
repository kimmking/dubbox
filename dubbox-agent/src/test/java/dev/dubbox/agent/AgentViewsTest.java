package dev.dubbox.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.dubbox.agent.DescriptorSchema.Message;
import dev.dubbox.agent.DescriptorSchema.Service;
import dev.dubbox.codec.Proto;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Agent 视图生成：MCP tools / A2A Card（零手写描述）、与 E4 Go 实验产物逐字段对照、注释 lint。 */
class AgentViewsTest {
    private static final Path E4 = Path.of("..", "experiments", "e4-agent", "results");

    private static byte[] resource(String name) {
        try (InputStream in = AgentViewsTest.class.getResourceAsStream("/" + name)) {
            assertNotNull(in, "missing test resource " + name);
            return in.readAllBytes();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Service orderService() {
        return DescriptorSchema.parse(resource("shop-orders.pb"), "shop.v1.OrderService");
    }

    @Test void generatesOneToolPerUnaryMethodAndSkipsStreaming() {
        AgentViews.Views v = AgentViews.views(orderService());
        assertEquals(3, v.tools().size());
        assertEquals(3, v.unaryMethods());
        assertEquals(2, v.streamingSkipped());
        assertTrue(v.hasStreaming());
        assertEquals(List.of("shop_v1_OrderService_GetOrder", "shop_v1_OrderService_CreateOrder",
                        "shop_v1_OrderService_Fail"),
                v.tools().stream().map(AgentViews.Tool::name).toList());
        assertEquals("/shop.v1.OrderService/GetOrder", v.tools().get(0).method());
        assertEquals("read", v.tools().get(0).kind());
        assertEquals("write", v.tools().get(1).kind());
    }

    @Test void mcpToolsMatchE4Golden() throws Exception {
        Map<String, Object> ours = AgentViews.mcpToolsDoc(AgentViews.views(orderService()));
        Map<String, Object> golden = Json.obj(Json.parse(Files.readString(E4.resolve("mcp-tools.json"), StandardCharsets.UTF_8)));

        List<Object> ourTools = Json.arr(ours.get("tools"));
        List<Object> goldenTools = Json.arr(golden.get("tools"));
        assertEquals(goldenTools.size(), ourTools.size(), "tool count vs E4 golden");

        for (int i = 0; i < goldenTools.size(); i++) {
            Map<String, Object> g = Json.obj(goldenTools.get(i));
            Map<String, Object> o = Json.obj(ourTools.get(i));
            for (String key : List.of("name", "x-dubbox-method", "description", "inputSchema")) {
                assertEquals(Json.canonical(g.get(key)), Json.canonical(o.get(key)),
                        "tool[" + i + "]." + key + " vs E4 golden");
            }
        }
        Map<String, Object> gen = Json.obj(ours.get("x-dubbox-generation"));
        Map<String, Object> goldenGen = Json.obj(golden.get("x-dubbox-generation"));
        assertEquals(goldenGen.get("source"), gen.get("source"));
        assertEquals(goldenGen.get("rule"), gen.get("rule"));
        assertEquals(((Number) goldenGen.get("unary_methods")).intValue(), ((Number) gen.get("unary_methods")).intValue());
        assertEquals(((Number) goldenGen.get("streaming_methods_skipped")).intValue(),
                ((Number) gen.get("streaming_methods_skipped")).intValue());
        assertEquals(0, ((Number) gen.get("handwritten_descriptions")).intValue());
    }

    @Test void agentCardMatchesE4Golden() throws Exception {
        Map<String, Object> ours = AgentViews.agentCardDoc(AgentViews.views(orderService()),
                "https://shop.example.com/dubbox", "0.1.0");
        Map<String, Object> golden = Json.obj(Json.parse(Files.readString(E4.resolve("agent-card.json"), StandardCharsets.UTF_8)));
        assertEquals(Json.canonical(golden), Json.canonical(ours));
    }

    /**
     * 卡片声明的传输必须与 A2aServer 真正提供的端点一致：/a2a 是 JSON-RPC 2.0（A2A v0.3 的默认传输）。
     * 此前声成 HTTP+JSON，官方 @a2a-js/sdk 按卡片选 Transport 时直接 "No compatible transport found"（P19 §3）。
     */
    @Test void agentCardDeclaresJsonRpcTransportMatchingA2aServer() {
        Map<String, Object> card = AgentViews.agentCardDoc(AgentViews.views(orderService()),
                "https://shop.example.com/dubbox", "0.1.0");
        assertEquals("JSONRPC", card.get("preferredTransport"));
        assertEquals("0.3.0", card.get("protocolVersion"));
    }

    @Test void enumAndRepeatedFieldsBecomeJsonSchema() {
        Service inv = DescriptorSchema.parse(resource("inventory.pb"), "inventory.v1.InventoryService");
        AgentViews.Views v = AgentViews.views(inv);
        AgentViews.Tool q = v.byName("inventory_v1_InventoryService_QueryStocks");
        assertNotNull(q);
        Map<String, Object> props = Json.obj(Json.obj(q.inputSchema()).get("properties"));
        Map<String, Object> skus = Json.obj(props.get("skus"));
        assertEquals("array", skus.get("type"));
        assertEquals("string", Json.obj(skus.get("items")).get("type"));
        assertEquals("要查询的 SKU 列表。", skus.get("description"));
        Map<String, Object> level = Json.obj(props.get("level"));
        assertEquals("string", level.get("type"));
        assertEquals("[\"LEVEL_SUMMARY\",\"LEVEL_DETAIL\"]", Json.compact(level.get("enum")));
    }

    // ---- 注释 lint（手写最小 descriptor：不依赖 protoc） ----

    @Test void lintPassesWhenAllCommentsPresent() {
        Service s = DescriptorSchema.parse(minimalSet(true, true, true), "p.v1.Svc");
        AgentViews.Views v = AgentViews.views(s);
        assertEquals(1, v.tools().size());
        assertEquals("svc comment", s.comment());
        assertEquals("method comment", v.tools().get(0).description());
        Map<String, Object> props = Json.obj(Json.obj(v.tools().get(0).inputSchema()).get("properties"));
        assertEquals("field comment", Json.obj(props.get("id")).get("description"));
    }

    @Test void lintRejectsMissingServiceComment() {
        Service s = DescriptorSchema.parse(minimalSet(false, true, true), "p.v1.Svc");
        AgentViews.LintException e = assertThrows(AgentViews.LintException.class, () -> AgentViews.views(s));
        assertTrue(e.getMessage().contains("service p.v1.Svc"), e.getMessage());
    }

    @Test void lintRejectsMissingMethodComment() {
        Service s = DescriptorSchema.parse(minimalSet(true, false, true), "p.v1.Svc");
        AgentViews.LintException e = assertThrows(AgentViews.LintException.class, () -> AgentViews.views(s));
        assertTrue(e.getMessage().contains("method p.v1.Svc.Do"), e.getMessage());
    }

    @Test void lintRejectsMissingFieldComment() {
        Service s = DescriptorSchema.parse(minimalSet(true, true, false), "p.v1.Svc");
        AgentViews.LintException e = assertThrows(AgentViews.LintException.class, () -> AgentViews.views(s));
        assertTrue(e.getMessage().contains("field p.v1.Req.id"), e.getMessage());
    }

    /** 手工构造最小 FileDescriptorSet：p.v1.Svc.Do(Req) → Req{string id = 1}，注释可选。 */
    static byte[] minimalSet(boolean svcComment, boolean methodComment, boolean fieldComment) {
        byte[] field = new Proto.Writer()
                .string(1, "id")
                .varint(3, 1)
                .varint(5, DescriptorSchema.TYPE_STRING)
                .string(10, "id")
                .toBytes();
        byte[] message = new Proto.Writer().string(1, "Req").bytes(2, field).toBytes();
        byte[] method = new Proto.Writer()
                .string(1, "Do").string(2, ".p.v1.Req").string(3, ".p.v1.Req").toBytes();
        byte[] service = new Proto.Writer().string(1, "Svc").bytes(2, method).toBytes();

        Proto.Writer locations = new Proto.Writer();
        if (svcComment) locations.bytes(1, location(new int[] {6, 0}, "svc comment"));
        if (methodComment) locations.bytes(1, location(new int[] {6, 0, 2, 0}, "method comment"));
        if (fieldComment) locations.bytes(1, location(new int[] {4, 0, 2, 0}, "field comment"));

        byte[] file = new Proto.Writer()
                .string(1, "p/v1/p.proto")
                .string(2, "p.v1")
                .bytes(4, message)
                .bytes(6, service)
                .bytes(9, locations.toBytes())
                .toBytes();
        return new Proto.Writer().bytes(1, file).toBytes();
    }

    private static byte[] location(int[] path, String comment) {
        return new Proto.Writer().bytes(1, packed(path)).string(3, comment).toBytes();
    }

    private static byte[] packed(int[] values) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (int v : values) {
            int x = v;
            while ((x & ~0x7F) != 0) {
                out.write((x & 0x7F) | 0x80);
                x >>>= 7;
            }
            out.write(x);
        }
        return out.toByteArray();
    }
}