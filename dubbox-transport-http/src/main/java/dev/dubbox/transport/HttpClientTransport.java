package dev.dubbox.transport;

import dev.dubbox.core.CallContext;
import dev.dubbox.core.Client;
import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Request;
import dev.dubbox.core.Response;
import dev.dubbox.core.StreamClient;
import dev.dubbox.core.Transport;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * JDK HttpClient（HTTP/2 prior-knowledge）传输：信封头直写，deadline → 请求超时。
 * 错误以 trailers-only 承载：响应头带 {@code grpc-status} 时抛 {@link DubboxException}。
 *
 * <p>P0.2（2026-12-22）：按线程绑定的小连接池（默认 4 条 HTTP/2 连接，{@code -Ddubbox.http.pool=N}，
 * 1 = 纯单连接多路复用）+ 预构建 HttpRequest 快路径。实测 JDK HttpClient 单连接 8 路并发
 * p99 300–370µs（JDK 内部单连接多路复用瓶颈），4 条连接降到 264–277µs（≤ grpc-java 同轮 +10%）。
 */
public final class HttpClientTransport implements Transport, Client, StreamClient {
    private final HttpClient[] pool;
    private final String baseUri;
    private final javax.net.ssl.SSLContext sslContext;
    private static final java.util.concurrent.atomic.AtomicInteger NEXT = new java.util.concurrent.atomic.AtomicInteger();
    // 每线程绑定池中一条连接（线程内多次调用复用同一连接，保持 HTTP/2 多路复用语义）
    private final ThreadLocal<HttpClient> bound;

    public HttpClientTransport(String baseUri) {
        this(baseUri, null);
    }

