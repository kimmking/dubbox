package dev.dubbox.core.gov;

import dev.dubbox.core.DubboxException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 均衡器 3/3：EWMA 延迟 × in-flight 计数的最小分选择（power of two choices 的完全扫描版）。
 * 初始 EWMA 1 ms，α=0.2；失败按 2× + 1 ms 惩罚并封顶 5 s。权重参与分母（weight 越大分越低）。
 */
public final class EwmaLeastLoadedBalancer implements Balancer {
    private static final long INITIAL_NANOS = 1_000_000L;
    private static final long MAX_NANOS = 5_000_000_000L;
    private static final double ALPHA = 0.2;

    private final Map<String, State> states = new ConcurrentHashMap<>();

    @Override
    public String name() { return "ewma_least_loaded"; }

    @Override
    public Endpoint pick(List<Endpoint> healthyEndpoints) {
        if (healthyEndpoints == null || healthyEndpoints.isEmpty()) return null;
        Endpoint best = null;
        double bestScore = Double.MAX_VALUE;
        for (Endpoint e : healthyEndpoints) {
            State s = states.computeIfAbsent(e.address(), k -> new State());
            double score = s.score(e.weight());
            if (score < bestScore) {
                bestScore = score;
                best = e;
            }
        }
        return best;
    }

    @Override
    public void onStart(Endpoint endpoint) {
        states.computeIfAbsent(endpoint.address(), k -> new State()).inFlight.incrementAndGet();
    }

    @Override
    public void onResult(Endpoint endpoint, long latencyNanos, DubboxException error) {
        State s = states.computeIfAbsent(endpoint.address(), k -> new State());
        s.inFlight.decrementAndGet();
        long sample = Math.max(1_000L, latencyNanos);
        synchronized (s) {
            if (error != null) {
                s.ewmaNanos = Math.min(MAX_NANOS, s.ewmaNanos * 2 + INITIAL_NANOS);
            } else {
                s.ewmaNanos = Math.max(1_000L, (long) ((1 - ALPHA) * s.ewmaNanos + ALPHA * sample));
            }
        }
    }

    private static final class State {
        final java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
        volatile long ewmaNanos = INITIAL_NANOS;

        double score(int weight) {
            int inflight = inFlight.get();
            int w = weight <= 0 ? 1 : weight;
            return ((double) ewmaNanos * (inflight + 1)) / w;
        }
    }
}
