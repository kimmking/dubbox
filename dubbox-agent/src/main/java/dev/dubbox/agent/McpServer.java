package dev.dubbox.agent;

import dev.dubbox.agent.DescriptorSchema.Field;
import dev.dubbox.agent.DescriptorSchema.Message;
import dev.dubbox.agent.DescriptorSchema.Method;
import dev.dubbox.agent.DescriptorSchema.Service;
import dev.dubbox.codec.Proto;
import dev.dubbox.codec.SchemaHash;
import dev.dubbox.core.CallContext;
import dev.dubbox.core.Client;
import dev.dubbox.core.DubboxException;
import dev.dubbox.transport.HttpClientTransport;
import dev.dubbox.transport.Pem;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP stdio 服务端（JSON-RPC 2.0）：MCP 是适配层，不是第二套协议——
 * 每个 tool call 都被翻译成一次 Dubbox/1 信封调用（dubbox-version/deadline/schema-hash/intent/budget），
 * 预算在数据面执行；错误体原样机器可读地回给模型宿主（code / grpc / retryable / retry_after_ms / fix_hint）。
 *
 * <p>工具定义来自同一份 descriptor（{@link AgentViews}）：零手写描述。写方法（kind=write）的
 * {@code dubbox-idempotency-key} 由宿主侧生成（模型看不到、也不需要提供），保证重试安全。</p>
 *
 * <p>用法：{@code McpServer --addr https://127.0.0.1:9446 [--ca ca.pem --cert client.pem --key client.key]
 * --descriptor descriptor.pb --service shop.v1.OrderService [--schema-hash hex] [--budget token]
 * [--intent id] [--tenant acme] [--deadline-ms 5000]}</p>
 */
public final class McpServer {
    public static final String DEFAULT_PROTOCOL_VERSION = "2025-06-18";
    public static final String SERVER_NAME = "dubbox-mcp";
    public static final String SERVER_VERSION = "0.1.0";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Client kernel;
    private final Service service;
    private final AgentViews.Views views;
    private final Map<String, AgentViews.Tool> toolByName = new LinkedHashMap<>();
    private final Map<String, Method> methodByTool = new LinkedHashMap<>();
    private final String schemaHash;
    private final String budgetToken;
    private final String intent;
    private final String tenant;
    private final long deadlineMs;

    /**
     * @param kernel     Dubbox 客户端（传输已绑定 mTLS）；测试可注入内存实现
     * @param service    descriptor 解析出的服务模型
     * @param schemaHash 服务 descriptor 的 SHA-256 hex（随调用信封发送，服务端校验）
     */
    public McpServer(Client kernel, Service service, String schemaHash, String budgetToken,
                     String intent, String tenant, long deadlineMs) {
        this.kernel = kernel;
        this.service = service;
        this.schemaHash = schemaHash;
        this.budgetToken = budgetToken;
        this.intent = intent;
        this.tenant = tenant;
        this.deadlineMs = deadlineMs;
        this.views = AgentViews.views(service);
        for (AgentViews.Tool t : views.tools()) {
            Method m = null;
            for (Method candidate : service.methods()) {
                if (t.method().equals("/" + service.fullName() + "/" + candidate.name())) {
                    m = candidate;
                    break;
                }
            }
            if (m == null) throw new IllegalStateException("tool without method: " + t.name());
            toolByName.put(t.name(), t);
            methodByTool.put(t.name(), m);
        }
    }

    public AgentViews.Views views() { return views; }

