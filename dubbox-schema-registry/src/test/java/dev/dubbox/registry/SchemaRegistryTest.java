package dev.dubbox.registry;

import dev.dubbox.agent.DescriptorSchema;
import dev.dubbox.agent.DescriptorSchema.Field;
import dev.dubbox.agent.DescriptorSchema.Message;
import dev.dubbox.agent.DescriptorSchema.Method;
import dev.dubbox.agent.DescriptorSchema.Service;
import dev.dubbox.agent.Json;
import dev.dubbox.codec.SchemaHash;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SchemaRegistryTest {

    private static byte[] fixture(String name) throws IOException {
        try (InputStream in = SchemaRegistryTest.class.getResourceAsStream("/" + name)) {
            assertNotNull(in, "fixture " + name);
            return in.readAllBytes();
        }
    }

    @Test
    void registerVerifyAndPersist(@TempDir Path dir) throws Exception {
        byte[] pb = fixture("shop-orders.pb");
        Path regPath = dir.resolve("registry.json");
        SchemaRegistry reg = SchemaRegistry.load(regPath);
        List<SchemaRegistry.Entry> entries = reg.registerAll(pb, "1");
        assertEquals(1, entries.size());
        SchemaRegistry.Entry e = entries.get(0);
        assertEquals("shop.v1.OrderService", e.service());
        assertEquals(SchemaHash.of(pb), e.schemaHash());
        assertEquals(5, e.methods().size());
        assertEquals("orders/v1/orders.proto", e.sourceFile());
        reg.save();

        SchemaRegistry reloaded = SchemaRegistry.load(regPath);
        assertEquals(1, reloaded.entries().size());
        List<SchemaRegistry.VerifyResult> results = reloaded.verify(pb);
        assertEquals(1, results.size());
        assertTrue(results.get(0).ok(), results.get(0).toString());
        assertEquals("ok", results.get(0).status());
    }

    @Test
    void verifyDetectsUnregisteredAndHashMismatch(@TempDir Path dir) throws Exception {
        byte[] shop = fixture("shop-orders.pb");
        byte[] inventory = fixture("inventory.pb");
        Path regPath = dir.resolve("registry.json");
        SchemaRegistry reg = SchemaRegistry.load(regPath);
        reg.registerAll(shop, "1");
        reg.save();

        // 未注册的 service
        List<SchemaRegistry.VerifyResult> unreg = reg.verify(inventory);
        assertEquals("unregistered", unreg.get(0).status());
        assertEquals("inventory.v1.InventoryService", unreg.get(0).service());

        // 同名 service 但 descriptor 字节变了（注释改一个字）→ hash_mismatch
        byte[] mutated = replaceSameLength(shop, "读取一笔订单", "读取一笔订丹");
        List<SchemaRegistry.VerifyResult> mismatch = reg.verify(mutated);
        assertEquals("hash_mismatch", mismatch.get(0).status());
        assertNotEquals(mismatch.get(0).registeredHash(), mismatch.get(0).actualHash());
    }

    @Test
    void verifyDetectsMethodDriftInRegistry(@TempDir Path dir) throws Exception {
        byte[] pb = fixture("shop-orders.pb");
        Path regPath = dir.resolve("registry.json");
        SchemaRegistry reg = SchemaRegistry.load(regPath);
        reg.registerAll(pb, "1");
        reg.save();

        // 手工删掉注册表里一个方法，模拟注册表与 descriptor 的方法签名不一致
        String json = Files.readString(regPath, StandardCharsets.UTF_8);
        Map<String, Object> root = Json.obj(Json.parse(json));
        Map<String, Object> svc = Json.obj(Json.obj(root.get("services")).get("shop.v1.OrderService"));
        List<Object> methods = new ArrayList<>(Json.arr(svc.get("methods")));
        methods.remove(0);
        svc.put("methods", methods);
        Files.writeString(regPath, Json.pretty(root), StandardCharsets.UTF_8);

        SchemaRegistry reloaded = SchemaRegistry.load(regPath);
        SchemaRegistry.VerifyResult r = reloaded.verify(pb).get(0);
        assertEquals("method_drift", r.status());
        assertFalse(r.methodDrift().isEmpty());
        assertTrue(r.methodDrift().stream().anyMatch(s -> s.startsWith("added:")), r.methodDrift().toString());
    }

    @Test
    void lintPassesOnAnnotatedFixtures() throws Exception {
        assertTrue(SchemaRegistry.lint(fixture("shop-orders.pb")).isEmpty());
        assertTrue(SchemaRegistry.lint(fixture("inventory.pb")).isEmpty());
    }

    @Test
    void lintReportsMissingComments() {
        Field f1 = new Field("order_id", "orderId", 1, DescriptorSchema.TYPE_STRING, "", false, List.of(), "订单号");
        Field f2 = new Field("sku", "sku", 2, DescriptorSchema.TYPE_STRING, "", false, List.of(), "");
        Message req = new Message("shop.v1.Req", "Req", List.of(f1, f2), "请求");
        Method m1 = new Method("Get", "shop.v1.Svc.Get", ".shop.v1.Req", ".shop.v1.Req", false, false, 0, "");
        Service svc = new Service("shop.v1.Svc", "Svc", "svc.proto", "", List.of(m1),
                Map.of("shop.v1.Req", req));
        List<String> errors = SchemaRegistry.lintFromService(svc);
        assertTrue(errors.contains("lint: service shop.v1.Svc has no comment"), errors.toString());
        assertTrue(errors.contains("lint: method shop.v1.Svc.Get has no comment"), errors.toString());
        assertTrue(errors.contains("lint: field shop.v1.Req.sku has no comment"), errors.toString());
        assertFalse(errors.stream().anyMatch(e -> e.contains("order_id")), errors.toString());
    }

    @Test
    void compatDetectsBreakingChanges() {
        Service oldSvc = service(
                List.of(method("Get", ".shop.v1.Req", ".shop.v1.Req", false, false, "读"),
                        method("Drop", ".shop.v1.Req", ".shop.v1.Req", false, false, "删")),
                message("shop.v1.Req", "Req",
                        field("order_id", 1, DescriptorSchema.TYPE_STRING, false, "订单号"),
                        field("qty", 2, DescriptorSchema.TYPE_INT32, false, "数量"),
                        field("tags", 3, DescriptorSchema.TYPE_STRING, true, "标签")));
        Service newSvc = service(
                List.of(method("Get", ".shop.v1.Req", ".shop.v1.Req", false, true, "读"),
                        method("Added", ".shop.v1.Req", ".shop.v1.Req", false, false, "新增")),
                message("shop.v1.Req", "Req",
                        field("order_id", 10, DescriptorSchema.TYPE_STRING, false, "订单号"),
                        field("qty", 2, DescriptorSchema.TYPE_INT64, false, "数量"),
                        field("tags", 3, DescriptorSchema.TYPE_STRING, false, "标签"),
                        field("extra", 4, DescriptorSchema.TYPE_STRING, false, "新增")));

        List<Compat.Change> changes = Compat.diff(oldSvc, newSvc);
        List<String> kinds = changes.stream().filter(Compat.Change::breaking).map(Compat.Change::kind).toList();
        assertTrue(kinds.contains("method_removed"), kinds.toString());
        assertTrue(kinds.contains("method_streaming_changed"), kinds.toString());
        assertTrue(kinds.contains("field_number_changed"), kinds.toString());
        assertTrue(kinds.contains("field_type_changed"), kinds.toString());
        assertTrue(kinds.contains("field_repeated_changed"), kinds.toString());
        assertTrue(changes.stream().anyMatch(c -> !c.breaking() && c.kind().equals("method_added")));
        assertTrue(changes.stream().anyMatch(c -> !c.breaking() && c.kind().equals("field_added")));
    }

    @Test
    void compatIdenticalDescriptorIsClean() throws Exception {
        byte[] pb = fixture("shop-orders.pb");
        Service svc = DescriptorSchema.parse(pb, "shop.v1.OrderService");
        assertTrue(Compat.diff(svc, svc).isEmpty());
    }

    @Test
    void cliRegisterVerifyCheckLintAndList(@TempDir Path dir) throws Exception {
        Path regPath = dir.resolve("registry.json");
        byte[] shop = fixture("shop-orders.pb");
        byte[] inventory = fixture("inventory.pb");
        Path shopPath = dir.resolve("shop.pb");
        Path inventoryPath = dir.resolve("inventory.pb");
        Files.write(shopPath, shop);
        Files.write(inventoryPath, inventory);

        assertEquals(0, cli("register", regPath.toString(), shopPath.toString(), "1").code());
        assertEquals(0, cli("register", regPath.toString(), inventoryPath.toString(), "1").code());
        assertEquals(0, cli("verify", regPath.toString(), shopPath.toString()).code());
        assertEquals(0, cli("verify", regPath.toString(), inventoryPath.toString()).code());
        assertEquals(0, cli("check", shopPath.toString(), shopPath.toString()).code());
        assertEquals(0, cli("lint", shopPath.toString()).code());
        String list = cli("list", regPath.toString()).out();
        assertTrue(list.contains("shop.v1.OrderService") && list.contains("inventory.v1.InventoryService"), list);

        // 未注册 descriptor → verify 退出码 1
        Path other = dir.resolve("other.pb");
        Files.write(other, replaceSameLength(shop, "OrderService", "OrderServicf"));
        assertEquals(1, cli("verify", regPath.toString(), other.toString()).code());
        // 用法错误 → 2
        assertEquals(2, cli("verify").code());
    }

    @Test
    void writeMethodAnnotationFromDescriptor() throws Exception {
        // 0.6 GA-19：写方法由 SourceCodeInfo 注释 `@dubbox: method-kind=write` 声明（缺省 read）
        Path pb = Path.of("..", "spec", "conformance", "echo.pb");
        assertTrue(Files.exists(pb), "echo.pb not found at " + pb.toAbsolutePath());
        byte[] echo = Files.readAllBytes(pb);
        assertEquals(java.util.Set.of("dubbox.conformance.v1.Echo/Create",
                        "dubbox.conformance.v1.Echo/IdempotentWrite"),
                SchemaRegistry.writeMethods(echo));
        assertTrue(SchemaRegistry.lint(echo).isEmpty(), "echo.pb lint must be clean: " + SchemaRegistry.lint(echo));
        // 注释语法：仅接受独立行的 write|read
        assertTrue(SchemaRegistry.methodKindWrite("x\n  @dubbox: method-kind=write  \ny"));
        assertFalse(SchemaRegistry.methodKindWrite("@dubbox: method-kind=Write"));
        assertFalse(SchemaRegistry.methodKindWrite("in prose @dubbox: method-kind=write not standalone"));

        // 畸形注解（同长度篡改 write→writX）→ lint 必须报 malformed
        byte[] from = "@dubbox: method-kind=write".getBytes(StandardCharsets.UTF_8);
        byte[] to = "@dubbox: method-kind=writX".getBytes(StandardCharsets.UTF_8);
        assertEquals(from.length, to.length);
        byte[] mutated = echo.clone();
        boolean hit = false;
        outer:
        for (int i = 0; i + from.length <= mutated.length; i++) {
            for (int j = 0; j < from.length; j++) if (mutated[i + j] != from[j]) continue outer;
            System.arraycopy(to, 0, mutated, i, to.length);
            hit = true;
        }
        assertTrue(hit, "annotation bytes not found in echo.pb");
        List<String> errors = SchemaRegistry.lint(mutated);
        assertTrue(errors.stream().anyMatch(s -> s.contains("malformed @dubbox annotation")), errors.toString());
    }

    private record Res(int code, String out, String err) {}

    private static Res cli(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = RegistryCli.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Res(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private static byte[] replaceSameLength(byte[] src, String from, String to) {
        assertEquals(from.length(), to.length());
        byte[] f = from.getBytes(StandardCharsets.UTF_8);
        byte[] t = to.getBytes(StandardCharsets.UTF_8);
        assertEquals(f.length, t.length, "utf-8 length must match");
        byte[] out = src.clone();
        for (int i = 0; i + f.length <= out.length; i++) {
            boolean hit = true;
            for (int j = 0; j < f.length; j++) if (out[i + j] != f[j]) { hit = false; break; }
            if (hit) {
                System.arraycopy(t, 0, out, i, t.length);
                return out;
            }
        }
        throw new AssertionError("pattern not found: " + from);
    }

    private static Method method(String name, String in, String out, boolean cs, boolean ss, String comment) {
        return new Method(name, "shop.v1.Svc." + name, in, out, cs, ss, 0, comment);
    }

    private static Field field(String name, int num, int type, boolean repeated, String comment) {
        return new Field(name, name, num, type, "", repeated, List.of(), comment);
    }

    private static Message message(String fullName, String name, Field... fields) {
        return new Message(fullName, name, List.of(fields), "消息");
    }

    private static Service service(List<Method> methods, Message msg) {
        return new Service("shop.v1.Svc", "Svc", "svc.proto", "服务", methods, Map.of(msg.fullName(), msg));
    }
}
