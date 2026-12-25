package dev.dubbox.bridge.triple;

import dev.dubbox.core.DubboxException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Dubbo 3.3 Triple（gRPC 兼容形态）错误 → Dubbox 结构化错误体（spec §7.2 迁移桥三条件）。
 *
 * <p>实测依据（E3 / 本模块真实 3.3.8 provider）：
 * <ul>
 *   <li>Dubbo Triple 的错误以 <b>trailers-only</b> 响应返回：{@code grpc-status}/{@code grpc-message}
 *       在响应头而不是 HTTP/2 trailers 帧（{@code grpc-message} 为百分号编码）；</li>
 *   <li>业务方法抛出的异常被 Dubbo 映射为 {@code grpc-status: 2 (UNKNOWN)}，错误体没有结构化的
 *       {@code google.rpc.Status}/{@code ErrorInfo}；</li>
 *   <li>未知方法 / 未知服务均为 {@code 12 UNIMPLEMENTED}（{@code unimplemented method:<name>} /
 *       {@code Invoker for gRPC not found}）。</li>
 * </ul>
 * 桥负责把这些状态补全为完整的 {@code DUBBOX_*} 结构化错误（reason / gRPC 码 / HTTP 码 / retryable /
 * retry_after_ms / fix_hint / details）。</p>
 */
final class TripleErrors {
    static final String BACKEND = "dubbo-triple";
    static final String BRIDGE = "dubbox-bridge-dubbo-triple";

    private TripleErrors() { }

    static DubboxException badRequest(String method, String message) {
        Map<String, String> d = details(method, -1, null);
        d.put("cause", "bad_request");
        return DubboxException.of("DUBBOX_BRIDGE_BAD_REQUEST", "invalid_argument", 3, 400, false, 0,
                "Fix the bridge request JSON: " + message, d);
    }

    /** gRPC status → DUBBOX_*（矩阵见 README / P7-RESULTS）。 */
    static DubboxException mapStatus(int grpcCode, String grpcMessage, String method) {
        Map<String, String> d = details(method, grpcCode, grpcMessage);
        switch (grpcCode) {
            case 3: // INVALID_ARGUMENT
                d.put("cause", "invalid_argument");
                return DubboxException.of("DUBBOX_BRIDGE_BAD_REQUEST", "invalid_argument", 3, 400, false, 0,
                        "Backend rejected the request as invalid_argument; check the message fields.", d);
            case 4: // DEADLINE_EXCEEDED
                d.put("cause", "timeout");
                return DubboxException.of("DUBBOX_UNAVAILABLE", "unavailable", 14, 503, true, 100,
                        "Backend Dubbo Triple provider timed out; retry with backoff.", d);
            case 5: // NOT_FOUND
            case 12: // UNIMPLEMENTED
                d.put("cause", "unknown_method");
                return DubboxException.of("DUBBOX_UNKNOWN_METHOD", "not_found", 5, 404, false, 0,
                        "Check the service/method name against the published proto descriptor.", d);
            case 7: // PERMISSION_DENIED
            case 16: // UNAUTHENTICATED
                d.put("cause", grpcCode == 16 ? "unauthenticated" : "denied");
                d.put("policy_id", "backend:grpc-" + grpcCode);
                d.put("fix_hint", "Grant the caller access on the Dubbo Triple provider or via its policy layer.");
                return DubboxException.of("DUBBOX_POLICY_DENIED", "permission_denied", 7, 403, false, 0,
                        "Backend denied the call (grpc-status " + grpcCode + ").", d);
            case 8: // RESOURCE_EXHAUSTED
                d.put("cause", "resource_exhausted");
                return DubboxException.of("DUBBOX_RATE_LIMITED", "resource_exhausted", 8, 429, true, 100,
                        "Backend is overloaded or rate limiting; back off then retry.", d);
            case 2: // UNKNOWN（Dubbo 3.3 把业务异常映射为 UNKNOWN）
            case 13: // INTERNAL
                d.put("cause", "biz");
                return DubboxException.of("DUBBOX_INTERNAL", "internal", 13, 500, false, 0,
                        "Backend Dubbo Triple business error; inspect the provider logs.", d);
            case 14: // UNAVAILABLE
                d.put("cause", "transport");
                return DubboxException.of("DUBBOX_UNAVAILABLE", "unavailable", 14, 503, true, 100,
                        "Backend Dubbo Triple provider unavailable; retry with backoff.", d);
            case 1: // CANCELLED
                d.put("cause", "cancelled");
                return DubboxException.of("DUBBOX_UNAVAILABLE", "unavailable", 14, 503, true, 100,
                        "Backend call was cancelled; retry with backoff.", d);
            default:
                d.put("cause", "grpc_" + grpcCode);
                return DubboxException.of("DUBBOX_INTERNAL", "internal", 13, 500, false, 0,
                        "Backend failed with grpc-status " + grpcCode + "; inspect the provider logs.", d);
        }
    }

    static DubboxException timeout(String method, long timeoutMs) {
        Map<String, String> d = details(method, 4, null);
        d.put("cause", "timeout");
        d.put("timeout_ms", Long.toString(timeoutMs));
        return DubboxException.of("DUBBOX_UNAVAILABLE", "unavailable", 14, 503, true, 100,
                "Backend Dubbo Triple provider timed out (client grpc-timeout); retry with backoff.", d);
    }

    static DubboxException transport(String method, String detail) {
        Map<String, String> d = details(method, 14, null);
        d.put("cause", "transport");
        if (detail != null) d.put("transport_error", detail);
        return DubboxException.of("DUBBOX_UNAVAILABLE", "unavailable", 14, 503, true, 100,
                "Backend Dubbo Triple provider unavailable; retry with backoff.", d);
    }

    static DubboxException badResponse(String method, String detail) {
        Map<String, String> d = details(method, -1, null);
        d.put("cause", "bad_response");
        if (detail != null) d.put("response_error", detail);
        return DubboxException.of("DUBBOX_INTERNAL", "internal", 13, 500, false, 0,
                "Backend returned a non-gRPC-compatible response; inspect the provider logs.", d);
    }

    static Map<String, String> details(String method, int grpcCode, String grpcMessage) {
        Map<String, String> d = new LinkedHashMap<>();
        d.put("backend", BACKEND);
        d.put("bridge", BRIDGE);
        if (method != null) d.put("method", method);
        if (grpcCode >= 0) d.put("grpc_status", Integer.toString(grpcCode));
        if (grpcMessage != null && !grpcMessage.isEmpty()) {
            // 截断避免把后端堆栈/长文本整段塞进错误体
            d.put("grpc_message", grpcMessage.length() > 200 ? grpcMessage.substring(0, 200) : grpcMessage);
        }
        return d;
    }
}