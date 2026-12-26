package dev.dubbox.bridge.triple;

import dev.dubbox.core.DubboxException;
import dev.dubbox.transport.GrpcH2Client;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLContext;

/**
 * 最小 gRPC unary 客户端（仅 JDK HttpClient，HTTP/2 prior-knowledge/h2c 或 TLS+ALPN h2）：
 * 直接对 Dubbo 3.3 Triple 的 gRPC 兼容形态发 unary 调用（{@code content-type: application/grpc+proto}，
 * 5 字节 gRPC 帧，路径 {@code /<package.Service>/<method>}）。
 *
 * <p>错误：Dubbo 3.3 Triple 的错误为 trailers-only（{@code grpc-status}/{@code grpc-message} 在响应头），
 * 由 {@link TripleErrors} 映射为 {@code DUBBOX_*}。限制：JDK HttpClient 不暴露 HTTP/2 trailers，
 * 因此仅按 Dubbo 实测行为从响应头读 grpc-status（E3 与真实 3.3.8 provider 均如此）。</p>
 */
public final class GrpcTripleClient implements AutoCloseable {
    /** 走内核 h2c 轻量客户端（{@link GrpcH2Client}）的最大请求消息字节数（默认流级发送窗口 64 KiB 内）。 */
    static final int LEAN_MAX_REQUEST = 32 * 1024;

    private final HttpClient http;
    private final String baseUri;
    /** 明文 http:// 时的轻量 h2c 客户端（每调用省去 JDK HttpClient 的对象/调度开销）；https:// 为 null（回落 JDK）。 */
    private final GrpcH2Client lean;

    public GrpcTripleClient(String baseUri) {
        this(baseUri, null);
    }

    public GrpcTripleClient(String baseUri, SSLContext sslContext) {
        this.baseUri = baseUri.endsWith("/") ? baseUri.substring(0, baseUri.length() - 1) : baseUri;
        HttpClient.Builder b = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .connectTimeout(Duration.ofSeconds(5));
        if (sslContext != null) b.sslContext(sslContext);
        this.http = b.build();
        // 轻量 h2 客户端：https:// 用 TLS/ALPN h2（带 sslContext → mTLS），http:// 用 h2c
        if (this.baseUri.startsWith("https://") && sslContext != null) {
            URI u = URI.create(this.baseUri);
            this.lean = new GrpcH2Client(u.getHost(), u.getPort() > 0 ? u.getPort() : 443, sslContext);
        } else if (this.baseUri.startsWith("http://")) {
            URI u = URI.create(this.baseUri);
            this.lean = new GrpcH2Client(u.getHost(), u.getPort() > 0 ? u.getPort() : 80);
        } else {
            this.lean = null;
        }
    }

    @Override
    public void close() {
        if (lean != null) lean.close();
    }

