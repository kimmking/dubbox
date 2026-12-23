package dev.dubbox.agent;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.dubbox.agent.DescriptorSchema.Service;
import dev.dubbox.codec.SchemaHash;
import dev.dubbox.core.Client;
import dev.dubbox.transport.HttpClientTransport;
import dev.dubbox.transport.Pem;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * MCP Streamable HTTP 传输（MCP 2025-06-18）：把 {@link McpServer} 的 JSON-RPC 分发暴露到单一 HTTP 端点。
 *
 * <p>协议要点：</p>
 * <ul>
 *   <li>{@code POST <path>}：单条 JSON-RPC 消息；通知/响应（无 id）→ {@code 202 Accepted} 无 body；
 *       请求（有 id）→ {@code 200}，默认 {@code application/json}；当 {@code Accept} 只含
 *       {@code text/event-stream} 时返回 SSE（{@code event: message\ndata: <json>\n\n}）。</li>
 *   <li>{@code Mcp-Session-Id}：{@code initialize} 响应头下发；后续请求必须携带，未知/缺失 → 400 JSON-RPC error；
 *       {@code DELETE <path>} 携带 session id 终止会话。</li>
 *   <li>{@code GET <path>}：不支持服务端主动推送（405 + {@code Allow: POST, DELETE}）。</li>
 *   <li>批量（JSON 数组）不支持（2025-06-18 已移除）→ 400。</li>
 * </ul>
 *
 * <p>零第三方依赖：JDK {@code com.sun.net.httpserver.HttpServer} + 线程池。工具调用仍由
 * {@link McpServer} 桥成 Dubbox/1 信封调用（预算/幂等键/错误体语义与 stdio 传输完全一致）。</p>
 */
public final class McpHttpServer {

    public static final String SESSION_HEADER = "Mcp-Session-Id";
    public static final String PROTOCOL_HEADER = "MCP-Protocol-Version";
    public static final String DEFAULT_PATH = "/mcp";
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Session(String id, String protocolVersion, long createdAtMs) {}

    private final McpServer mcp;
    private final String host;
    private final int requestedPort;
    private final String path;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private HttpServer server;
    private ExecutorService pool;

