package dev.dubbox.coldstart;

import dev.dubbox.transport.H2Server;
import dev.dubbox.transport.Pem;
import java.net.Socket;
import javax.net.ssl.SSLContext;

/**
 * ROADMAP 主题 10：冷启动 / 体积 / 内存 度量用最小 Dubbox 服务（mTLS H2Server + Echo 端点）。
 * 用法：{@code ColdStartServer <port> <certDir> [lifeMs]}；就绪后打印 {@code {"ready_ms":<in-process>}}；
 * lifeMs>0 时到点自行 {@code System.exit(0)}（便于 /usr/bin/time -l 输出 max RSS）。
 */
public final class ColdStartServer {
    public static final String HASH = "f68924144f6a6112383e0e3287dfb9452a591fde4f20353684e325eebef359cc";

    private ColdStartServer() { }

    public static void main(String[] args) throws Exception {
        long t0 = System.nanoTime();
        int port = Integer.parseInt(args[0]);
        String certDir = args[1];
        long lifeMs = args.length > 2 ? Long.parseLong(args[2]) : 0;
        SSLContext ctx = Pem.context(certDir + "/server.pem", certDir + "/server.key", certDir + "/ca.pem");
        H2Server server = new H2Server(port, HASH, ctx);
        server.register("dubbox.bench.v1.Bench/Echo", (c, b) -> b);
        Thread t = new Thread(() -> {
            try {
                server.start();
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
        t.setDaemon(true);
        t.start();
        long deadline = System.currentTimeMillis() + 10_000;
        while (true) {
            try (Socket s = new Socket("127.0.0.1", port)) {
                break;
            } catch (Exception e) {
                if (System.currentTimeMillis() > deadline) throw new IllegalStateException("server not ready in 10s");
                Thread.sleep(1);
            }
        }
        long readyMs = (System.nanoTime() - t0) / 1_000_000;
        System.out.println("{\"ready_ms\":" + readyMs + "}");
        System.out.flush();
        if (lifeMs > 0) {
            Thread timer = new Thread(() -> {
                try {
                    Thread.sleep(lifeMs);
                } catch (InterruptedException ignored) {
                }
                System.exit(0);
            });
            timer.setDaemon(true);
            timer.start();
        }
        Thread.currentThread().join();
    }
}