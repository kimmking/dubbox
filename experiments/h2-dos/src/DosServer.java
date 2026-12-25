package dev.dubbox.dos;

import dev.dubbox.core.DuplexStreamHandler;
import dev.dubbox.core.StreamSink;
import dev.dubbox.transport.H2Server;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;

/**
 * ROADMAP 主题 11（HTTP/2 攻击面与资源耗尽）度量用明文 H2Server：
 * Echo（unary，回显请求体）+ SlowDuplex（永不消费入站消息的全双工流，用于测入站队列上限）。
 * 用法：{@code DosServer <port>}；就绪后打印 {@code READY pid=<pid> port=<port>}。
 */
public final class DosServer {
    public static final String HASH = "a4f44c04c3d9ec5208eb34f635373dc29bebf0ae76f1021011e656ddcb8b97ff";

    private DosServer() { }

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        String statsFile = args.length > 1 ? args[1] : null;
        H2Server server = new H2Server(port, HASH);
        server.register("dubbox.test.v1.Dos/Echo", (c, b) -> b);
        CountDownLatch never = new CountDownLatch(1);
        server.registerDuplex("dubbox.test.v1.Dos/SlowDuplex", new DuplexStreamHandler() {
            @Override
            public void onMessage(byte[] message, StreamSink sink) throws Exception {
                never.await(); // 模拟慢消费者：永不消费入站消息
            }
        });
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
                Thread.sleep(5);
            }
        }
        System.out.println("READY pid=" + ProcessHandle.current().pid() + " port=" + port);
        System.out.flush();
        if (statsFile != null) { // 每 20ms 写一行： epoch_ms heap_kb thread_count active_streams
            Thread st = new Thread(() -> {
                try (java.io.FileWriter w = new java.io.FileWriter(statsFile, true)) {
                    java.lang.management.ThreadMXBean mx = java.lang.management.ManagementFactory.getThreadMXBean();
                    while (true) {
                        Runtime rt = Runtime.getRuntime();
                        w.write(System.currentTimeMillis() + " " + (rt.totalMemory() - rt.freeMemory()) / 1024 + " "
                                + mx.getThreadCount() + " " + server.activeStreams() + "\n");
                        w.flush();
                        Thread.sleep(20);
                    }
                } catch (Exception ignored) {
                }
            });
            st.setDaemon(true);
            st.start();
        }
        Thread.currentThread().join();
    }
}