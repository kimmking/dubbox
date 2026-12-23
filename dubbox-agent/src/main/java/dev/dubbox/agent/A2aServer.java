package dev.dubbox.agent;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.dubbox.agent.DescriptorSchema.Service;
import dev.dubbox.codec.SchemaHash;
import dev.dubbox.core.Client;
import dev.dubbox.transport.HttpClientTransport;
import dev.dubbox.transport.Pem;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A2A 任务协议（Agent2Agent v0.3 JSON-RPC over HTTP）：Agent Card 之外的执行面。
 *
 * <p>端点：</p>
 * <ul>
 *   <li>{@code GET /.well-known/agent-card.json}：{@link AgentViews#agentCardDoc} 生成的 Agent Card。</li>
 *   <li>{@code POST <path>}（默认 {@code /a2a}）：JSON-RPC 2.0，方法：
 *     <ul>
 *       <li>{@code message/send}：message.parts 的 {@code data}（或 JSON 文本）给
 *           {@code {"skill":"<tool 名>","arguments":{…}}} → 映射一次 Dubbox/1 信封调用（复用
 *           {@link McpServer#callTool}）→ 返回 Task（completed 带 artifact / failed 带错误体）。</li>
 *       <li>{@code message/stream}：SSE 返回 {@code status-update(working)} →（成功时）
 *           {@code artifact-update} → {@code status-update(final=true)}。</li>
 *       <li>{@code tasks/get}：按 task id 查询 Task（不存在 → JSON-RPC error -32001）。</li>
 *       <li>{@code tasks/cancel}：终止未完成任务；已完成/失败/已取消 → error -32002。</li>
 *     </ul>
 *   </li>
 * </ul>
 *
 * <p>零第三方依赖（JDK HttpServer）；任务状态在内存（单进程原型；持久化与多副本留给控制面）。</p>
 */
public final class A2aServer {

    public static final String DEFAULT_PATH = "/a2a";
    public static final String CARD_PATH = "/.well-known/agent-card.json";
    public static final String PROTOCOL_VERSION = "0.3.0";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final McpServer mcp;
    private final Service service;
    private final String cardUrl;
    private final String version;
    private final String path;
    private final Map<String, Task> tasks = new ConcurrentHashMap<>();
    private HttpServer server;
    private ExecutorService pool;

    /** 任务（A2A Task）：id / contextId / skill / state / 状态消息 / artifacts / history。 */
    public static final class Task {
        final String id;
        final String contextId;
        final String skill;
        volatile String state;
        volatile Map<String, Object> statusMessage;
        final List<Map<String, Object>> artifacts = new ArrayList<>();
        final List<Map<String, Object>> history = new ArrayList<>();
        final String createdAt;
        volatile String updatedAt;

        Task(String id, String contextId, String skill, String state, String createdAt) {
            this.id = id;
            this.contextId = contextId;
            this.skill = skill;
            this.state = state;
            this.createdAt = createdAt;
            this.updatedAt = createdAt;
        }

        synchronized Map<String, Object> toMap() {
            Map<String, Object> status = new LinkedHashMap<>();
            status.put("state", state);
            status.put("timestamp", updatedAt);
            if (statusMessage != null) status.put("message", statusMessage);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("contextId", contextId);
            m.put("kind", "task");
            m.put("status", status);
            m.put("artifacts", new ArrayList<>(artifacts));
            m.put("history", new ArrayList<>(history));
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("skill", skill);
            meta.put("x-dubbox-task-created-at", createdAt);
            m.put("metadata", meta);
            return m;
        }
    }

    public A2aServer(McpServer mcp, Service service, String cardUrl, String version, String path) {
        this.mcp = mcp;
        this.service = service;
        this.cardUrl = cardUrl;
        this.version = version;
        this.path = path == null || path.isEmpty() ? DEFAULT_PATH : (path.startsWith("/") ? path : "/" + path);
    }

    public void start(String host, int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(host, port), 0);
        pool = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "dubbox-a2a-http");
            t.setDaemon(true);
            return t;
        });
        server.setExecutor(pool);
        server.createContext("/", this::handle);
        server.start();
    }

    public void stop() {
        if (server != null) server.stop(0);
        if (pool != null) pool.shutdownNow();
    }

    public int port() { return server == null ? 0 : server.getAddress().getPort(); }

    public String endpointUrl() { return "http://127.0.0.1:" + port() + path; }

    public String cardUrl() { return "http://127.0.0.1:" + port() + CARD_PATH; }

    public List<Task> tasks() { return List.copyOf(tasks.values()); }

    // ---- HTTP ----

    private void handle(HttpExchange ex) throws IOException {
        try {
            String p = ex.getRequestURI().getPath();
            if (CARD_PATH.equals(p)) {
                if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                    ex.getResponseHeaders().set("Allow", "GET");
                    sendJson(ex, 405, "{\"error\":\"method not allowed\"}");
                    return;
                }
                sendJson(ex, 200, Json.pretty(AgentViews.agentCardDoc(mcp.views(), cardUrl, version)));
                return;
            }
            if (!path.equals(p)) {
                sendJson(ex, 404, "{\"error\":\"not found\"}");
                return;
            }
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", "POST");
                sendJson(ex, 405, "{\"error\":\"method not allowed\"}");
                return;
            }
            handleRpc(ex);
        } catch (RuntimeException e) {
            sendJson(ex, 500, errorBody(null, -32603, "internal error: " + e.getMessage()));
        } finally {
            ex.close();
        }
    }

    private void handleRpc(HttpExchange ex) throws IOException {
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Object parsed;
        try {
            parsed = Json.parse(body);
        } catch (RuntimeException e) {
            sendJson(ex, 400, errorBody(null, -32700, "parse error"));
            return;
        }
        if (!(parsed instanceof Map<?, ?> raw)) {
            sendJson(ex, 400, errorBody(null, -32600, "invalid request: single JSON-RPC object required"));
            return;
        }
        Map<String, Object> req = Json.obj(raw);
        if (!(req.get("method") instanceof String method)) {
            sendJson(ex, 400, errorBody(req.get("id"), -32600, "invalid request: method required"));
            return;
        }
        Object id = req.get("id");
        Object params = req.get("params");
        if (!req.containsKey("id")) {
            ex.sendResponseHeaders(202, -1);
            return;
        }
        switch (method) {
            case "message/send" -> {
                Parsed p = parseMessage(params);
                if (p.error != null) {
                    sendJson(ex, 200, errorBody(id, -32602, p.error));
                } else {
                    Task task = p.taskId != null && tasks.containsKey(p.taskId)
                            ? tasks.get(p.taskId)
                            : newTask(p.taskId, p.contextId, p.skill);
                    execute(task, p.userMessage, p.arguments);
                    sendJson(ex, 200, Json.compact(rpcResult(id, task.toMap())));
                }
            }
            case "message/stream" -> sendSse(ex, id, streamMessage(params));
            case "tasks/get" -> sendJson(ex, 200, tasksGet(id, params));
            case "tasks/cancel" -> sendJson(ex, 200, tasksCancel(id, params));
            default -> sendJson(ex, 200, errorBody(id, -32601, "method not found: " + method));
        }
    }

    // ---- JSON-RPC 方法 ----

    private List<Map<String, Object>> streamMessage(Object params) {
        Parsed p = parseMessage(params);
        if (p.error != null) return List.of(rpcError(p.errorId, -32602, p.error));
        Task task = newTask(p.taskId, p.contextId, p.skill);
        List<Map<String, Object>> events = new ArrayList<>();
        // 1) working
        Map<String, Object> working = new LinkedHashMap<>();
        working.put("taskId", task.id);
        working.put("contextId", task.contextId);
        working.put("kind", "status-update");
        working.put("status", Map.of("state", "working", "timestamp", now()));
        working.put("final", false);
        events.add(working);
        // 2) 执行
        execute(task, p.userMessage, p.arguments);
        // 3) artifact-update（成功时）
        for (Map<String, Object> artifact : task.artifacts) {
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("taskId", task.id);
            ev.put("contextId", task.contextId);
            ev.put("kind", "artifact-update");
            ev.put("artifact", artifact);
            ev.put("append", false);
            ev.put("lastChunk", true);
            events.add(ev);
        }
        // 4) 终态
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("state", task.state);
        status.put("timestamp", task.updatedAt);
        if (task.statusMessage != null) status.put("message", task.statusMessage);
        Map<String, Object> fin = new LinkedHashMap<>();
        fin.put("taskId", task.id);
        fin.put("contextId", task.contextId);
        fin.put("kind", "status-update");
        fin.put("status", status);
        fin.put("final", true);
        events.add(fin);
        return events;
    }

    private String tasksGet(Object id, Object params) {
        if (!(params instanceof Map<?, ?> p) || !(p.get("id") instanceof String taskId)) {
            return errorBody(id, -32602, "params.id required");
        }
        Task t = tasks.get(taskId);
        if (t == null) return errorBody(id, -32001, "task not found: " + taskId);
        return Json.compact(rpcResult(id, t.toMap()));
    }

    private String tasksCancel(Object id, Object params) {
        if (!(params instanceof Map<?, ?> p) || !(p.get("id") instanceof String taskId)) {
            return errorBody(id, -32602, "params.id required");
        }
        Task t = tasks.get(taskId);
        if (t == null) return errorBody(id, -32001, "task not found: " + taskId);
        synchronized (t) {
            if (!"submitted".equals(t.state) && !"working".equals(t.state) && !"input-required".equals(t.state)) {
                return errorBody(id, -32002, "task cannot be canceled in state " + t.state);
            }
            t.state = "canceled";
            t.updatedAt = now();
            return Json.compact(rpcResult(id, t.toMap()));
        }
    }

    // ---- 消息解析与任务执行 ----

    private static final class Parsed {
        String error;
        Object errorId;
        String taskId;
        String contextId;
        String skill;
        Map<String, Object> arguments = Map.of();
        Map<String, Object> userMessage;
    }

    @SuppressWarnings("unchecked")
    private Parsed parseMessage(Object params) {
        Parsed out = new Parsed();
        if (!(params instanceof Map<?, ?> raw)) {
            out.error = "params must be an object";
            return out;
        }
        Map<String, Object> p = Json.obj(raw);
        if (!(p.get("message") instanceof Map<?, ?> mraw)) {
            out.error = "params.message must be an object";
            return out;
        }
        Map<String, Object> msg = Json.obj(mraw);
        out.userMessage = msg;
        if (msg.get("taskId") instanceof String s && !s.isEmpty()) out.taskId = s;
        if (msg.get("contextId") instanceof String s && !s.isEmpty()) out.contextId = s;
        if (!(msg.get("parts") instanceof List<?> parts) || parts.isEmpty()) {
            out.error = "params.message.parts must be a non-empty array";
            return out;
        }
        Object dataPart = null;
        String textPart = null;
        for (Object o : parts) {
            if (!(o instanceof Map<?, ?> part)) continue;
            Map<String, Object> pm = Json.obj(part);
            String kind = pm.get("kind") instanceof String k ? k : "";
            if ("data".equals(kind) && dataPart == null && pm.get("data") != null) dataPart = pm.get("data");
            if (("text".equals(kind) || kind.isEmpty()) && textPart == null && pm.get("text") instanceof String t) {
                textPart = t;
            }
        }
        Object skillSource = dataPart;
        if (skillSource == null && textPart != null) {
            try {
                skillSource = Json.parse(textPart);
            } catch (RuntimeException e) {
                out.error = "message text must be JSON {\"skill\":...,\"arguments\":{...}}";
                return out;
            }
        }
        if (!(skillSource instanceof Map<?, ?> sraw)) {
            out.error = "message must carry {\"skill\":\"<tool>\",\"arguments\":{...}} in a data part or JSON text part";
            return out;
        }
        Map<String, Object> sm = Json.obj(sraw);
        Object skill = sm.get("skill") != null ? sm.get("skill") : sm.get("tool");
        if (!(skill instanceof String s) || s.isEmpty()) {
            out.error = "message must carry skill (tool name)";
            return out;
        }
        out.skill = s;
        Object args = sm.get("arguments");
        if (args instanceof Map<?, ?> araw) {
            out.arguments = Json.obj(araw);
        } else if (args != null) {
            out.error = "arguments must be an object";
            return out;
        }
        return out;
    }

    private Task newTask(String requestedId, String requestedContext, String skill) {
        String id = requestedId != null && !requestedId.isEmpty() ? requestedId : "task-" + hex(8);
        String ctx = requestedContext != null && !requestedContext.isEmpty() ? requestedContext : "ctx-" + hex(8);
        String now = now();
        Task t = new Task(id, ctx, skill, "submitted", now);
        tasks.put(id, t);
        return t;
    }

    @SuppressWarnings("unchecked")
    private void execute(Task task, Map<String, Object> userMessage, Map<String, Object> arguments) {
        synchronized (task) {
            task.history.add(new LinkedHashMap<>(userMessage));
            task.state = "working";
            task.updatedAt = now();
            Map<String, Object> toolResult = mcp.callTool(task.skill, arguments);
            boolean isError = Boolean.TRUE.equals(toolResult.get("isError"));
            String text = "";
            Object content = toolResult.get("content");
            if (content instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> c) {
                Object t = Json.obj(c).get("text");
                if (t != null) text = String.valueOf(t);
            }
            String messageId = "msg-" + hex(8);
            Map<String, Object> agentMsg = new LinkedHashMap<>();
            agentMsg.put("kind", "message");
            agentMsg.put("role", "agent");
            agentMsg.put("messageId", messageId);
            agentMsg.put("taskId", task.id);
            agentMsg.put("contextId", task.contextId);
            agentMsg.put("parts", List.of(Map.of("kind", "text", "text", text)));
            task.history.add(agentMsg);
            if (isError) {
                task.state = "failed";
                task.statusMessage = agentMsg;
            } else {
                Map<String, Object> artifact = new LinkedHashMap<>();
                artifact.put("artifactId", "art-" + hex(8));
                artifact.put("name", "result");
                artifact.put("parts", List.of(Map.of("kind", "text", "text", text)));
                task.artifacts.add(artifact);
                task.state = "completed";
                task.statusMessage = agentMsg;
            }
            task.updatedAt = now();
        }
    }

    // ---- 响应包装 ----

    private static Map<String, Object> rpcResult(Object id, Object result) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("jsonrpc", "2.0");
        root.put("id", id);
        root.put("result", result);
        return root;
    }

    private static Map<String, Object> rpcError(Object id, int code, String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", code);
        err.put("message", message);
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("jsonrpc", "2.0");
        root.put("id", id);
        root.put("error", err);
        return root;
    }

    private static String errorBody(Object id, int code, String message) {
        return Json.compact(rpcError(id, code, message));
    }

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void sendSse(HttpExchange ex, Object id, List<Map<String, Object>> events) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> ev : events) {
            if (ev.containsKey("error")) {
                sb.append("event: error\ndata: ").append(Json.compact(ev)).append("\n\n");
            } else {
                Map<String, Object> resp = rpcResult(id, ev);
                sb.append("event: message\ndata: ").append(Json.compact(resp)).append("\n\n");
            }
        }
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String now() { return Instant.now().toString(); }

    private static String hex(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    // ---- CLI ----

    public static void main(String[] args) throws Exception {
        String addr = null, ca = null, cert = null, key = null, descriptorPath = null, serviceName = null;
        String schemaHash = null, budget = "", intent = "a2a-task", tenant = "acme";
        String listen = "127.0.0.1:9448", path = DEFAULT_PATH, cardUrl = null, version = "0.1.0";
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
                case "--listen" -> listen = args[++i];
                case "--path" -> path = args[++i];
                case "--card-url" -> cardUrl = args[++i];
                case "--version" -> version = args[++i];
                default -> {
                    System.err.println("unknown option: " + args[i]);
                    System.exit(2);
                }
            }
        }
        if (addr == null || descriptorPath == null || serviceName == null) {
            System.err.println("usage: A2aServer --addr https://127.0.0.1:9446 [--ca ca.pem --cert client.pem --key client.key]"
                    + " --descriptor descriptor.pb --service <pkg.Service> [--listen 127.0.0.1:9448] [--path /a2a]"
                    + " [--card-url https://host/agent] [--version 0.1.0] [--schema-hash hex] [--budget token]"
                    + " [--intent id] [--tenant acme] [--deadline-ms 5000]");
            System.exit(2);
        }
        int colon = listen.lastIndexOf(':');
        String host = colon < 0 ? listen : listen.substring(0, colon);
        int port = colon < 0 ? Integer.parseInt(listen) : Integer.parseInt(listen.substring(colon + 1));
        byte[] descriptor = Files.readAllBytes(Path.of(descriptorPath));
        Service svc = DescriptorSchema.parse(descriptor, serviceName);
        String hash = schemaHash != null ? schemaHash : SchemaHash.of(descriptor);
        Client kernel = (ca != null || cert != null || key != null)
                ? new HttpClientTransport(addr, Pem.context(cert, key, ca))
                : new HttpClientTransport(addr);
        McpServer mcp = new McpServer(kernel, svc, hash, budget.isEmpty() ? null : budget, intent, tenant, deadlineMs);
        A2aServer a2a = new A2aServer(mcp, svc, cardUrl == null ? "https://localhost" + path : cardUrl, version, path);
        a2a.start(host, port);
        System.err.println("[a2a] ready url=" + a2a.endpointUrl() + " card=" + a2a.cardUrl()
                + " skills=" + mcp.views().tools().size() + " service=" + svc.fullName());
        Thread.currentThread().join();
    }
}
