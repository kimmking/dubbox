package dev.dubbox.core.gov;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 有界异步 Call Ledger（ROADMAP 主题 5 优化候选「ledger 批量异步落盘」）：
 * 把 {@link #record(CallRecord)} 变成无锁阻塞的 {@code offer}（调用线程只做入队），
 * 由后台守护线程批量交给下游 {@link CallLedger}（如 {@link JsonlCallLedger}，其每条 flush 落到后台线程）。
 *
 * <p>语义：**永不阻塞调用线程**；队列满或已关闭时丢弃并计 {@link #dropped()}（审计可采样，不能拖垮热路径）。
 * {@link #close()} 会尽量把队列里剩余记录排空（最多等 2 s）。
 */
public final class AsyncCallLedger implements CallLedger, AutoCloseable {
    private final CallLedger downstream;
    private final ArrayBlockingQueue<CallRecord> queue;
    private final AtomicLong written = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final Thread worker;
    private volatile boolean closed;

    public AsyncCallLedger(CallLedger downstream) {
        this(downstream, 8192);
    }

    public AsyncCallLedger(CallLedger downstream, int capacity) {
        if (downstream == null) throw new IllegalArgumentException("downstream ledger required");
        if (capacity < 1) throw new IllegalArgumentException("capacity must be >= 1");
        this.downstream = downstream;
        this.queue = new ArrayBlockingQueue<>(capacity);
        this.worker = new Thread(this::drain, "dubbox-ledger-async");
        this.worker.setDaemon(true);
        this.worker.start();
    }

    @Override
    public void record(CallRecord record) {
        if (record == null) return;
        if (closed || !queue.offer(record)) dropped.incrementAndGet();
    }

    private void drain() {
        try {
            while (!closed || !queue.isEmpty()) {
                CallRecord r = queue.poll(20, TimeUnit.MILLISECONDS);
                if (r == null) continue;
                downstream.record(r);
                written.incrementAndGet();
                // 批量：把当下已入队的尽量一次排干（下游按自己的 flush 策略处理）
                for (int i = 0; i < 255; i++) {
                    CallRecord more = queue.poll();
                    if (more == null) break;
                    downstream.record(more);
                    written.incrementAndGet();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException ignored) {
            // 下游异常不得杀死后台线程（Ledger 是旁路）
        }
    }

    /** 已成功交给下游的记录数。 */
    public long written() { return written.get(); }

    /** 队列满 / 已关闭时丢弃的记录数。 */
    public long dropped() { return dropped.get(); }

    public int queued() { return queue.size(); }

    /** 停止接收并无锁等待后台排空（至多 2 s）。 */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            worker.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try { downstream.close(); } catch (RuntimeException ignored) { }
    }
}