    /** 上层复用（A2A 任务协议等）：按工具名与参数调用，返回 MCP tool result（content + isError）。 */
    public Map<String, Object> callTool(String name, Map<String, Object> args) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", name);
        params.put("arguments", args == null ? Map.of() : args);
        return toolsCall(params);
    }

    // ---- stdio 循环 ----

    public void serve(InputStream in, OutputStream out) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            String resp = handleLine(line);
            if (resp == null) continue;
            out.write((resp + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    /** 处理一行 JSON-RPC；通知（无 id）返回 null。 */
    public String handleLine(String line) {
        if (line == null || line.isBlank()) return null;
        Map<String, Object> req;
        try {
            req = Json.obj(Json.parse(line));
        } catch (RuntimeException e) {
            return errorResponse(null, -32700, "parse error");
        }
        if (!(req.get("method") instanceof String method)) {
            return errorResponse(req.get("id"), -32600, "invalid request: method required");
        }
        boolean notification = !req.containsKey("id");
        Object id = req.get("id");
        Object params = req.get("params");
        switch (method) {
            case "initialize":
                if (notification) return null;
                return resultResponse(id, initialize(params));
            case "ping":
                return notification ? null : resultResponse(id, Map.of());
            case "tools/list":
                return notification ? null : resultResponse(id, toolsList());
            case "tools/call":
                return notification ? null : resultResponse(id, toolsCall(params));
            default:
                if (notification) return null; // 例：notifications/initialized
                return errorResponse(id, -32601, "method not found: " + method);
        }
    }

    // ---- 方法 ----

    private Map<String, Object> initialize(Object params) {
        String version = DEFAULT_PROTOCOL_VERSION;
        if (params instanceof Map<?, ?> p && p.get("protocolVersion") instanceof String s && !s.isEmpty()) {
            version = s;
        }
        Map<String, Object> tools = new LinkedHashMap<>();
        tools.put("listChanged", false);
        Map<String, Object> caps = new LinkedHashMap<>();
        caps.put("tools", tools);
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("name", SERVER_NAME);
        info.put("version", SERVER_VERSION);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("protocolVersion", version);
        res.put("capabilities", caps);
        res.put("serverInfo", info);
        return res;
    }

    private Map<String, Object> toolsList() {
        List<Object> tools = new ArrayList<>();
        for (AgentViews.Tool t : views.tools()) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("name", t.name());
            o.put("description", t.description());
            o.put("inputSchema", t.inputSchema());
            tools.add(o);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("tools", tools);
        return res;
    }

    private Map<String, Object> toolsCall(Object params) {
        if (!(params instanceof Map<?, ?> raw)) return toolError("INVALID_PARAMS", "params must be an object", null);
        Map<String, Object> p = Json.obj(raw);
        if (!(p.get("name") instanceof String name)) return toolError("INVALID_PARAMS", "params.name required", null);
        AgentViews.Tool tool = toolByName.get(name);
        if (tool == null) return toolError("UNKNOWN_TOOL", "no such tool: " + name, null);
        Map<String, Object> args = Map.of();
        Object a = p.get("arguments");
        if (a != null) {
            if (!(a instanceof Map<?, ?>)) return toolError("INVALID_PARAMS", "params.arguments must be an object", null);
            args = Json.obj(a);
        }
        Method m = methodByTool.get(name);
        byte[] body;
        try {
            body = encode(service.message(m.inputType()), args);
        } catch (IllegalArgumentException e) {
            return toolError("INVALID_ARGS", e.getMessage(), null);
        }
        boolean write = !"read".equals(tool.kind());
        CallContext.Builder cb = CallContext.builder(System.currentTimeMillis() + deadlineMs)
                .schemaHash(schemaHash)
                .tenant(tenant)
                .intent(intent)
                .write(write);
        if (budgetToken != null && !budgetToken.isEmpty()) cb.budgetToken(budgetToken);
        if (write) cb.idempotencyKey(newIdempotencyKey()); // 宿主侧生成，不给模型看也不让它挑
        byte[] resp;
        try {
            resp = kernel.call(tool.method().substring(1), cb.build(), body);
        } catch (DubboxException e) {
            return toolErrorFrom(e);
        }
        Map<String, Object> payload;
        try {
            payload = decode(service.message(m.outputType()), resp);
        } catch (RuntimeException e) {
            return toolError("DECODE_ERROR", "response decode failed: " + e.getMessage(), null);
        }
        return toolResult(payload, false);
    }

    // ---- MCP 结果包装 ----

    private static Map<String, Object> toolResult(Object payload, boolean isError) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("type", "text");
        content.put("text", Json.compact(payload));
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("content", List.of(content));
        res.put("isError", isError);
        return res;
    }

    private static Map<String, Object> toolError(String code, String message, Map<String, String> details) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("code", code);
        payload.put("message", message);
        payload.put("retryable", false);
        if (details != null) payload.put("details", details);
        return toolResult(payload, true);
    }

    /** 错误体是给模型看的 API：code / grpc / retryable / retry_after_ms / fix_hint / details 一次给全。 */
    private static Map<String, Object> toolErrorFrom(DubboxException e) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("code", e.code());
        payload.put("grpc", e.grpc());
        payload.put("grpc_code", e.grpcCode());
        payload.put("http_status", e.httpStatus());
        payload.put("retryable", e.retryable());
        payload.put("retry_after_ms", e.retryAfterMs());
        payload.put("fix_hint", e.fixHint());
        if (!e.details().isEmpty()) payload.put("details", new LinkedHashMap<>(e.details()));
        return toolResult(payload, true);
    }

    // ---- JSON 参数 ⇄ proto 消息（仅 unary 的标量/重复标量字段；codec 0.1 只支持 varint 与 bytes） ----

    private byte[] encode(Message msg, Map<String, Object> args) {
        Proto.Writer w = new Proto.Writer();
        for (Field f : msg.fields()) {
            Object v = args.get(f.jsonName());
            if (v == null) v = args.get(f.name()); // 也接受 proto 原名字段
            if (v == null) continue;
            if (f.repeated()) {
                if (!(v instanceof List<?> list)) {
                    throw new IllegalArgumentException("field " + f.jsonName() + " must be an array");
                }
                for (Object e : list) if (e != null) writeField(w, f, e);
            } else {
                writeField(w, f, v);
            }
        }
        return w.toBytes();
    }

    private static void writeField(Proto.Writer w, Field f, Object v) {
        switch (f.protoType()) {
            case DescriptorSchema.TYPE_STRING -> w.string(f.number(), String.valueOf(v));
            case DescriptorSchema.TYPE_BYTES ->
                    w.bytes(f.number(), String.valueOf(v).getBytes(StandardCharsets.UTF_8));
            case DescriptorSchema.TYPE_BOOL -> {
                boolean b = v instanceof Boolean bb ? bb : Boolean.parseBoolean(String.valueOf(v));
                w.varint(f.number(), b ? 1 : 0);
            }
            case DescriptorSchema.TYPE_ENUM -> w.varint(f.number(), enumNumber(f, v));
            case DescriptorSchema.TYPE_DOUBLE, DescriptorSchema.TYPE_FLOAT ->
                    throw new IllegalArgumentException("float arguments are not supported: " + f.jsonName());
            case DescriptorSchema.TYPE_MESSAGE, DescriptorSchema.TYPE_GROUP ->
                    throw new IllegalArgumentException("nested message arguments are not supported: " + f.jsonName());
            default -> w.varint(f.number(), asLong(f, v));
        }
    }

    private static long asLong(Field f, Object v) {
        if (v instanceof Number n) return n.longValue();
        if (v instanceof String s) {
            try {
                return Long.parseLong(s);
            } catch (NumberFormatException ignored) {
                // fallthrough
            }
        }
        throw new IllegalArgumentException("field " + f.jsonName() + " must be an integer");
    }

    private static long enumNumber(Field f, Object v) {
        if (v instanceof Number n) return n.longValue();
        String s = String.valueOf(v);
        int idx = f.enumValues().indexOf(s);
        if (idx >= 0) return idx; // proto3 枚举从 0 起按声明顺序编号（多数场景 == 值号）
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("field " + f.jsonName() + " has no enum value " + s);
        }
    }

    private Map<String, Object> decode(Message msg, byte[] bytes) {
        Map<Integer, List<Object>> parsed = Proto.parse(bytes);
        Map<String, Object> out = new LinkedHashMap<>();
        for (Field f : msg.fields()) {
            List<Object> vals = parsed.get(f.number());
            if (vals == null || vals.isEmpty()) continue;
            if (f.repeated()) {
                List<Object> arr = new ArrayList<>();
                for (Object v : vals) arr.add(decodeValue(f, v));
                out.put(f.jsonName(), arr);
            } else {
                out.put(f.jsonName(), decodeValue(f, vals.get(vals.size() - 1)));
            }
        }
        return out;
    }

    private Object decodeValue(Field f, Object v) {
        if (v instanceof byte[] b) {
            return switch (f.protoType()) {
                case DescriptorSchema.TYPE_STRING, DescriptorSchema.TYPE_BYTES ->
                        new String(b, StandardCharsets.UTF_8);
                case DescriptorSchema.TYPE_MESSAGE -> decode(service.message(f.typeName()), b);
                default -> java.util.Base64.getEncoder().encodeToString(b);
            };
        }
        long n = (Long) v;
        if (f.protoType() == DescriptorSchema.TYPE_BOOL) return n != 0;
        if (f.protoType() == DescriptorSchema.TYPE_ENUM && n >= 0 && n < f.enumValues().size()) {
            return f.enumValues().get((int) n);
        }
        return n;
    }

    // ---- JSON-RPC 响应 ----

    private static String resultResponse(Object id, Object result) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("jsonrpc", "2.0");
        resp.put("id", id);
        resp.put("result", result);
        return Json.compact(resp);
    }

    private static String errorResponse(Object id, int code, String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", code);
        err.put("message", message);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("jsonrpc", "2.0");
        resp.put("id", id);
        resp.put("error", err);
        return Json.compact(resp);
    }

    private static String newIdempotencyKey() {
        byte[] b = new byte[12];
        RANDOM.nextBytes(b);
        return "mcp-" + HexFormat.of().formatHex(b);
    }

    // ---- CLI ----

    public static void main(String[] args) throws Exception {
        String addr = null, ca = null, cert = null, key = null, descriptorPath = null, serviceName = null;
        String schemaHash = null, budget = "", intent = "mcp-session", tenant = "acme";
        long deadlineMs = 5000;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--addr" -> addr = args[++i];
                case "--ca" -> ca = args[++i];
                case "--cert" -> cert = args[++i];
                case "--key" -> key = args[++i];
                case "--descriptor" -> descriptorPath = args[++i];
                case "--service" -> serviceName = args[++i];
                case "--schema-hash" -> schemaHash = args[++i];
                case "--budget" -> budget = args[++i];
                case "--intent" -> intent = args[++i];
                case "--tenant" -> tenant = args[++i];
                case "--deadline-ms" -> deadlineMs = Long.parseLong(args[++i]);
                default -> {
                    System.err.println("unknown option: " + args[i]);
                    System.exit(2);
                }
            }
        }
        if (addr == null || descriptorPath == null || serviceName == null) {
            System.err.println("usage: McpServer --addr https://127.0.0.1:9446 [--ca ca.pem --cert client.pem --key client.key]"
                    + " --descriptor descriptor.pb --service <pkg.Service> [--schema-hash hex] [--budget token]"
                    + " [--intent id] [--tenant acme] [--deadline-ms 5000]");
            System.exit(2);
        }
        byte[] descriptor = Files.readAllBytes(Path.of(descriptorPath));
        Service svc = DescriptorSchema.parse(descriptor, serviceName);
        String hash = schemaHash != null ? schemaHash : SchemaHash.of(descriptor);
        Client kernel = (ca != null || cert != null || key != null)
                ? new HttpClientTransport(addr, Pem.context(cert, key, ca))
                : new HttpClientTransport(addr);
        McpServer server = new McpServer(kernel, svc, hash, budget.isEmpty() ? null : budget, intent, tenant, deadlineMs);
        System.err.println("[mcp] ready tools=" + server.views().tools().size() + " service=" + svc.fullName());
        server.serve(System.in, System.out);
    }
}