    /**
     * 发起一次 unary 调用。
     *
     * @param path         完整 gRPC 路径（{@code /<service>/<method>}）
     * @param requestBytes 已编码的 protobuf 请求消息体
     * @param timeoutMs    grpc-timeout / HttpClient 请求超时（毫秒）
     * @return 已解码的 protobuf 响应消息体（不带 grpc 帧）
     */
    public byte[] call(String path, byte[] requestBytes, long timeoutMs) {
        String p = path.startsWith("/") ? path : "/" + path;
        long t = Math.max(1, timeoutMs);
        if (lean != null && requestBytes.length <= LEAN_MAX_REQUEST) {
            return callLean(p, requestBytes, t);
        }
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUri + p))
                .timeout(Duration.ofMillis(t))
                .header("content-type", "application/grpc+proto")
                .header("te", "trailers")
                .header("grpc-timeout", t + "m")
                .POST(HttpRequest.BodyPublishers.ofByteArray(frame(requestBytes)))
                .build();
        HttpResponse<byte[]> resp;
        try {
            resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        } catch (HttpTimeoutException e) {
            throw TripleErrors.timeout(p, t);
        } catch (IOException e) {
            throw TripleErrors.transport(p, e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : ": " + e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw DubboxException.of("DUBBOX_INTERNAL", "cancelled", 1, 499, false, 0,
                    "Call interrupted.", TripleErrors.details(p, -1, null));
        }
        Optional<String> gs = resp.headers().firstValue("grpc-status");
        if (gs.isPresent()) {
            int code = parseGrpcStatus(gs.get());
            if (code != 0) {
                String msg = percentDecode(resp.headers().firstValue("grpc-message").orElse(""));
                throw TripleErrors.mapStatus(code, msg, p);
            }
        }
        if (resp.statusCode() != 200) {
            throw TripleErrors.transport(p, "http_status=" + resp.statusCode());
        }
        return unframe(p, resp.body());
    }

    private byte[] callLean(String path, byte[] requestBytes, long timeoutMs) {
        GrpcH2Client.Response r;
        try {
            r = lean.call(path, requestBytes, timeoutMs);
        } catch (TimeoutException e) {
            throw TripleErrors.timeout(path, timeoutMs);
        } catch (IOException e) {
            throw TripleErrors.transport(path, e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : ": " + e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw DubboxException.of("DUBBOX_INTERNAL", "cancelled", 1, 499, false, 0,
                    "Call interrupted.", TripleErrors.details(path, -1, null));
        }
        String gs = r.headers().get("grpc-status");
        if (gs != null) {
            int code = parseGrpcStatus(gs);
            if (code != 0) {
                String msg = percentDecode(r.headers().getOrDefault("grpc-message", ""));
                throw TripleErrors.mapStatus(code, msg, path);
            }
        }
        if (r.httpStatus() != 200) {
            throw TripleErrors.transport(path, "http_status=" + r.httpStatus());
        }
        return unframe(path, r.body());
    }

    private static byte[] frame(byte[] message) {
        byte[] f = new byte[5 + message.length];
        f[1] = (byte) (message.length >>> 24);
        f[2] = (byte) (message.length >>> 16);
        f[3] = (byte) (message.length >>> 8);
        f[4] = (byte) message.length;
        System.arraycopy(message, 0, f, 5, message.length);
        return f;
    }

    private static byte[] unframe(String path, byte[] body) {
        if (body == null || body.length == 0) {
            throw TripleErrors.badResponse(path, "empty response body without grpc-status");
        }
        int off = 0;
        byte[] first = null;
        while (off < body.length) {
            if (off + 5 > body.length) {
                throw TripleErrors.badResponse(path, "truncated gRPC frame header at offset " + off);
            }
            int compressed = body[off] & 0xFF;
            if (compressed != 0) {
                throw TripleErrors.badResponse(path, "compressed response flag=" + compressed + " not supported");
            }
            int len = ((body[off + 1] & 0xFF) << 24) | ((body[off + 2] & 0xFF) << 16)
                    | ((body[off + 3] & 0xFF) << 8) | (body[off + 4] & 0xFF);
            if (len < 0 || off + 5 + len > body.length) {
                throw TripleErrors.badResponse(path, "invalid gRPC frame length " + len + " at offset " + off);
            }
            if (first == null) first = Arrays.copyOfRange(body, off + 5, off + 5 + len);
            off += 5 + len;
        }
        return first == null ? new byte[0] : first;
    }

    /** spec §4.4 同口径容错读取：1–3 位十进制数字且 ≤16，否则 unknown(2)。 */
    static int parseGrpcStatus(String raw) {
        if (raw == null) return 0;
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 3) return 2;
        int v = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return 2;
            v = v * 10 + (c - '0');
        }
        return v <= 16 ? v : 2;
    }

    /** gRPC 规范的 grpc-message 百分号编码（如 {@code unimplemented%20method:nope}）→ UTF-8 文本。 */
    static String percentDecode(String s) {
        if (s == null || s.indexOf('%') < 0) return s == null ? "" : s;
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            byte[] b = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            out.write(b, 0, b.length);
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}