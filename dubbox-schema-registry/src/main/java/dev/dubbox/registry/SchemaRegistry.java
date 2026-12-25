package dev.dubbox.registry;

import dev.dubbox.agent.DescriptorSchema;
import dev.dubbox.agent.DescriptorSchema.Field;
import dev.dubbox.agent.DescriptorSchema.Message;
import dev.dubbox.agent.DescriptorSchema.Method;
import dev.dubbox.agent.DescriptorSchema.Service;
import dev.dubbox.agent.Json;
import dev.dubbox.codec.SchemaHash;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Schema registry：descriptor set 字节 → schema-hash（spec §3：SHA-256 小写 hex）→ 注册表 JSON。
 *
 * <p>注册表格式（{@code spec/registry.json}）：</p>
 * <pre>{@code
 * { "format_version": 1,
 *   "services": {
 *     "shop.v1.OrderService": {
 *       "schema_hash": "…", "version": "1", "source_file": "orders/v1/orders.proto",
 *       "methods": [{"name":"GetOrder","input":".shop.v1.GetOrderRequest","output":".shop.v1.Order",
 *                    "client_streaming":false,"server_streaming":false}] } } }
 * }</pre>
 *
 * <p>只读写 JDK + {@code dubbox-agent} 的最小 JSON / descriptor 解析器（零第三方依赖）。</p>
 */
public final class SchemaRegistry {

    public static final int FORMAT_VERSION = 1;

    public record MethodSig(String name, String input, String output,
                            boolean clientStreaming, boolean serverStreaming) {}

    public record Entry(String service, String schemaHash, String version, String sourceFile,
                        List<MethodSig> methods) {}

    /** verify 单条结果：status ∈ {ok, unregistered, hash_mismatch, method_drift}。 */
    public record VerifyResult(String service, String status, String registeredHash, String actualHash,
                               List<String> methodDrift) {
        public boolean ok() { return "ok".equals(status); }
    }

    private final Path path;
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>();

    private SchemaRegistry(Path path) { this.path = path; }

    public static SchemaRegistry load(Path path) throws IOException {
        SchemaRegistry r = new SchemaRegistry(path);
        if (Files.exists(path)) {
            Map<String, Object> root = Json.obj(Json.parse(Files.readString(path, StandardCharsets.UTF_8)));
            Object services = root.get("services");
            if (services != null) {
                for (Map.Entry<String, Object> e : Json.obj(services).entrySet()) {
                    Map<String, Object> v = Json.obj(e.getValue());
                    List<MethodSig> ms = new ArrayList<>();
                    for (Object o : Json.arr(v.get("methods"))) {
                        Map<String, Object> m = Json.obj(o);
                        ms.add(new MethodSig(str(m.get("name")), str(m.get("input")), str(m.get("output")),
                                bool(m.get("client_streaming")), bool(m.get("server_streaming"))));
                    }
                    r.entries.put(e.getKey(), new Entry(e.getKey(), str(v.get("schema_hash")),
                            str(v.get("version")), str(v.get("source_file")), List.copyOf(ms)));
                }
            }
        }
        return r;
    }

    public Path path() { return path; }

    public List<Entry> entries() { return List.copyOf(entries.values()); }

    public Entry get(String service) { return entries.get(service); }

    /** 注册 descriptor set 中全部 service（schema-hash = 整个 descriptor set 字节的 SHA-256）。 */
    public List<Entry> registerAll(byte[] descriptorSet, String version) {
        String hash = SchemaHash.of(descriptorSet);
        List<Entry> out = new ArrayList<>();
        for (Service svc : DescriptorSchema.parseAll(descriptorSet)) {
            List<MethodSig> ms = new ArrayList<>();
            for (Method m : svc.methods()) {
                ms.add(new MethodSig(m.name(), m.inputType(), m.outputType(),
                        m.clientStreaming(), m.serverStreaming()));
            }
            Entry e = new Entry(svc.fullName(), hash, version, svc.sourceFile(), List.copyOf(ms));
            entries.put(e.service(), e);
            out.add(e);
        }
        return out;
    }

    public void save() throws IOException {
        Path parent = path.toAbsolutePath().getParent();
        if (parent != null && !Files.isDirectory(parent)) Files.createDirectories(parent);
        Files.writeString(path, Json.pretty(toJson()) + "\n", StandardCharsets.UTF_8);
    }

    /** 校验 descriptor set：每个 service 必须已注册、哈希一致、方法签名一致。 */
    public List<VerifyResult> verify(byte[] descriptorSet) {
        String hash = SchemaHash.of(descriptorSet);
        List<VerifyResult> out = new ArrayList<>();
        for (Service svc : DescriptorSchema.parseAll(descriptorSet)) {
            Entry e = entries.get(svc.fullName());
            if (e == null) {
                out.add(new VerifyResult(svc.fullName(), "unregistered", null, hash, List.of()));
                continue;
            }
            List<MethodSig> actual = new ArrayList<>();
            for (Method m : svc.methods()) {
                actual.add(new MethodSig(m.name(), m.inputType(), m.outputType(),
                        m.clientStreaming(), m.serverStreaming()));
            }
            List<String> drift = methodDrift(e.methods(), actual);
            String status = !e.schemaHash().equals(hash) ? "hash_mismatch"
                    : !drift.isEmpty() ? "method_drift" : "ok";
            out.add(new VerifyResult(svc.fullName(), status, e.schemaHash(), hash, drift));
        }
        return out;
    }