    /** TLS 模式：HttpClient 经 ALPN 协商 h2（E2 证明的链路）。 */
    public HttpClientTransport(String baseUri, javax.net.ssl.SSLContext sslContext) {
        this.baseUri = baseUri.endsWith("/") ? baseUri.substring(0, baseUri.length() - 1) : baseUri;
        this.sslContext = sslContext;
        int poolSize = Math.max(1, Integer.getInteger("dubbox.http.pool", 4));
        this.pool = new HttpClient[poolSize];
        for (int i = 0; i < poolSize; i++) {
            HttpClient.Builder b = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_2)
                    .connectTimeout(Duration.ofSeconds(5));
            if (sslContext != null) b.sslContext(sslContext);
            this.pool[i] = b.build();
        }
        this.bound = ThreadLocal.withInitial(() -> pool[Math.floorMod(NEXT.getAndIncrement(), pool.length)]);
    }

    // 预构建 HttpRequest 快路径：调用方复用同一 Request 实例（同一 headers/body 引用）时跳过 URI/头校验/Builder 重建。
    // 语义约定：Request 视为不可变；若就地修改 headers/body，必须新建 Request 实例（否则命中旧模板）。
    private final ThreadLocal<Request> cachedRequest = new ThreadLocal<>();
    private final ThreadLocal<HttpRequest> cachedHttpRequest = new ThreadLocal<>();

    /** 建立客户端流式调用（client-stream / server-stream / full-duplex），与 Go/TS ClientStream 对等。 */
    @Override
    public dev.dubbox.core.ClientStream newStream(String method, Map<String, String> headers) throws DubboxException {
        return new H2ClientStream(baseUri, sslContext, method, headers);
    }

    @Override
    public Response send(Request request) {
        HttpClient http = bound.get();
        HttpRequest httpRequest;
        if (cachedRequest.get() == request && cachedHttpRequest.get() != null) {
            httpRequest = cachedHttpRequest.get();
        } else {
            validateHeaderValues(request.headers());
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUri + request.method()))
                    .timeout(requestTimeout(request))
                    .header("content-type", "application/dubbox+proto");
            request.headers().forEach(b::header);
            httpRequest = b.POST(HttpRequest.BodyPublishers.ofByteArray(request.body())).build();
            cachedRequest.set(request);
            cachedHttpRequest.set(httpRequest);
        }
        HttpResponse<byte[]> resp;
        try {
            resp = http.send(httpRequest, BYTE_ARRAY);
        } catch (java.net.http.HttpTimeoutException e) {
            long deadline = deadlineOf(request);
            if (deadline > 0 && System.currentTimeMillis() >= deadline) {
                throw DubboxException.deadlineExpired(deadline);
            }
            throw DubboxException.unavailable(request.method());
        } catch (IOException e) {
            throw DubboxException.unavailable(request.method());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw DubboxException.of("DUBBOX_INTERNAL", "cancelled", 1, 499, false, 0,
                    "Call interrupted.", Map.of());
        }
        // 快路径：成功响应只取 grpc-status（trailers-only 错误才解析全部头）
        String grpcStatus = resp.headers().firstValue("grpc-status").orElse(null);
        if (grpcStatus == null) {
            return new Response(resp.statusCode(), "ok", 0, Map.of(), resp.body());
        }
        // spec §4.4 容错读取：非法 grpc-status → unknown(2)，不抛 NumberFormatException
        int grpcCode = parseGrpcStatus(grpcStatus);
        if (grpcCode == 0) {
            return new Response(resp.statusCode(), "ok", 0, Map.of(), resp.body());
        }
        Map<String, String> headers = new LinkedHashMap<>();
        resp.headers().map().forEach((k, v) -> headers.put(k.toLowerCase(), String.join(", ", v)));
        throw wireError(grpcCode, headers);
    }

    /**
     * spec §4.4 容错读取（三语言同口径，wire_fuzz differential 校验）：
     * grpc-status 去前后空白后必须是 1–3 位十进制数字且 ≤16，否则 → 2（unknown）。
     * 缺失由调用方判为成功（trailers-only 语义）。
     */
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

    /** 非负十进制整数（允许前后空白），否则 0；负数/溢出/垃圾 → 0（spec §4.4 容错读取）。 */
    static long parseRetryAfterMs(String raw) {
        if (raw == null) return 0;
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 18) return 0;
        long v = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return 0;
            v = v * 10 + (c - '0');
        }
        return v;
    }

    /**
     * 响应头（已小写）→ 结构化错误（spec §4.4 容错读取）：缺省 code=DUBBOX_INTERNAL、
     * retryable 严格等于 "true"、retry_after_ms 非法即 0、grpc-message 缺省 "error"、
     * details 取 {@code dubbox-error-details-*} 去前缀（多值以 ", " 合并）。
     */
    static DubboxException wireError(int grpcCode, Map<String, String> headers) {
        String code = headers.get("dubbox-error-code");
        if (code == null || code.isEmpty()) code = "DUBBOX_INTERNAL";
        Map<String, String> details = new LinkedHashMap<>();
        headers.forEach((k, v) -> {
            if (k.startsWith("dubbox-error-details-")) {
                details.put(k.substring("dubbox-error-details-".length()), v);
            }
        });
        String hint = headers.get("grpc-message");
        if (hint == null || hint.isEmpty()) hint = "error";
        return DubboxException.of(code, grpcName(grpcCode), grpcCode,
                httpStatusFor(code, grpcCode),
                "true".equals(headers.get("dubbox-error-retryable")),
                parseRetryAfterMs(headers.get("dubbox-error-retry-after-ms")),
                hint, details);
    }

    /** RFC 9113 §8.2.1：HTTP/2 字段值限可见 ASCII（与 HTAB）；三语言 SDK 同口径拒绝控制字符与非 ASCII。 */
    static void validateHeaderValues(Map<String, String> headers) {
        for (String value : headers.values()) {
            if (value == null) continue;
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c == '\r' || c == '\n' || c == '\0' || c > 0x7e || (c < 0x20 && c != '\t')) {
                    throw new IllegalArgumentException("invalid HTTP/2 header value (non-ASCII or control char)");
                }
            }
        }
    }

    /**
     * 自定义 byte[] 响应订阅器（P3-1）：服务端带 content-length 时按声明长度一次分配精确数组，
     * 在 onNext 直接把各 ByteBuffer 拷入目标数组；不再走 JDK 内置 ByteArraySubscriber 的
     * ArrayList<ByteBuffer> 收集 + onComplete join 二次拷贝。无 content-length 时退化为倍增增长。
     */
    private static final HttpResponse.BodyHandler<byte[]> BYTE_ARRAY = info -> new HttpResponse.BodySubscriber<byte[]>() {
        private byte[] dst;
        private int len;
        private final java.util.concurrent.CompletableFuture<byte[]> cf = new java.util.concurrent.CompletableFuture<>();

        @Override public void onSubscribe(java.util.concurrent.Flow.Subscription s) { s.request(Long.MAX_VALUE); }

        @Override public void onNext(java.util.List<java.nio.ByteBuffer> items) {
            if (dst == null) {
                int declared = -1;
                var cl = info.headers().firstValue("content-length");
                if (cl.isPresent()) {
                    try { declared = Integer.parseInt(cl.get().trim()); } catch (NumberFormatException ignored) { }
                }
                dst = new byte[declared > 0 ? declared : 16384];
            }
            for (int i = 0, sz = items.size(); i < sz; i++) {
                java.nio.ByteBuffer bb = items.get(i);
                int n = bb.remaining();
                if (len + n > dst.length) dst = java.util.Arrays.copyOf(dst, Math.max(len + n, dst.length * 2));
                bb.get(dst, len, n);
                len += n;
            }
        }

        @Override public void onError(Throwable t) { cf.completeExceptionally(t); }
        @Override public void onComplete() {
            if (dst == null) cf.complete(new byte[0]);
            else cf.complete(len == dst.length ? dst : java.util.Arrays.copyOf(dst, len));
        }
        @Override public java.util.concurrent.CompletionStage<byte[]> getBody() { return cf; }
    };

    /** spec §4.2：同一 gRPC 码 8 下，消息过大 413、限流/预算 429，按 reason 区分。 */
    private static int httpStatusFor(String code, int grpcCode) {
        if ("DUBBOX_MESSAGE_TOO_LARGE".equals(code)) return 413;
        return grpcHttpStatus(grpcCode);
    }

    private static long deadlineOf(Request request) {
        String dl = request.headers().get("dubbox-deadline");
        if (dl == null) return 0;
        try { return Long.parseLong(dl); } catch (NumberFormatException e) { return 0; }
    }

    private static Duration requestTimeout(Request request) {
        long deadline = deadlineOf(request);
        if (deadline <= 0) return Duration.ofSeconds(10);
        long remaining = deadline - System.currentTimeMillis();
        return Duration.ofMillis(Math.max(1, Math.min(remaining, 600_000)));
    }

    /** spec/dubbox-1.md §4.1：gRPC 码 → HTTP 状态映射。 */
    private static int grpcHttpStatus(int code) {
        return switch (code) {
            case 0 -> 200;
            case 1 -> 499;
            case 2 -> 500;
            case 3 -> 400;
            case 4 -> 504;
            case 5 -> 404;
            case 6 -> 409;
            case 7 -> 403;
            case 8 -> 429;
            case 9 -> 400;
            case 10 -> 409;
            case 11 -> 400;
            case 12 -> 501;
            case 13 -> 500;
            case 14 -> 503;
            case 15 -> 500;
            case 16 -> 401;
            default -> 500;
        };
    }

    private static String grpcName(int code) {
        return switch (code) {
            case 0 -> "ok";
            case 1 -> "cancelled";
            case 2 -> "unknown";
            case 3 -> "invalid_argument";
            case 4 -> "deadline_exceeded";
            case 5 -> "not_found";
            case 6 -> "already_exists";
            case 7 -> "permission_denied";
            case 8 -> "resource_exhausted";
            case 9 -> "failed_precondition";
            case 10 -> "aborted";
            case 11 -> "out_of_range";
            case 12 -> "unimplemented";
            case 13 -> "internal";
            case 14 -> "unavailable";
            case 15 -> "data_loss";
            case 16 -> "unauthenticated";
            default -> "unknown";
        };
    }

    @Override
    public byte[] call(String method, CallContext context, byte[] body) {
        Map<String, String> headers = new LinkedHashMap<>(context.toHeaders());
        // deadline → 请求超时（剩余时间）
        long remaining = context.deadlineMs() - System.currentTimeMillis();
        if (remaining <= 0) throw DubboxException.deadlineExpired(context.deadlineMs());
        Response resp = send(new Request("/" + method, headers, body));
        return resp.body();
    }
}
