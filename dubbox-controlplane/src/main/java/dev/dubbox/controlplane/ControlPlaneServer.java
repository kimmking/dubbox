package dev.dubbox.controlplane;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 预算令牌控制面 HTTP 端点（spec 0.8 §5.1，参考实现；仅 JDK {@code com.sun.net.httpserver}）：
 *
 * <pre>
 * POST /v1/budget/issue  {"principal","id","calls","bytes","cost","depth","ttl_seconds"}
 *                        → 200 {"token","token_id","kid","exp","canonical"}
 *                        → 400 {"code":"CP_ISSUE_INVALID","reason"}
 *                        → 403 {"code":"CP_ISSUE_DENIED","reason"}
 *                        → 503 {"code":"CP_NO_ACTIVE_KEY","reason"}
 * POST /v1/keys/rotate   {"kid"} → 200 {"kid","active":true}
 * POST /v1/keys/retire   {"kid"} → 200 {"kid","retired":true|false}
 * GET  /v1/keys          → 200 {"active":"k1","kids":["k1","k2"]}（不返回密钥材料）
 * GET  /v1/audit         → 200 application/x-ndjson（签发/拒绝审计，不含令牌原文与密钥）
 * GET  /v1/health        → 200 {"ok":true,"active":"k1"}
 * </pre>
 *
 * <p>授权：配置 {@code adminToken} 后，除 {@code /v1/health} 外均要求
 * {@code Authorization: Bearer <adminToken>}（常量时间比较）；未配置时仅允许回环监听（默认 127.0.0.1）。
 * 密钥只存于控制面内存（或 {@link KeyRing#save} 的 0600 文件），数据面只拿 {@code kid → 密钥} 验签表。</p>
 */
public final class ControlPlaneServer implements AutoCloseable {
    private final HttpServer http;
    private final BudgetIssuer issuer;
    private final String adminToken;
    private final Path keyStore; // 非 null：rotate/retire 后落盘（0600）
    private final int port;

    public ControlPlaneServer(int port, BudgetIssuer issuer, String adminToken, Path keyStore) throws IOException {
        this.issuer = issuer;
        this.adminToken = adminToken;
        this.keyStore = keyStore;
        this.http = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        this.port = http.getAddress().getPort();
        http.createContext("/v1/health", this::handleHealth);
        http.createContext("/v1/budget/issue", this::handleIssue);
        http.createContext("/v1/keys/rotate", this::handleRotate);
        http.createContext("/v1/keys/retire", this::handleRetire);
        http.createContext("/v1/keys", this::handleKeys);
        http.createContext("/v1/audit", this::handleAudit);
    }

    public int port() { return port; }

    public void start() {
        http.start();
    }

    @Override
    public void close() {
        http.stop(0);
    }

    private void handleHealth(HttpExchange ex) throws IOException {
        if (!ex.getRequestURI().getPath().equals("/v1/health")) { notFound(ex); return; }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("active", issuer.keyRing().activeKid());
        sendJson(ex, 200, BudgetIssuer.toJson(m));
    }

    private void handleIssue(HttpExchange ex) throws IOException {
        if (!"POST".equals(ex.getRequestMethod())) { methodNotAllowed(ex); return; }
        if (!authorized(ex)) { return; }
        Map<String, Object> body;
        try {
            body = CpJson.parseFlatObject(readBody(ex));
        } catch (IllegalArgumentException e) {
            sendError(ex, 400, BudgetIssuer.ERR_INVALID, "bad_json: " + e.getMessage());
            return;
        }
        String principal = str(body, "principal");
        String id = str(body, "id");
        Long calls = num(body, "calls");
        Long bytes = num(body, "bytes");
        Long cost = num(body, "cost");
        Long depth = num(body, "depth");
        Long ttl = num(body, "ttl_seconds");
        if (principal == null || id == null || calls == null || bytes == null || cost == null
                || depth == null || ttl == null) {
            sendError(ex, 400, BudgetIssuer.ERR_INVALID, "missing_field");
            return;
        }
        if (depth < 0 || depth > Integer.MAX_VALUE) {
            sendError(ex, 400, BudgetIssuer.ERR_INVALID, "bad_depth");
            return;
        }
        BudgetIssuer.IssueRequest req = new BudgetIssuer.IssueRequest(
                principal, id, calls, bytes, cost, depth.intValue(), ttl);
        BudgetIssuer.IssueResult r = issuer.issue(req);
        if (r.ok()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("token", r.token());
            m.put("token_id", r.tokenId());
            m.put("kid", r.kid());
            m.put("exp", r.expEpochSec());
            m.put("canonical", dev.dubbox.core.Budget.canonical(
                    id, calls, bytes, cost, depth.intValue(), r.expEpochSec(), r.kid()));
            sendJson(ex, 200, BudgetIssuer.toJson(m));
        } else {
            int status = switch (r.error()) {
                case BudgetIssuer.ERR_DENIED -> 403;
                case BudgetIssuer.ERR_NO_KEY -> 503;
                default -> 400;
            };
            sendError(ex, status, r.error(), r.reason());
        }
    }

    private void handleRotate(HttpExchange ex) throws IOException {
        if (!"POST".equals(ex.getRequestMethod())) { methodNotAllowed(ex); return; }
        if (!authorized(ex)) { return; }
        Map<String, Object> body;
        try {
            body = CpJson.parseFlatObject(readBody(ex));
        } catch (IllegalArgumentException e) {
            sendError(ex, 400, BudgetIssuer.ERR_INVALID, "bad_json");
            return;
        }
        String kid = str(body, "kid");
        if (kid == null) { sendError(ex, 400, BudgetIssuer.ERR_INVALID, "missing_kid"); return; }
        try {
            synchronized (issuer) {
                issuer.keyRing().rotate(kid);
                if (keyStore != null) issuer.keyRing().save(keyStore);
            }
        } catch (IllegalArgumentException e) {
            sendError(ex, 400, BudgetIssuer.ERR_INVALID, e.getMessage());
            return;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kid", kid);
        m.put("active", true);
        sendJson(ex, 200, BudgetIssuer.toJson(m));
    }

    private void handleRetire(HttpExchange ex) throws IOException {
        if (!"POST".equals(ex.getRequestMethod())) { methodNotAllowed(ex); return; }
        if (!authorized(ex)) { return; }
        Map<String, Object> body;
        try {
            body = CpJson.parseFlatObject(readBody(ex));
        } catch (IllegalArgumentException e) {
            sendError(ex, 400, BudgetIssuer.ERR_INVALID, "bad_json");
            return;
        }
        String kid = str(body, "kid");
        if (kid == null) { sendError(ex, 400, BudgetIssuer.ERR_INVALID, "missing_kid"); return; }
        boolean retired;
        synchronized (issuer) {
            retired = issuer.keyRing().retire(kid);
            if (retired && keyStore != null) issuer.keyRing().save(keyStore);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kid", kid);
        m.put("retired", retired);
        sendJson(ex, 200, BudgetIssuer.toJson(m));
    }

    private void handleKeys(HttpExchange ex) throws IOException {
        if (ex.getRequestURI().getPath().equals("/v1/keys/rotate")
                || ex.getRequestURI().getPath().equals("/v1/keys/retire")) {
            notFound(ex);
            return;
        }
        if (!"GET".equals(ex.getRequestMethod())) { methodNotAllowed(ex); return; }
        if (!authorized(ex)) { return; }
        StringBuilder b = new StringBuilder();
        b.append("{\"active\":").append(CpJson.quote(issuer.keyRing().activeKid())).append(",\"kids\":[");
        boolean first = true;
        for (KeyRing.Entry e : issuer.keyRing().entries()) {
            if (!first) b.append(',');
            first = false;
            b.append(CpJson.quote(e.kid()));
        }
        b.append("]}");
        sendJson(ex, 200, b.toString());
    }

    private void handleAudit(HttpExchange ex) throws IOException {
        if (!"GET".equals(ex.getRequestMethod())) { methodNotAllowed(ex); return; }
        if (!authorized(ex)) { return; }
        byte[] out = issuer.auditJsonl().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("content-type", "application/x-ndjson");
        ex.sendResponseHeaders(200, out.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(out); }
    }

    private boolean authorized(HttpExchange ex) throws IOException {
        if (adminToken == null) return true;
        String h = ex.getRequestHeaders().getFirst("authorization");
        String want = "Bearer " + adminToken;
        boolean ok = h != null && java.security.MessageDigest.isEqual(
                h.getBytes(StandardCharsets.UTF_8), want.getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            sendError(ex, 401, "CP_UNAUTHORIZED", "missing_or_bad_admin_token");
        }
        return ok;
    }

    private static String readBody(HttpExchange ex) throws IOException {
        byte[] b = ex.getRequestBody().readAllBytes();
        if (b.length > 64 * 1024) throw new IllegalArgumentException("body too large");
        return new String(b, StandardCharsets.UTF_8);
    }

    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v instanceof String s ? s : null;
    }

    private static Long num(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v instanceof Long l ? l : null;
    }

    private void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] out = (json + "\n").getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("content-type", "application/json");
        ex.sendResponseHeaders(status, out.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(out); }
    }

    private void sendError(HttpExchange ex, int status, String code, String reason) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("reason", reason);
        sendJson(ex, status, BudgetIssuer.toJson(m));
    }

    private void methodNotAllowed(HttpExchange ex) throws IOException {
        sendError(ex, 405, "CP_METHOD_NOT_ALLOWED", "use POST/GET per endpoint");
    }

    private void notFound(HttpExchange ex) throws IOException {
        sendError(ex, 404, "CP_NOT_FOUND", "unknown path");
    }
}
