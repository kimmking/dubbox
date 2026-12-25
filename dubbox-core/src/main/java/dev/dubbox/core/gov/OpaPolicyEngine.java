package dev.dubbox.core.gov;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;

/**
 * OPA 策略评估点（REST Data API）：POST {@code {"input":{...}}} 到
 * 例如 {@code http://opa:8181/v1/data/dubbox/authz}，解析 {@code result.allow}。
 * 默认失败关闭（超时/非 200/字段缺失 → Deny），可显式配置 failOpen。
 */
public final class OpaPolicyEngine implements PolicyEngine {
    private final HttpClient http;
    private final URI endpoint;
    private final boolean failOpen;

    public OpaPolicyEngine(URI endpoint, Duration timeout) {
        this(endpoint, timeout, false);
    }

    public OpaPolicyEngine(URI endpoint, Duration timeout, boolean failOpen) {
        this.endpoint = endpoint;
        this.failOpen = failOpen;
        this.http = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    @Override
    public Decision evaluate(Input in) {
        return evaluate(new RequestContext(in.method(), in.principal(), null, null,
                in.bodyBytes(), java.util.Map.of()));
    }

    @Override
    public Decision evaluate(RequestContext c) {
        StringBuilder input = new StringBuilder(256).append("{\"input\":{");
        Json.field(input, true, "method", c.method());
        Json.field(input, false, "principal", c.principal());
        Json.field(input, false, "tenant", c.tenant());
        Json.field(input, false, "intent", c.intent());
        Json.field(input, false, "body_bytes", c.bodyBytes());
        input.append("}}");
        try {
            HttpResponse<String> resp = http.send(HttpRequest.newBuilder(endpoint)
                            .timeout(Duration.ofMillis(2000))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(input.toString())).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) return fail("opa-http-" + resp.statusCode());
            String body = resp.body();
            Boolean allow = boolField(body, "allow");
            if (allow == null) return fail("opa-no-allow");
            if (allow) return Decision.ALLOW;
            return Decision.deny(stringField(body, "policy_id"), stringField(body, "fix_hint"));
        } catch (Exception e) {
            return fail("opa-error");
        }
    }

    private Decision fail(String policyId) {
        return failOpen ? Decision.ALLOW : Decision.deny(policyId, "OPA evaluation failed (fail-closed).");
    }

    static Boolean boolField(String json, String key) {
        int i = json.indexOf('"' + key + '"');
        if (i < 0) return null;
        i = json.indexOf(':', i + key.length() + 2);
        if (i < 0) return null;
        String rest = json.substring(i + 1).trim().toLowerCase(Locale.ROOT);
        if (rest.startsWith("true")) return Boolean.TRUE;
        if (rest.startsWith("false")) return Boolean.FALSE;
        return null;
    }

    static String stringField(String json, String key) {
        int i = json.indexOf('"' + key + '"');
        if (i < 0) return null;
        i = json.indexOf(':', i + key.length() + 2);
        if (i < 0) return null;
        int q = json.indexOf('"', i + 1);
        if (q < 0 || q - i > 64) return null;
        int end = json.indexOf('"', q + 1);
        return end < 0 ? null : json.substring(q + 1, end);
    }
}
