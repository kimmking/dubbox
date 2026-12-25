package dev.dubbox.bridge.triple;

import com.google.protobuf.Descriptors.MethodDescriptor;
import com.google.protobuf.DynamicMessage;
import dev.dubbox.core.CallContext;
import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Handler;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Dubbo 3.3 Triple 直连桥（ROADMAP 主题 7）：把 Dubbox/1 的 JSON 桥请求直接转成对
 * <b>真实 Dubbo 3.3 Triple（gRPC 兼容形态）provider</b> 的 unary 调用——不经过 Dubbo 2.7
 * 泛化层，也不在桥里依赖 Dubbo 客户端（只用 JDK HttpClient + 自己的最小 gRPC 客户端）。
 *
 * <p>请求体（JSON）：
 * <pre>{"method":"echo","message":{&lt;protobuf JSON 映射&gt;},"service":"可选，多服务 schema 时必填","timeout_ms":3000}</pre>
 * 响应体：{@code {"result":{&lt;protobuf JSON 映射&gt;}}}。
 * 请求体非法 / 未知方法 / 消息字段不匹配 → {@code DUBBOX_BRIDGE_BAD_REQUEST}（3/400）。
 * 后端状态码与传输错误经 {@link TripleErrors} 映射为 {@code DUBBOX_*} 结构化错误。</p>
 *
 * <p>挂载：{@code H2Server.registerBridge(TripleBridge.DEFAULT_PATH, bridge)}（跳过信封校验，
 * spec §7.3 独立桥端点）。</p>
 */
public final class TripleBridge implements Handler {
    /** 推荐挂载路径（H2Server.registerBridge 的 method 参数）。 */
    public static final String DEFAULT_PATH = "dubbox.bridge.v1.TripleBridge/Invoke";
    /** 未指定 timeout_ms 且无信封 deadline 时的默认下游超时。 */
    public static final long DEFAULT_TIMEOUT_MS = 3000;

    private final ProtoSchema schema;
    private final GrpcTripleClient client;
    private final String defaultService;

    public TripleBridge(ProtoSchema schema, GrpcTripleClient client) {
        this(schema, client, null);
    }

    public TripleBridge(ProtoSchema schema, GrpcTripleClient client, String defaultService) {
        if (schema == null) throw new IllegalArgumentException("schema == null");
        if (client == null) throw new IllegalArgumentException("client == null");
        this.schema = schema;
        this.client = client;
        this.defaultService = defaultService != null ? defaultService : schema.defaultService();
    }

    @Override
    public byte[] handle(CallContext ctx, byte[] body) {
        Map<String, Object> req = parseRequest(body);
        Object m = req.get("method");
        if (!(m instanceof String method) || method.isEmpty()) {
            throw TripleErrors.badRequest(null, "missing non-empty string field 'method'");
        }
        String service = req.get("service") instanceof String s && !s.isEmpty() ? s : defaultService;
        MethodDescriptor md;
        try {
            md = schema.method(service, method);
        } catch (IllegalArgumentException e) {
            throw TripleErrors.badRequest(method, e.getMessage());
        }
        Object msg = req.get("message");
        DynamicMessage request;
        try {
            request = ProtoJson.fromJson(md.getInputType(), msg == null ? Map.of() : msg);
        } catch (RuntimeException e) {
            throw TripleErrors.badRequest(method, e.getMessage());
        }
        long timeoutMs = timeoutMs(req, ctx, method);
        byte[] respBytes = client.call("/" + md.getService().getFullName() + "/" + method,
                request.toByteArray(), timeoutMs);
        DynamicMessage response;
        try {
            response = DynamicMessage.parseFrom(md.getOutputType(), respBytes);
        } catch (Exception e) {
            throw TripleErrors.badResponse(method, "protobuf decode failed: " + e.getMessage());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("result", ProtoJson.toJson(response));
        return TripleJson.write(out).getBytes(StandardCharsets.UTF_8);
    }

    private static long timeoutMs(Map<String, Object> req, CallContext ctx, String method) {
        long timeout = DEFAULT_TIMEOUT_MS;
        Object t = req.get("timeout_ms");
        if (t != null) {
            if (!(t instanceof Number n)) throw TripleErrors.badRequest(method, "'timeout_ms' must be a number");
            timeout = n.longValue();
            if (timeout <= 0) throw TripleErrors.badRequest(method, "'timeout_ms' must be > 0");
        }
        // 信封 deadline 更紧时以 deadline 为准（桥端点无信封时 deadlineMs=0）
        if (ctx != null && ctx.deadlineMs() > 0) {
            long remaining = ctx.deadlineMs() - System.currentTimeMillis();
            if (remaining <= 0) throw DubboxException.deadlineExpired(ctx.deadlineMs());
            timeout = Math.min(timeout, remaining);
        }
        return timeout;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseRequest(byte[] body) {
        if (body == null || body.length == 0) throw TripleErrors.badRequest(null, "empty request body");
        Object parsed;
        try {
            parsed = TripleJson.parse(new String(body, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw TripleErrors.badRequest(null, "invalid JSON: " + e.getMessage());
        }
        if (!(parsed instanceof Map<?, ?>)) {
            throw TripleErrors.badRequest(null, "request body must be a JSON object");
        }
        return (Map<String, Object>) parsed;
    }
}