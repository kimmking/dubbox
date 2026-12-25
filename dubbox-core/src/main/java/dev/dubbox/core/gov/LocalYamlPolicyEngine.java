package dev.dubbox.core.gov;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 本地 YAML 策略评估点（零第三方依赖，最小 YAML 子集）：
 * <pre>
 * rules:
 *   - method: shop.v1.OrderService/Create
 *     principal: spiffe://...
 *     tenant: tenant-a
 *     policy_id: pol-local-1
 *     fix_hint: needs approval
 * </pre>
 * 所有非空字段同时匹配才拒绝；默认 allow。规则在构造时解析，热路径仅做字符串比较。
 */
public final class LocalYamlPolicyEngine implements PolicyEngine {
    private record Rule(String method, String principal, String tenant, String policyId, String fixHint) {
        boolean matches(RequestContext c) {
            return (method == null || method.equals(c.method()))
                    && (principal == null || principal.equals(c.principal()))
                    && (tenant == null || tenant.equals(c.tenant()));
        }
    }

    private final List<Rule> rules;

    public LocalYamlPolicyEngine(Path yaml) throws java.io.IOException {
        this(Files.readString(yaml));
    }

    public LocalYamlPolicyEngine(String yaml) {
        List<Rule> out = new ArrayList<>();
        String method = null, principal = null, tenant = null, policyId = null, fixHint = null;
        boolean inRules = false, inItem = false;
        for (String raw : yaml.split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (line.equals("rules:")) { inRules = true; continue; }
            if (!inRules) continue;
            if (line.startsWith("- ")) {
                if (inItem && (method != null || principal != null || tenant != null)) {
                    out.add(new Rule(method, principal, tenant, policyId, fixHint));
                }
                method = principal = tenant = policyId = fixHint = null;
                inItem = true;
                line = line.substring(2).trim();
            } else if (inItem && raw.startsWith("  ")) {
                line = raw.trim();
            } else {
                inRules = false;
                continue;
            }
            int colon = line.indexOf(':');
            if (colon < 0) continue;
            String k = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String v = unquote(line.substring(colon + 1).trim());
            switch (k) {
                case "method" -> method = emptyToNull(v);
                case "principal" -> principal = emptyToNull(v);
                case "tenant" -> tenant = emptyToNull(v);
                case "policy_id" -> policyId = emptyToNull(v);
                case "fix_hint" -> fixHint = emptyToNull(v);
                default -> {}
            }
        }
        if (method != null || principal != null || tenant != null) {
            out.add(new Rule(method, principal, tenant, policyId, fixHint));
        }
        this.rules = List.copyOf(out);
    }

    private static String emptyToNull(String s) { return s == null || s.isEmpty() ? null : s; }

    private static String unquote(String s) {
        if (s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\""))
                || (s.startsWith("'") && s.endsWith("'")))) return s.substring(1, s.length() - 1);
        return s;
    }

    @Override
    public Decision evaluate(Input in) {
        return evaluate(new RequestContext(in.method(), in.principal(), null, null,
                in.bodyBytes(), java.util.Map.of()));
    }

    @Override
    public Decision evaluate(RequestContext c) {
        for (Rule r : rules) {
            if (r.matches(c)) return Decision.deny(r.policyId(), r.fixHint());
        }
        return Decision.ALLOW;
    }
}
