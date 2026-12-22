package dubbox.bench;

import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/**
 * 冷启动分段诊断：把 java.net.http.HttpClient 首次 send 的延迟拆开，
 * 与「裸 TCP connect」和「SSLSocket mTLS 握手」对照，定位 40 ms 级延迟发生在哪一段。
 *
 * 每轮输出一行 JSONL：
 *   tcp_ms            裸 TCP connect + close（127.0.0.1，不含 TLS）
 *   tls_ms            SSLSocket TCP + TLS1.3 mTLS 握手 + close（同一 JVM 逐轮重连）
 *   hc_first_ms       新 HttpClient 实例的第一次 send（含连接建立 + 首请求）
 *   hc_second_ms      同实例第二次 send（复用已建立的 HTTP/2 连接）
 *
 * 配合 -Djdk.internal.httpclient.debug=true 可在 stderr 看到 HttpClient 内部时间线。
 */
public final class ColdStartProbe {

    static final String HASH = "f68924144f6a6112383e0e3287dfb9452a591fde4f20353684e325eebef359cc";
    static final byte[] REQ = BenchClient.protobufMessage();

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        String cert = args[1], key = args[2], ca = args[3];
        int rounds = args.length > 4 ? Integer.parseInt(args[4]) : 10;
        SSLContext ctx = Pem.context(cert, key, ca);
        List<String> lines = new ArrayList<>();

        for (int i = 0; i < rounds; i++) {
            double tcp = timeTcp(port);
            double tls = timeTls(ctx, port);
            long t0 = System.nanoTime();
            HttpClient c = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_2)
                    .sslContext(ctx)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
            double buildMs = (System.nanoTime() - t0) / 1e6;
            t0 = System.nanoTime();
            HttpResponse<byte[]> r1 = c.send(request(port), HttpResponse.BodyHandlers.ofByteArray());
            double firstMs = (System.nanoTime() - t0) / 1e6;
            check(r1);
            t0 = System.nanoTime();
            HttpResponse<byte[]> r2 = c.send(request(port), HttpResponse.BodyHandlers.ofByteArray());
            double secondMs = (System.nanoTime() - t0) / 1e6;
            check(r2);
            lines.add(String.format(Locale.ROOT,
                    "{\"round\":%d,\"tcp_ms\":%.3f,\"tls_ms\":%.3f,\"hc_build_ms\":%.3f,\"hc_first_ms\":%.3f,\"hc_second_ms\":%.3f,\"first_minus_tls_tcp_ms\":%.3f}",
                    i, tcp, tls, buildMs, firstMs, secondMs, firstMs - tls));
            System.out.println(lines.get(lines.size() - 1));
        }
        java.nio.file.Files.write(java.nio.file.Path.of(args.length > 5 ? args[5] : "results/probe.jsonl"), lines);
        System.exit(0);
    }

    static double timeTcp(int port) throws Exception {
        long t0 = System.nanoTime();
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.getOutputStream().write(0); // 触发一次写，确保连接完全建立
        } catch (Exception ignored) {
            // 服务端可能因非法 preface 关闭连接，连接本身已计时
        }
        return (System.nanoTime() - t0) / 1e6;
    }

    static double timeTls(SSLContext ctx, int port) throws Exception {
        long t0 = System.nanoTime();
        try (SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket("127.0.0.1", port)) {
            s.setSoTimeout(3000);
            s.startHandshake();
        } catch (Exception ignored) {
            // 握手后无合法 preface 可能被服务端关闭，握手本身已计时
        }
        return (System.nanoTime() - t0) / 1e6;
    }

    static HttpRequest request(int port) {
        return HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port + "/dubbox/bench.v1.Bench/Echo"))
                .version(HttpClient.Version.HTTP_2)
                .timeout(Duration.ofSeconds(5))
                .header("dubbox-version", "1")
                .header("dubbox-deadline", String.valueOf(System.currentTimeMillis() + 3_600_000L))
                .header("dubbox-schema-hash", HASH)
                .header("dubbox-tenant", "acme")
                .header("content-type", "application/dubbox+proto")
                .POST(HttpRequest.BodyPublishers.ofByteArray(REQ))
                .build();
    }

    static void check(HttpResponse<byte[]> resp) {
        if (resp.statusCode() != 200 || !Arrays.equals(resp.body(), REQ)) {
            throw new IllegalStateException("bad response status=" + resp.statusCode());
        }
    }
}
