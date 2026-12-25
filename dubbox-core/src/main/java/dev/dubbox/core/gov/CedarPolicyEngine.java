package dev.dubbox.core.gov;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Cedar 策略评估点（HTTP /authorize API）：POST Cedar 授权请求体，解析 {@code decision}（Allow/Deny）。
 * 默认失败关闭；与 {@link OpaPolicyEngine} 同为外部评估点，可按部署形态二选一接入。
 */
public final class CedarPolicyEngine implements PolicyEngine {
    private final HttpClient http;
    private final URI endpoint;
    private final boolean failOpen;

    public CedarPolicyEngine(URI endpoint, Duration timeout) {
        this(endpoint, timeout, false);
    }

    public CedarPolicyEngine(URI endpoint, Duration timeout, boolean failOpen) {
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
        StringBuilder body = new StringBuilder(256).append('{');
        Json.field(body, true, "principal", c.principal());
        Json.field(body, false, "action", "invoke");
        Json.field(body, false, "resource", c.method());
        body.append(",\"context\":{");
        Json.field(body, true, "tenant", c.tenant());
        Json.field(body, false, "intent", c.intent());
        Json.field(body, false, "body_bytes", c.bodyBytes());
        body.append("}}");
        try {
            HttpResponse<String> resp = http.send(HttpRequest.newBuilder(endpoint)
                            .timeout(Duration.ofMillis(2000))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) return fail("cedar-http-" + resp.statusCode());
            String decision = OpaPolicyEngine.stringField(resp.body(), "decision");
            if (decision == null) return fail("cedar-no-decision");
            if ("Allow".equalsIgnoreCase(decision)) return Decision.ALLOW;
            return Decision.deny("cedar-deny", "Cedar decision: " + decision);
        } catch (Exception e) {
            return fail("cedar-error");
        }
    }

    private Decision fail(String policyId) {
        return failOpen ? Decision.ALLOW : Decision.deny(policyId, "Cedar evaluation failed (fail-closed).");
    }
}
