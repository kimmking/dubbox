package dev.dubbox.bridge.dubbo;

import dev.dubbox.core.CallContext;
import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Handler;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.dubbo.rpc.service.GenericService;

/**
 * Dubbo 迁移桥（spec §7.2 / §7.3）：把 Dubbox/1 请求转成 Dubbo 2.7 泛化调用
 * （{@link GenericService#$invoke}），并把后端异常补全为 Dubbox 结构化错误体。
 *
 * <p>请求体（JSON）：{@code {"method":"sayHello","args":["world"]}}，可选
 * {@code "types":["java.lang.String"]}（缺省按 args 值类型推断）。响应体：
 * {@code {"result":<json>}}。挂在 {@code H2Server.registerBridge(...)} 上时跳过信封校验
 * （存量调用方无信封可通）；挂在 {@code register(...)} 上时按原生端点要求信封。</p>
 *
 * <p>方向：Dubbox/1 → Dubbo（调用存量 provider）。反向（Dubbo 客户端 → Dubbox 服务）
 * 不在本原型范围（见 README 边界）。</p>
 */
public final class DubboBridge implements Handler {
    /** 推荐挂载路径（H2Server.registerBridge / register 的 method 参数）。 */
    public static final String DEFAULT_PATH = "dubbox.bridge.v1.DubboBridge/Invoke";

    private final GenericService service;

    public DubboBridge(GenericService service) {
        if (service == null) throw new IllegalArgumentException("service == null");
        this.service = service;
    }

    @Override
    public byte[] handle(CallContext ctx, byte[] body) {
        Map<String, Object> req = parseRequest(body);
        Object m = req.get("method");
        if (!(m instanceof String method) || method.isEmpty()) {
            throw badRequest("missing non-empty string field 'method'");
        }
        List<?> argList = req.get("args") instanceof List<?> l ? l : List.of();
        Object[] args = argList.toArray();
        String[] types;
        if (req.get("types") instanceof List<?> tl) {
            if (tl.size() != args.length) {
                throw badRequest("'types' length (" + tl.size() + ") must equal 'args' length (" + args.length + ")");
            }
            types = new String[args.length];
            for (int i = 0; i < args.length; i++) types[i] = String.valueOf(tl.get(i));
        } else {
            types = inferTypes(args);
        }
        Object result;
        try {
            result = service.$invoke(method, types, args);
        } catch (RuntimeException e) {
            throw DubboErrors.map(e, method);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("result", result);
        return MiniJson.write(resp).getBytes(StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseRequest(byte[] body) {
        if (body == null || body.length == 0) throw badRequest("empty request body");
        Object parsed;
        try {
            parsed = MiniJson.parse(new String(body, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw badRequest("invalid JSON: " + e.getMessage());
        }
        if (!(parsed instanceof Map<?, ?>)) throw badRequest("request body must be a JSON object");
        return (Map<String, Object>) parsed;
    }

    static String[] inferTypes(Object[] args) {
        String[] t = new String[args.length];
        for (int i = 0; i < args.length; i++) t[i] = typeOf(args[i]);
        return t;
    }

    static String typeOf(Object v) {
        if (v == null) return "java.lang.Object";
        if (v instanceof String) return "java.lang.String";
        if (v instanceof Integer) return "java.lang.Integer";
        if (v instanceof Long l) {
            return l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE ? "java.lang.Integer" : "java.lang.Long";
        }
        if (v instanceof Double) return "java.lang.Double";
        if (v instanceof Boolean) return "java.lang.Boolean";
        if (v instanceof Map) return "java.util.Map";
        if (v instanceof List) return "java.util.List";
        return v.getClass().getName();
    }

    private static DubboxException badRequest(String msg) {
        Map<String, String> details = new LinkedHashMap<>();
        details.put("backend", "dubbo");
        details.put("bridge", "dubbox-bridge-dubbo");
        return DubboxException.of("DUBBOX_BRIDGE_BAD_REQUEST", "invalid_argument", 3, 400, false, 0,
                "Fix the bridge request JSON: " + msg, details);
    }
}
