package dev.dubbox.core.gov;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 远端策略引擎适配（ROADMAP 主题 5，零第三方依赖，仅 JDK HttpClient）：
 * <ul>
 *   <li><b>OPA</b>：{@code POST <base>/v1/data/<path>}，请求体 {@code {"input":{...}}}，
 *       响应读 {@code "result": true|false}（也兼容 {@code {"result":{"allow": true}}}）；</li>
 *   <li><b>Cedar</b>：{@code POST <base>/v1/is_authorized}，请求体
 *       {@code {"principal":"Dubbox::Principal::\"…\"","action":"Action::\"…\"","resource":"Service::\"dubbox\"",
 *       "context":{"write":…,"body_bytes":…}}}，响应读 {@code "decision":"Allow"|"Deny"}。</li>
 * </ul>
 *
 * <p><b>fail-closed</b>：超时 / 非 200 / 响应解析不了 / IO 异常 → 返回 deny（policy_id =
 * {@code <engine>_unavailable}），绝不默认放行。
 *
 * <p>热路径提示：这是同步 HTTP 判定点，默认超时 200 ms；生产上应放本地缓存/批量或只在策略敏感方法上启用
 * （主题 5 的 GovernanceBench 会把「开启远端引擎」计入成本表）。
 */
public final class HttpPolicyEngine implements PolicyEngine {
    public enum Dialect { OPA, CEDAR }

    private static final Pattern OPA_RESULT_BOOL = Pattern.compile("\"result\"\\s*:\\s*(true|false)");
    private static final Pattern ALLOW_BOOL = Pattern.compile("\"allow\"\\s*:\\s*(true|false)");
    private static final Pattern CEDAR_DECISION = Pattern.compile("\"decision\"\\s*:\\s*\"(Allow|Deny)\"");

    private final Dialect dialect;
    private final URI uri;
    private final Duration timeout;
    private final HttpClient http;

    private HttpPolicyEngine(Dialect dialect, URI uri, Duration timeout) {
        this.dialect = dialect;
        this.uri = uri;
        this.timeout = timeout == null ? Duration.ofMillis(200) : timeout;
        this.http = HttpClient.newBuilder().connectTimeout(this.timeout).build();
    }

    /** OPA：{@code dataPath} 形如 {@code dubbox/allow}（会拼到 {@code /v1/data/} 后面）。 */
    public static HttpPolicyEngine opa(String baseUrl, String dataPath, Duration timeout) {
        String b = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        String p = dataPath == null ? "" : dataPath;
        if (p.startsWith("/")) p = p.substring(1);
        return new HttpPolicyEngine(Dialect.OPA, URI.create(b + "/v1/data/" + p), timeout);
    }

    /** Cedar（cedar-agent 风格 HTTP 服务）：{@code POST <base>/v1/is_authorized}。 */
    public static HttpPolicyEngine cedar(String baseUrl, Duration timeout) {
        String b = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return new HttpPolicyEngine(Dialect.CEDAR, URI.create(b + "/v1/is_authorized"), timeout);
    }

    public Dialect dialect() { return dialect; }
    public URI uri() { return uri; }

    @Override
    public Decision evaluate(Input input) {
        String body = dialect == Dialect.OPA ? opaBody(input) : cedarBody(input);
        try {
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(timeout)
                    .header("content-type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                return Decision.deny(dialect.name().toLowerCase() + "_unavailable",
                        "Policy engine returned HTTP " + resp.statusCode());
            }
            String text = resp.body() == null ? "" : resp.body();
            return parse(dialect, text);
        } catch (IOException e) {
            return Decision.deny(dialect.name().toLowerCase() + "_unavailable",
                    "Policy engine IO failure: " + e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Decision.deny(dialect.name().toLowerCase() + "_unavailable", "Policy engine call interrupted");
        } catch (RuntimeException e) {
            return Decision.deny(dialect.name().toLowerCase() + "_unavailable",
                    "Policy engine failure: " + e.getClass().getSimpleName());
        }
    }

    static Decision parse(Dialect dialect, String text) {
        if (dialect == Dialect.OPA) {
            Matcher m = OPA_RESULT_BOOL.matcher(text);
            if (m.find()) {
                return Boolean.parseBoolean(m.group(1))
                        ? Decision.allowed()
                        : Decision.deny("opa_denied", "Denied by OPA policy");
            }
            Matcher a = ALLOW_BOOL.matcher(text);
            if (a.find()) {
                return Boolean.parseBoolean(a.group(1))
                        ? Decision.allowed()
                        : Decision.deny("opa_denied", "Denied by OPA policy");
            }
            return Decision.deny("opa_unavailable", "Unrecognized OPA response (fail-closed)");
        }
        Matcher d = CEDAR_DECISION.matcher(text);
        if (d.find()) {
            return "Allow".equals(d.group(1))
                    ? Decision.allowed()
                    : Decision.deny("cedar_denied", "Denied by Cedar policy");
        }
        return Decision.deny("cedar_unavailable", "Unrecognized Cedar response (fail-closed)");
    }

    private static String opaBody(Input in) {
        StringBuilder b = new StringBuilder(160);
        b.append("{\"input\":{");
        b.append("\"method\":").append(Json.quote(in.method()));
        b.append(",\"principal\":").append(Json.quote(in.principal()));
        b.append(",\"write\":").append(in.write());
        b.append(",\"body_bytes\":").append(in.bodyBytes());
        b.append(",\"now_ms\":").append(in.nowMs());
        b.append("}}");
        return b.toString();
    }

    private static String cedarBody(Input in) {
        StringBuilder b = new StringBuilder(220);
        b.append('{');
        b.append("\"principal\":").append(Json.quote("Dubbox::Principal::\"" + in.principal() + "\""));
        b.append(",\"action\":").append(Json.quote("Action::\"" + in.method() + "\""));
        b.append(",\"resource\":").append(Json.quote("Service::\"dubbox\""));
        b.append(",\"context\":{\"write\":").append(in.write())
                .append(",\"body_bytes\":").append(in.bodyBytes()).append('}');
        b.append('}');
        return b.toString();
    }
}