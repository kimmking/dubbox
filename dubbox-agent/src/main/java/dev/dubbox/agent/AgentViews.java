package dev.dubbox.agent;

import dev.dubbox.agent.DescriptorSchema.Field;
import dev.dubbox.agent.DescriptorSchema.Message;
import dev.dubbox.agent.DescriptorSchema.Method;
import dev.dubbox.agent.DescriptorSchema.Service;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 从 descriptor 派生 Agent 能力视图（白皮书 6.11「生成」）：
 * <ul>
 *   <li>MCP tools：每个 unary 方法 1 个工具；client/server streaming 方法不暴露（计数，不硬塞进一次 tool_call）；</li>
 *   <li>A2A Agent Card：服务级 name / description / skills / capabilities / security，全部派生自同一份 schema。</li>
 * </ul>
 * 工具/技能描述 100% 来自 proto 注释（SourceCodeInfo）：任一公共方法或字段缺注释即 {@link LintException}
 * 阻断生成——没有第二份需要同步的手写定义，视图与接口定义不漂移。
 */
public final class AgentViews {
    private AgentViews() {}

    /** 与 spec/dubbox-1.md 0.3 同一代协议（Agent Card.protocolVersion，与 E4 实验口径一致）。 */
    public static final String PROTOCOL_VERSION = "0.3.0";
    public static final String GENERATED_RULE =
            "unary methods → 1 tool each; streaming methods are not exposed as tools";

    /** 注释缺失 / 无 unary 方法等构建期 lint 失败。 */
    public static final class LintException extends RuntimeException {
        public LintException(String message) { super(message); }
    }

    public record Tool(String name, String method, String kind, String description,
                       Map<String, Object> inputSchema) {}

    public record Views(Service service, List<Tool> tools, int unaryMethods, int streamingSkipped,
                        boolean hasStreaming) {
        public Tool byName(String name) {
            for (Tool t : tools) if (t.name().equals(name)) return t;
            return null;
        }

        public Tool byMethod(String method) {
            for (Tool t : tools) if (t.method().equals(method)) return t;
            return null;
        }
    }

    // ---- 生成 ----

    public static Views views(Service svc) {
        if (svc.comment().isEmpty()) {
            throw new LintException("lint: service " + svc.fullName() + " has no comment");
        }
        List<Tool> tools = new ArrayList<>();
        int unary = 0, skipped = 0;
        boolean streaming = false;
        for (Method m : svc.methods()) {
            if (m.comment().isEmpty()) {
                throw new LintException("lint: method " + m.fullName() + " has no comment");
            }
            if (!m.unary()) {
                skipped++;
                streaming = true;
                continue;
            }
            unary++;
            tools.add(new Tool(toolName(m.fullName()), "/" + svc.fullName() + "/" + m.name(), methodKind(m),
                    m.comment(), inputSchema(svc, m)));
        }
        if (unary == 0) {
            throw new LintException("lint: service " + svc.fullName() + " has no unary method to expose");
        }
        return new Views(svc, tools, unary, skipped, streaming);
    }

    /**
     * 方法种类（决定是否要求 dubbox-idempotency-key）：
     * {@code MethodOptions.idempotency_level} 显式声明优先（NO_SIDE_EFFECTS → read，IDEMPOTENT → write）；
     * 未声明时按命名约定兜底（Get/List/Query/… → read，其余 → write，安全默认）。
     */
    public static String methodKind(Method m) {
        if (m.idempotencyLevel() == DescriptorSchema.NO_SIDE_EFFECTS) return "read";
        if (m.idempotencyLevel() == DescriptorSchema.IDEMPOTENT) return "write";
        return readVerb(m.name()) ? "read" : "write";
    }

    private static boolean readVerb(String name) {
        for (String p : new String[] {"Get", "List", "Query", "Read", "Find", "Count", "Exists", "Has",
                "Search", "Describe", "Lookup", "Fetch", "Check"}) {
            if (name.startsWith(p)) return true;
        }
        return false;
    }

    private static String toolName(String fullName) {
        StringBuilder b = new StringBuilder(fullName.length());
        for (int i = 0; i < fullName.length(); i++) {
            char c = fullName.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-';
            b.append(ok ? c : '_');
        }
        return b.toString();
    }