    /** 注释 lint：service / method / 被引用的输入输出 message 的字段注释必填（与 dubbox-agent 口径一致）。 */
    public static List<String> lint(byte[] descriptorSet) {
        List<String> errors = new ArrayList<>();
        for (Service svc : DescriptorSchema.parseAll(descriptorSet)) {
            errors.addAll(lintFromService(svc));
        }
        return errors;
    }

    /**
     * 写方法集合（spec 0.6 §6.1，GA-19）：方法前导注释（SourceCodeInfo leading_comments）中
     * 独立一行 {@code @dubbox: method-kind=write} 声明写方法，缺省 read。
     * 返回 {@code "pkg.Service/Method"} 形式（与 requests 路径去掉前导 / 一致）。
     */
    public static java.util.Set<String> writeMethods(byte[] descriptorSet) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (Service svc : DescriptorSchema.parseAll(descriptorSet)) {
            for (Method m : svc.methods()) {
                if (methodKindWrite(m.comment())) out.add(svc.fullName() + "/" + m.name());
            }
        }
        return out;
    }

    /** 写方法判据：注释某一行 trim 后严格等于 {@code @dubbox: method-kind=write}。 */
    public static boolean methodKindWrite(String comment) {
        if (comment == null) return false;
        for (String line : comment.split("\\R")) {
            if (line.trim().equals("@dubbox: method-kind=write")) return true;
        }
        return false;
    }

    /** 单个 service 的注释 lint（测试与 lint(byte[]) 共用）。 */
    public static List<String> lintFromService(Service svc) {
        List<String> errors = new ArrayList<>();
        if (blank(svc.comment())) errors.add("lint: service " + svc.fullName() + " has no comment");
        List<String> seenMessages = new ArrayList<>();
        for (Method m : svc.methods()) {
            if (blank(m.comment())) errors.add("lint: method " + m.fullName() + " has no comment");
            // 0.6（GA-19）：@dubbox 注解语法门禁——仅允许独立行的 `@dubbox: method-kind=write|read`
            String cm = m.comment();
            if (cm != null) {
                for (String line : cm.split("\\R")) {
                    String t = line.trim();
                    if (t.startsWith("@dubbox") && !t.equals("@dubbox: method-kind=write")
                            && !t.equals("@dubbox: method-kind=read")) {
                        errors.add("lint: method " + m.fullName() + " has malformed @dubbox annotation: " + t);
                    }
                }
            }
            for (String type : List.of(m.inputType(), m.outputType())) {
                String full = stripLeadingDot(type);
                if (seenMessages.contains(full)) continue;
                seenMessages.add(full);
                Message msg;
                try {
                    msg = svc.message(type);
                } catch (IllegalArgumentException e) {
                    continue;
                }
                for (Field f : msg.fields()) {
                    if (blank(f.comment())) {
                        errors.add("lint: field " + msg.fullName() + "." + f.name() + " has no comment");
                    }
                }
            }
        }
        return errors;
    }

    public Map<String, Object> toJson() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("format_version", FORMAT_VERSION);
        Map<String, Object> services = new LinkedHashMap<>();
        for (Entry e : entries.values()) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("schema_hash", e.schemaHash());
            v.put("version", e.version());
            v.put("source_file", e.sourceFile());
            List<Object> ms = new ArrayList<>();
            for (MethodSig m : e.methods()) {
                Map<String, Object> mo = new LinkedHashMap<>();
                mo.put("name", m.name());
                mo.put("input", m.input());
                mo.put("output", m.output());
                mo.put("client_streaming", m.clientStreaming());
                mo.put("server_streaming", m.serverStreaming());
                ms.add(mo);
            }
            v.put("methods", ms);
            services.put(e.service(), v);
        }
        root.put("services", services);
        return root;
    }

    private static List<String> methodDrift(List<MethodSig> registered, List<MethodSig> actual) {
        List<String> drift = new ArrayList<>();
        Map<String, MethodSig> r = new LinkedHashMap<>();
        for (MethodSig m : registered) r.put(m.name(), m);
        Map<String, MethodSig> a = new LinkedHashMap<>();
        for (MethodSig m : actual) a.put(m.name(), m);
        for (String n : r.keySet()) {
            if (!a.containsKey(n)) drift.add("removed:" + n);
        }
        for (String n : a.keySet()) {
            MethodSig am = a.get(n);
            MethodSig rm = r.get(n);
            if (rm == null) {
                drift.add("added:" + n);
            } else if (!rm.equals(am)) {
                drift.add("changed:" + n);
            }
        }
        return drift;
    }

    static String stripLeadingDot(String t) {
        return t != null && t.startsWith(".") ? t.substring(1) : t;
    }

    static boolean blank(String s) { return s == null || s.isBlank(); }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }

    private static boolean bool(Object o) { return o instanceof Boolean b && b; }
}
