package dev.dubbox.transport;

import dev.dubbox.core.CallContext;
import dev.dubbox.core.Client;
import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Request;
import dev.dubbox.core.Response;
import dev.dubbox.core.StreamClient;
import dev.dubbox.core.Transport;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 主题 14：以直连 {@link H2TlsClient} 实现的 {@link Transport}/{@link Client}/{@link StreamClient}，
 * 与 {@link HttpClientTransport} 语义对齐（信封头、错误体解析、deadline），但绕开 JDK HttpClient：
 * <ul>
 *   <li>单连接多路复用（并发 8 路共享一条连接，无需连接池）；</li>
 *   <li>错误体解析复用 {@link HttpClientTransport#wireError} / {@code parseGrpcStatus}（同一口径）；</li>
 *   <li>流式调用沿用 {@code H2ClientStream}（每流独立连接，与 Go/TS 的 {@code ClientStream} 语义对等）。</li>
 * </ul>
 *
 * <p>资源：一个实例保持一条连接（懒建、断线重连）；{@link #close()} 关闭连接。</p>
 */
public final class H2TlsTransport implements Transport, Client, StreamClient, AutoCloseable {
    private final String baseUri;
    private final javax.net.ssl.SSLContext sslContext;
    private final H2TlsClient client;
    private boolean closed;

    public H2TlsTransport(String baseUri) {
        this(baseUri, null);
    }

    /** {@code sslContext != null} → TLS+ALPN h2（mTLS 时含客户端证书）；{@code null} → 明文 h2c prior-knowledge。 */
    public H2TlsTransport(String baseUri, javax.net.ssl.SSLContext sslContext) {
        this(baseUri, sslContext, H2TlsClient.poolSize());
    }

    /** 指定连接池大小的构造（默认 4，与 {@link HttpClientTransport} 同口径；1 = 纯单连接多路复用）。 */
    public H2TlsTransport(String baseUri, javax.net.ssl.SSLContext sslContext, int poolSize) {
        this.baseUri = baseUri.endsWith("/") ? baseUri.substring(0, baseUri.length() - 1) : baseUri;
        this.sslContext = sslContext;
        this.client = new H2TlsClient(this.baseUri, sslContext, poolSize);
    }

    public int connectCount() { return client.connectCount(); }

    /** 预建连接池全部连接（把 TLS 握手移出首波请求窗口；失败不抛、保留懒建连语义）。 */
    public int preConnect() { return client.preConnect(); }

    @Override
    public Response send(Request request) {
        try {
            HttpClientTransport.validateHeaderValues(request.headers());
        } catch (IllegalArgumentException e) {
            throw DubboxException.of("DUBBOX_INTERNAL", "invalid_argument", 3, 400, false, 0,
                    e.getMessage(), Map.of());
        }
        long deadline = deadlineOf(request);
        H2TlsClient.RawResponse r;
        try {
            r = client.send(request, deadline);
        } catch (SocketTimeoutException e) {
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
        String grpcStatus = r.headers().get("grpc-status");
        if (grpcStatus == null) {
            return new Response(r.httpStatus(), "ok", 0, Map.of(), r.body());
        }
        int grpcCode = HttpClientTransport.parseGrpcStatus(grpcStatus);
        if (grpcCode == 0) {
            return new Response(r.httpStatus(), "ok", 0, Map.of(), r.body());
        }
        Map<String, String> headers = new LinkedHashMap<>();
        r.headers().forEach((k, v) -> headers.put(k.toLowerCase(), v));
        throw HttpClientTransport.wireError(grpcCode, headers);
    }

    @Override
    public byte[] call(String method, CallContext context, byte[] body) throws DubboxException {
        Map<String, String> headers = new LinkedHashMap<>(context.toHeaders());
        long remaining = context.deadlineMs() - System.currentTimeMillis();
        if (remaining <= 0) throw DubboxException.deadlineExpired(context.deadlineMs());
        Response resp = send(new Request("/" + method, headers, body));
        return resp.body();
    }

    @Override
    public dev.dubbox.core.ClientStream newStream(String method, Map<String, String> headers)
            throws DubboxException {
        return new H2ClientStream(baseUri, sslContext, method, headers);
    }

    private static long deadlineOf(Request request) {
        String dl = request.headers().get("dubbox-deadline");
        if (dl == null) return 0;
        try {
            return Long.parseLong(dl);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        client.close();
    }
}
