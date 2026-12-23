package dev.dubbox.bridge.dubbo;

import dev.dubbox.core.DubboxException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.apache.dubbo.rpc.RpcException;

/**
 * Dubbo 后端异常 → Dubbox 结构化错误体（spec §7.2 迁移桥三条件）：
 * 桥 MUST 把后端错误补全为 ErrorInfo（code / grpc / retryable / retry_after_ms / fix_hint / details），
 * 不允许裸 grpc-message 文本或 500 分叉。
 *
 * <p>映射表：
 * <ul>
 *   <li>{@code RpcException.isTimeout()} → {@code DUBBOX_UNAVAILABLE}（14/503，retryable=true）</li>
 *   <li>{@code RpcException.isBiz()}（业务方法抛出的异常）→ {@code DUBBOX_INTERNAL}（13/500，retryable=false）</li>
 *   <li>其余 {@code RpcException}（无提供者 / 网络 / 序列化）→ {@code DUBBOX_UNAVAILABLE}（retryable=true）</li>
 *   <li>非 Dubbo 异常 → {@code DUBBOX_INTERNAL}（retryable=false）</li>
 * </ul></p>
 */
final class DubboErrors {
    private DubboErrors() { }

    static DubboxException map(Throwable t, String method) {
        Map<String, String> details = new LinkedHashMap<>();
        details.put("backend", "dubbo");
        details.put("method", method);
        if (t instanceof RpcException re) {
            details.put("rpc_code", Integer.toString(re.getCode()));
            if (re.isTimeout()) {
                details.put("cause", "timeout");
                return DubboxException.of("DUBBOX_UNAVAILABLE", "unavailable", 14, 503, true, 100,
                        "Backend Dubbo provider timed out; retry with backoff.", details);
            }
            if (re.isBiz()) {
                details.put("error_class", rootClass(re));
                details.put("cause", "biz");
                return DubboxException.of("DUBBOX_INTERNAL", "internal", 13, 500, false, 0,
                        "Backend Dubbo business error; inspect the provider logs.", details);
            }
            details.put("cause", "transport");
            return DubboxException.of("DUBBOX_UNAVAILABLE", "unavailable", 14, 503, true, 100,
                    "Backend Dubbo provider unavailable; retry with backoff.", details);
        }
        details.put("error_class", rootClass(t));
        details.put("cause", "unknown");
        return DubboxException.of("DUBBOX_INTERNAL", "internal", 13, 500, false, 0,
                "Backend Dubbo call failed; inspect the provider logs.", details);
    }

    private static String rootClass(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) cur = cur.getCause();
        return cur.getClass().getName();
    }
}
