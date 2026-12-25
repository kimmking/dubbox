package dev.dubbox.coldstart;

import dev.dubbox.core.Request;
import dev.dubbox.core.Response;
import dev.dubbox.transport.HttpClientTransport;
import dev.dubbox.transport.Pem;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SSLContext;

/**
 * ROADMAP 主题 10 客户端（JVM，所有形态共用同一客户端）：mTLS HttpClientTransport 调 Echo。
 * 用法：{@code ColdStartClient <port> <certDir> <payloadBytes> <seqN> <warmup>}；
 * 输出 JSONL：{@code {"payload":...,"n":...,"mean_us":...,"p50_us":...,"p99_us":...}}。
 */
public final class ColdStartClient {
    private static final String HASH = ColdStartServer.HASH;

    private ColdStartClient() { }

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        String certDir = args[1];
        int payloadBytes = Integer.parseInt(args[2]);
        int seqN = args.length > 3 ? Integer.parseInt(args[3]) : 2000;
        int warmup = args.length > 4 ? Integer.parseInt(args[4]) : 2000;

        SSLContext clientCtx = Pem.context(certDir + "/client.pem", certDir + "/client.key", certDir + "/ca.pem");
        HttpClientTransport client = new HttpClientTransport("https://127.0.0.1:" + port, clientCtx);
        byte[] body = body(payloadBytes);
        long deadline = System.currentTimeMillis() + 3_600_000;
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("dubbox-version", "1");
        headers.put("dubbox-schema-hash", HASH);
        headers.put("dubbox-deadline", Long.toString(deadline));
        Request req = new Request("/dubbox.bench.v1.Bench/Echo", headers, body);

        for (int i = 0; i < warmup; i++) {
            Response r = client.send(req);
            if (!r.ok()) throw new IllegalStateException("warmup failed: " + r.grpc());
        }
        List<Long> lat = new ArrayList<>(seqN);
        for (int i = 0; i < seqN; i++) {
            long t0 = System.nanoTime();
            Response r = client.send(req);
            long dt = System.nanoTime() - t0;
            if (!r.ok()) throw new IllegalStateException("call failed: " + r.grpc());
            lat.add(dt);
        }
        long[] a = new long[lat.size()];
        for (int i = 0; i < a.length; i++) a[i] = lat.get(i);
        java.util.Arrays.sort(a);
        double mean = 0;
        for (long v : a) mean += v / 1000.0;
        mean /= a.length;
        System.out.printf("{\"payload\":%d,\"n\":%d,\"mean_us\":%.1f,\"p50_us\":%d,\"p99_us\":%d}%n",
                payloadBytes, a.length, mean, a[a.length / 2] / 1000,
                a[(int) Math.min(a.length - 1, Math.ceil(a.length * 0.99) - 1)] / 1000);
    }

    /** 与 KernelBench 同口径的 protobuf 请求体：field1 int32=1, field2 bytes payload。 */
    static byte[] body(int payloadBytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8 + payloadBytes);
        out.write(0x08);
        out.write(0x01);
        out.write(0x12);
        int v = payloadBytes;
        while (true) {
            int b = v & 0x7f;
            v >>>= 7;
            if (v != 0) out.write(b | 0x80);
            else {
                out.write(b);
                break;
            }
        }
        byte[] p = new byte[payloadBytes];
        for (int i = 0; i < p.length; i++) p[i] = (byte) i;
        out.write(p, 0, p.length);
        return out.toByteArray();
    }
}