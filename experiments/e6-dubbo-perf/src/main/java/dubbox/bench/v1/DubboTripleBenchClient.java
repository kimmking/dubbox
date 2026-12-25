package dubbox.bench.v1;

import com.google.protobuf.ByteString;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.SslConfig;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.HashMap;

/**
 * E6：Dubbo 3.3 branch Triple 消费端基准（与 KernelBench 同口径）：
 * 预热 3000 次 → sequential 20000 次 → concurrent8（8 线程 × 3000 次）。
 * 参数：<port> [seqN=20000] [concThreads=8] [concPerThread=3000] [payloadBytes=64] [host=127.0.0.1] [warmupN=3000]。
 * -Dssl=true -DcertDir=... 启用 mTLS（与 DubboTripleBenchServer 一致）。
 */
public final class DubboTripleBenchClient {
    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        int seqN = args.length > 1 ? Integer.parseInt(args[1]) : 20000;
        int concThreads = args.length > 2 ? Integer.parseInt(args[2]) : 8;
        int concPerThread = args.length > 3 ? Integer.parseInt(args[3]) : 3000;
        int payloadBytes = args.length > 4 ? Integer.parseInt(args[4]) : 64;
        String host = args.length > 5 ? args[5] : System.getProperty("e6.host", "127.0.0.1");
        boolean ssl = Boolean.getBoolean("ssl") || Boolean.getBoolean("e6.ssl");
        String certDir = System.getProperty("certDir", System.getProperty("e6.certDir", "/root/dubbox-p3/certs"));
        int warmupN = args.length > 6 ? Integer.parseInt(args[6]) : 3000;

        ReferenceConfig<EchoService> ref = new ReferenceConfig<>();
        ref.setInterface(EchoService.class);
        ref.setUrl("tri://" + host + ":" + port + (ssl ? "?ssl-enabled=true" : ""));
        ref.setTimeout(5000);
        ref.setRetries(0);
        DubboBootstrap bootstrap = DubboBootstrap.getInstance();
        bootstrap.application(appConfig("e6-dubbo-triple-bench-client"));
        if (ssl) {
            // ROADMAP 主题 4：Triple 客户端 TLS（URL 参数 ssl-enabled → https scheme），与 Dubbox mTLS 同口径
            java.util.Map<String, String> params = new HashMap<>();
            params.put("ssl-enabled", "true");
            ref.setParameters(params);
            bootstrap.ssl(DubboTripleBenchServer.sslConfig(certDir));
        }
        bootstrap.reference(ref).start();
        System.err.println("client ssl=" + ssl);
        if (Boolean.getBoolean("e6.debug")) {
            System.err.println("ref url=" + ref.getUrl() + " params=" + ref.getParameters());
        }
        EchoService svc = ref.get();
        if (svc == null) {
            throw new IllegalStateException("no EchoService proxy");
        }

        byte[] raw = new byte[payloadBytes];
        for (int i = 0; i < raw.length; i++) raw[i] = (byte) i;
        final EchoRequest req = EchoRequest.newBuilder().setPayload(ByteString.copyFrom(raw)).build();

        // 预热（默认 3000 次，与 KernelBench 一致；高 RTT 档由脚本调低）
        for (int i = 0; i < warmupN; i++) {
            EchoReply r = svc.echo(req);
            if (r.getPayload().size() != payloadBytes) throw new IllegalStateException("bad reply");
        }

        List<Long> seq = new ArrayList<>(seqN);
        for (int i = 0; i < seqN; i++) {
            long s = System.nanoTime();
            svc.echo(req);
            seq.add(System.nanoTime() - s);
        }
        printStats("sequential", seq, payloadBytes);

        List<Long> conc = Collections.synchronizedList(new ArrayList<>(concThreads * concPerThread));
        ExecutorService pool = Executors.newFixedThreadPool(concThreads);
        CountDownLatch done = new CountDownLatch(concThreads);
        AtomicReference<Throwable> err = new AtomicReference<>();
        for (int t = 0; t < concThreads; t++) {
            pool.submit(() -> {
                try {
                    for (int i = 0; i < concPerThread; i++) {
                        long s = System.nanoTime();
                        svc.echo(req);
                        conc.add(System.nanoTime() - s);
                    }
                } catch (Throwable e) {
                    err.compareAndSet(null, e);
                } finally {
                    done.countDown();
                }
            });
        }
        done.await();
        pool.shutdown();
        if (err.get() != null) throw new RuntimeException(err.get());
        printStats("concurrent8", conc, payloadBytes);
        bootstrap.destroy();
    }

    private static void printStats(String scenario, List<Long> ns, int payloadBytes) {
        long[] a = new long[ns.size()];
        for (int i = 0; i < a.length; i++) a[i] = ns.get(i);
        java.util.Arrays.sort(a);
        double mean = 0;
        for (long v : a) mean += v / 1000.0;
        mean /= a.length;
        System.out.printf(
                "{\"scenario\":\"%s\",\"payload_bytes\":%d,\"n\":%d,\"errors\":0,\"mean_us\":%.1f,\"p50_us\":%.1f,\"p99_us\":%.1f,\"rps\":%d}%n",
                scenario, payloadBytes, a.length, mean, a[a.length / 2] / 1000.0,
                a[(int) Math.min(a.length - 1, Math.ceil(a.length * 0.99) - 1)] / 1000.0,
                (long) (a.length / (mean * a.length / 1_000_000.0)));
    }

    private static ApplicationConfig appConfig(String name) {
        ApplicationConfig app = new ApplicationConfig(name);
        app.setQosEnable(false);
        return app;
    }
}