    public McpHttpServer(McpServer mcp, String host, int port, String path) {
        this.mcp = mcp;
        this.host = host;
        this.requestedPort = port;
        this.path = path == null || path.isEmpty() ? DEFAULT_PATH : (path.startsWith("/") ? path : "/" + path);
    }

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(host, requestedPort), 0);
        pool = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "dubbox-mcp-http");
            t.setDaemon(true);
            return t;
        });
        server.setExecutor(pool);
        server.createContext(path, this::handle);
        server.start();
    }

    public void stop() {
        if (server != null) server.stop(0);
        if (pool != null) pool.shutdownNow();
    }

    public int port() { return server == null ? requestedPort : server.getAddress().getPort(); }

    public String endpointUrl() { return "http://" + host + ":" + port() + path; }

    public List<Session> sessions() { return List.copyOf(sessions.values()); }

    // ---- HTTP 处理 ----

    private void handle(HttpExchange ex) throws IOException {
        try {
            switch (ex.getRequestMethod().toUpperCase()) {
                case "POST" -> handlePost(ex);
                case "DELETE" -> handleDelete(ex);
                case "GET" -> {
                    ex.getResponseHeaders().set("Allow", "POST, DELETE");
                    sendJson(ex, 405, errorBody(null, -32600, "GET not supported: no server-initiated stream"));
                }
                default -> {
                    ex.getResponseHeaders().set("Allow", "POST, DELETE");
                    sendJson(ex, 405, errorBody(null, -32600, "method not allowed"));
                }
            }
        } catch (RuntimeException e) {
            sendJson(ex, 500, errorBody(null, -32603, "internal error: " + e.getMessage()));
        } finally {
            ex.close();
        }
    }

    private void handlePost(HttpExchange ex) throws IOException {
        String body = new String(readAll(ex.getRequestBody()), StandardCharsets.UTF_8);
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
        boolean notification = !req.containsKey("id");
        String methodName = method;

        // 会话：initialize 创建；其余请求必须携带有效 Mcp-Session-Id
        String newSessionId = null;
        if ("initialize".equals(methodName) && !notification) {
            Session s = newSession(methodName, req);
            newSessionId = s.id();
        } else {
            Session s = sessionOf(ex);
            if (s == null) {
                sendJson(ex, 400, errorBody(req.get("id"), -32000,
                        SESSION_HEADER + " required: call initialize first"));
                return;
            }
        }

        String resp = mcp.handleLine(body);
        if (resp == null || notification) {
            if (newSessionId != null) ex.getResponseHeaders().set(SESSION_HEADER, newSessionId);
            ex.sendResponseHeaders(202, -1);
            return;
        }
        if (newSessionId != null) ex.getResponseHeaders().set(SESSION_HEADER, newSessionId);

        if (wantsSse(ex.getRequestHeaders())) {
            byte[] sse = ("event: message\ndata: " + resp + "\n\n").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            ex.getResponseHeaders().set("Cache-Control", "no-cache");
            ex.sendResponseHeaders(200, sse.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(sse);
            }
        } else {
            sendJson(ex, 200, resp);
        }
    }

    private void handleDelete(HttpExchange ex) throws IOException {
        String id = ex.getRequestHeaders().getFirst(SESSION_HEADER);
        if (id == null || sessions.remove(id) == null) {
            sendJson(ex, 404, errorBody(null, -32000, "unknown session"));
            return;
        }
        ex.sendResponseHeaders(200, -1);
    }

    private Session sessionOf(HttpExchange ex) {
        String id = ex.getRequestHeaders().getFirst(SESSION_HEADER);
        if (id == null || id.isEmpty()) return null;
        return sessions.get(id);
    }

    private Session newSession(String method, Map<String, Object> req) {
        String protocol = McpServer.DEFAULT_PROTOCOL_VERSION;
        if (req.get("params") instanceof Map<?, ?> p && p.get("protocolVersion") instanceof String v && !v.isEmpty()) {
            protocol = v;
        }
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        Session s = new Session(HexFormat.of().formatHex(b), protocol, System.currentTimeMillis());
        sessions.put(s.id(), s);
        return s;
    }

    /** Accept 头只接受 SSE（不含 application/json）时用 SSE；否则 JSON。 */
    private static boolean wantsSse(Headers headers) {
        String accept = headers.getFirst("Accept");
        if (accept == null) return false;
        String a = accept.toLowerCase();
        return a.contains("text/event-stream") && !a.contains("application/json");
    }

    private static String errorBody(Object id, int code, String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", code);
        err.put("message", message);
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("jsonrpc", "2.0");
        root.put("id", id);
        root.put("error", err);
        return Json.compact(root);
    }

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        return in.readAllBytes();
    }

    // ---- CLI ----

    public static void main(String[] args) throws Exception {
        String addr = null, ca = null, cert = null, key = null, descriptorPath = null, serviceName = null;
        String schemaHash = null, budget = "", intent = "mcp-http-session", tenant = "acme";
        String listen = "127.0.0.1:9447", path = DEFAULT_PATH;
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
                default -> {
                    System.err.println("unknown option: " + args[i]);
                    System.exit(2);
                }
            }
        }
        if (addr == null || descriptorPath == null || serviceName == null) {
            System.err.println("usage: McpHttpServer --addr https://127.0.0.1:9446 [--ca ca.pem --cert client.pem --key client.key]"
                    + " --descriptor descriptor.pb --service <pkg.Service> [--listen 127.0.0.1:9447] [--path /mcp]"
                    + " [--schema-hash hex] [--budget token] [--intent id] [--tenant acme] [--deadline-ms 5000]");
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
        McpHttpServer http = new McpHttpServer(mcp, host, port, path);
        http.start();
        System.err.println("[mcp-http] ready url=" + http.endpointUrl() + " tools=" + mcp.views().tools().size()
                + " service=" + svc.fullName());
        Thread.currentThread().join();
    }
}