    private static Map<String, Object> inputSchema(Service svc, Method m) {
        Message msg = svc.message(m.inputType());
        Map<String, Object> props = new LinkedHashMap<>();
        for (Field f : msg.fields()) {
            if (f.comment().isEmpty()) {
                throw new LintException("lint: field " + msg.fullName() + "." + f.name() + " has no comment");
            }
            props.put(f.jsonName(), propSchema(f));
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        schema.put("additionalProperties", false);
        return schema;
    }

    private static Map<String, Object> propSchema(Field f) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (f.repeated()) {
            out.put("type", "array");
            out.put("items", scalarSchema(f));
        } else {
            out.putAll(scalarSchema(f));
        }
        out.put("description", f.comment());
        return out;
    }

    private static Map<String, Object> scalarSchema(Field f) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", f.jsonType());
        if (f.protoType() == DescriptorSchema.TYPE_ENUM && !f.enumValues().isEmpty()) {
            s.put("enum", new ArrayList<>(f.enumValues()));
        }
        return s;
    }

    // ---- 文档 ----

    /** MCP {@code tools/list} 结果形态（含 x-dubbox-* 扩展字段与生成元数据）。 */
    public static Map<String, Object> mcpToolsDoc(Views v) {
        List<Object> tools = new ArrayList<>();
        for (Tool t : v.tools()) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("name", t.name());
            o.put("x-dubbox-method", t.method());
            o.put("x-dubbox-method-kind", t.kind());
            o.put("description", t.description());
            o.put("inputSchema", t.inputSchema());
            tools.add(o);
        }
        Map<String, Object> gen = new LinkedHashMap<>();
        gen.put("source", v.service().sourceFile());
        gen.put("rule", GENERATED_RULE);
        gen.put("unary_methods", v.unaryMethods());
        gen.put("streaming_methods_skipped", v.streamingSkipped());
        gen.put("handwritten_descriptions", 0);
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("tools", tools);
        doc.put("x-dubbox-generation", gen);
        return doc;
    }

    /** A2A Agent Card（v0.3 结构）：技能逐项来自 unary 方法，鉴权要求来自 mTLS 默认值。 */
    public static Map<String, Object> agentCardDoc(Views v, String url, String version) {
        Service svc = v.service();
        List<Object> skills = new ArrayList<>();
        for (Tool t : v.tools()) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("id", t.name());
            s.put("name", t.method().substring(t.method().lastIndexOf('/') + 1));
            s.put("description", t.description());
            s.put("tags", List.of(svc.fullName()));
            s.put("inputModes", List.of("application/json"));
            s.put("outputModes", List.of("application/json"));
            s.put("inputSchema", t.inputSchema());
            skills.add(s);
        }
        Map<String, Object> caps = new LinkedHashMap<>();
        caps.put("streaming", v.hasStreaming());
        caps.put("pushNotifications", false);
        caps.put("stateTransitionHistory", false);
        Map<String, Object> mTls = new LinkedHashMap<>();
        mTls.put("type", "mutualTLS");
        Map<String, Object> schemes = new LinkedHashMap<>();
        schemes.put("mtls", mTls);
        Map<String, Object> sec = new LinkedHashMap<>();
        sec.put("mtls", List.of());
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("name", svc.fullName());
        card.put("description", svc.comment());
        card.put("version", version);
        card.put("protocolVersion", PROTOCOL_VERSION);
        card.put("url", url);
        // A2aServer 的 /a2a 端点是 JSON-RPC 2.0（A2A v0.3 默认传输）；声成 HTTP+JSON 会让官方 SDK
        // 选不到可用 Transport（No compatible transport found），见 P19-RESULTS §3。
        card.put("preferredTransport", "JSONRPC");
        card.put("capabilities", caps);
        card.put("defaultInputModes", List.of("application/json"));
        card.put("defaultOutputModes", List.of("application/json"));
        card.put("skills", skills);
        card.put("securitySchemes", schemes);
        card.put("security", List.of(sec));
        return card;
    }
}