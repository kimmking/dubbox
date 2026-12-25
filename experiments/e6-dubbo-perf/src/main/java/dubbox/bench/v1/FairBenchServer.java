package dubbox.bench.v1;

import dev.dubbox.transport.H2Server;
import javax.net.ssl.SSLContext;

/**
 * P4 公平基准：独立 Dubbox H2Server（与 KernelBench 同契约/同 Echo 实现）。
 * 用法：java -cp ... dubbox.bench.v1.FairBenchServer <port> <tls|plain> [cert] [key] [ca]
 * 输出 READY JSON 后阻塞等待（由外部脚本 kill）。
 */
public final class FairBenchServer {
    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        boolean tls = "tls".equals(args[1]);
        SSLContext ctx = tls ? PemContext.load(args[2], args[3], args[4]) : null;
        H2Server server = new H2Server(port, KernelBenchHash.HASH, ctx);
        server.register("dubbox.bench.v1.Bench/Echo", (c, body) -> body);
        long t0 = System.nanoTime();
        server.start();
        System.out.printf("{\"ready\":1,\"port\":%d,\"tls\":%s,\"startup_ms\":%.1f}%n",
                port, tls, (System.nanoTime() - t0) / 1e6);
        System.out.flush();
        Thread.currentThread().join();
    }
}
