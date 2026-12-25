package dev.dubbox.transport.h3;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Dubbox/1 规范 0.6 附录 A（资料性）HTTP/3 映射契约。
 *
 * <p>本类把附录 A 中已冻结的常量与头字段规则固化为可执行契约，供未来 h3 实现与跨语言对拍复用；
 * 它<b>不</b>实现 QUIC/QPACK，也不改变 HTTP/2 主路径（{@code dubbox-transport-http}）。
 * 附录 A 明确 0.6 不纳入 conformance 夹具。</p>
 */
public final class H3Mapping {
    public static final String ALPN = "h3";
    public static final String DRAFT_ALPN = "h3-29";
    public static final int MAX_FIELD_SECTION_SIZE = 16384;
    public static final int INITIAL_MAX_STREAMS_BIDI = 100;
    /** RFC 9114 §8.1：过载时连接错误码 H3_EXCESSIVE_LOAD（对应 HTTP/2 ENHANCE_YOUR_CALM）。 */
    public static final long H3_EXCESSIVE_LOAD = 0x0102L;
    /** gRPC 兼容形态在 HTTP/3 上仍恒 200（附录 A 第 3 条，与 §4.4 一致）。 */
    public static final int GRPC_FORM_HTTP_STATUS = 200;
    /** 0-RTT 写请求必须携带幂等键（附录 A 第 4 条 / §6.1）。 */
    public static final String IDEMPOTENCY_KEY_HEADER = "dubbox-idempotency-key";
    /** 幂等重放命中时的响应头（§6.1，HTTP/3 沿用）。 */
    public static final String IDEMPOTENT_REPLAY_HEADER = "dubbox-idempotent-replay";

    private static final Set<String> PSEUDO = Set.of(":method", ":scheme", ":authority", ":path", ":status");
    private static final Set<String> FORBIDDEN = Set.of(
            "connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade");

    private H3Mapping() {}

    /** 0.6 仅冻结映射契约；真实 QUIC/QPACK 传输尚未实现。 */
    public static boolean implemented() {
        return false;
    }

    public static boolean isAllowedPseudoHeader(String name) {
        return PSEUDO.contains(name);
    }

    public static boolean isForbiddenConnectionHeader(String name) {
        return FORBIDDEN.contains(name);
    }

    /** RFC 9114 §4.2：HTTP/3 头字段名必须全小写且为合法 HTTP token。 */
    public static boolean isLowercaseToken(String name) {
        if (name == null || name.isEmpty()) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean token = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
            if (!token) return false;
        }
        return true;
    }

    /** 校验 HTTP/3 请求头（不含 QPACK 解码）；违例返回错误原因，合法返回 {@code null}。 */
    public static String validateRequestHeaders(Map<String, String> headers) {
        int pseudo = 0;
        boolean regular = false;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            String name = e.getKey();
            String value = e.getValue();
            if (value == null) return "null value for " + name;
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c == '\r' || c == '\n' || c == '\0') return "control char in " + name;
            }
            if (name.startsWith(":")) {
                if (regular) return "pseudo-header after regular header: " + name;
                if (!isAllowedPseudoHeader(name) || name.equals(":status")) {
                    return "forbidden pseudo-header: " + name;
                }
                pseudo++;
            } else {
                regular = true;
                if (!isLowercaseToken(name)) return "invalid lowercase token: " + name;
                if (isForbiddenConnectionHeader(name)) return "connection-specific header: " + name;
                if (name.equals("te") && !"trailers".equals(value)) return "te only permits trailers";
            }
        }
        if (pseudo < 3) return "missing required pseudo-headers";
        if (headers.size() > MAX_FIELD_SECTION_SIZE / 64) return "header field section too large";
        return null;
    }

    /** 0-RTT 重放安全检查：写方法在 0-RTT 中必须携带 dubbox-idempotency-key。 */
    public static boolean zeroRttWriteAllowed(boolean methodKindWrite, Map<String, String> headers) {
        return !methodKindWrite || (headers.get("dubbox-idempotency-key") != null
                && !headers.get("dubbox-idempotency-key").isBlank());
    }

    public static String lowercase(String headerName) {
        return headerName.toLowerCase(Locale.ROOT);
    }
}
