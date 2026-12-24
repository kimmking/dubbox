import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayDeque;

/**
 * 用户态 RTT 注入代理（ROADMAP 主题 4）：不依赖 root / tc netem，把一条 TCP 连接变成
 * 「固定单程延迟 × 2 = RTT」的链路，用于同机同轮做 RTT 0.1 / 1 / 10 ms 的公平对照。
 *
 * <p>语义：对每个方向独立排队，按「读到的时刻 + 单程延迟」到期才写出，读线程不等待写出，
 * 所以大消息是流水线（带宽不受 chunk/delay 限制），等价于一条每包加固定延迟的线。
 * 只做 TCP 字节转发，不碰 TLS —— 客户端与服务端照常握手/加密，代理对 TLS 透明。
 *
 * <p>用法：<pre>java DelayProxy.java &lt;listenPort&gt; &lt;targetHost&gt; &lt;targetPort&gt; &lt;rttMs&gt;</pre>
 * 例：{@code java DelayProxy.java 15000 127.0.0.1 9444 10} → 客户端连 127.0.0.1:15000，RTT≈10 ms。
 *
 * <p>编译期零依赖（仅 JDK），Java 17 基线（单文件源码启动需 Java 11+）。
 */
public final class DelayProxy {
    private static volatile long oneWayNanos;

    public static void main(String[] args) throws Exception {
        if (args.length < 4) {
            System.err.println("usage: java DelayProxy.java <listenPort> <targetHost> <targetPort> <rttMs>");
            System.exit(2);
        }
        int listenPort = Integer.parseInt(args[0]);
        String host = args[1];
        int targetPort = Integer.parseInt(args[2]);
        double rttMs = Double.parseDouble(args[3]);
        oneWayNanos = (long) (rttMs * 1_000_000d / 2d); // 单程 = RTT/2

        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(listenPort));
        System.out.println("READY delay-proxy listen=" + listenPort + " target=" + host + ":" + targetPort
                + " rtt_ms=" + rttMs);
        System.out.flush();
        while (true) {
            Socket client = ss.accept();
            client.setTcpNoDelay(true);
            Thread t = new Thread(() -> handle(client, host, targetPort), "delay-proxy-conn");
            t.setDaemon(true);
            t.start();
        }
    }

    private static void handle(Socket client, String host, int targetPort) {
        Socket target = null;
        try {
            target = new Socket(host, targetPort);
            target.setTcpNoDelay(true);
            final Socket t = target;
            Thread a = pump(client, t, "c->s");
            Thread b = pump(t, client, "s->c");
            a.start();
            b.start();
            a.join();
            b.join();
        } catch (IOException | InterruptedException e) {
            try { client.close(); } catch (IOException ignored) { }
            if (target != null) try { target.close(); } catch (IOException ignored) { }
        }
    }

    private static Thread pump(Socket src, Socket dst, String name) {
        Thread t = new Thread(() -> {
            DelayQueue q = new DelayQueue();
            Thread w = new Thread(() -> q.writeLoop(dst, name), name + "-wr");
            w.setDaemon(true);
            w.start();
            byte[] buf = new byte[16384];
            try (InputStream in = src.getInputStream()) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    byte[] chunk = java.util.Arrays.copyOf(buf, n);
                    q.offer(new Item(chunk, System.nanoTime() + oneWayNanos));
                }
            } catch (IOException ignored) {
            } finally {
                q.close();
            }
            try { w.join(); } catch (InterruptedException ignored) { }
            try { dst.shutdownOutput(); } catch (IOException ignored) { }
            try { src.close(); } catch (IOException ignored) { }
        }, name + "-rd");
        t.setDaemon(true);
        return t;
    }

    private record Item(byte[] data, long dueNanos) { }

    /** 有序哨兵队列：读线程 offer，写线程按 due 等待并写出。 */
    private static final class DelayQueue {
        private final ArrayDeque<Item> q = new ArrayDeque<>();
        private boolean closed;

        synchronized void offer(Item it) {
            q.addLast(it);
            notifyAll();
        }

        synchronized void close() {
            closed = true;
            notifyAll();
        }

        void writeLoop(Socket dst, String name) {
            try (OutputStream out = dst.getOutputStream()) {
                while (true) {
                    Item it;
                    synchronized (this) {
                        while (q.isEmpty() && !closed) wait(0);
                        if (q.isEmpty()) return;
                        it = q.pollFirst();
                    }
                    // 精确等待：留 2 ms 余量自旋兜底（macOS 定时器合并会把一次 park 拉长 1–4 ms）
                    long due = it.dueNanos;
                    long wait = due - System.nanoTime();
                    while (wait > 2_000_000L) {
                        java.util.concurrent.locks.LockSupport.parkNanos(Math.min(wait - 2_000_000L, 1_000_000L));
                        wait = due - System.nanoTime();
                    }
                    while (wait > 0) {
                        Thread.onSpinWait();
                        wait = due - System.nanoTime();
                    }
                    out.write(it.data);
                    out.flush();
                }
            } catch (IOException | InterruptedException ignored) {
            }
        }
    }
}