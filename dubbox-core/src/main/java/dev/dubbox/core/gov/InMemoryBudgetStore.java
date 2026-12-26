package dev.dubbox.core.gov;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 进程内共享扣减实现（{@link BudgetStore} 的参考/测试实现；单实例语义与
 * {@code Budget.consume*} 一致，但以 (tokenId, scope) 为键、可跨线程原子扣减）。
 * 多副本部署应换用 {@code RedisBudgetStore} 等集中存储。
 */
public final class InMemoryBudgetStore implements BudgetStore {
    private final ConcurrentHashMap<String, AtomicLong> used = new ConcurrentHashMap<>();

    @Override
    public boolean consume(String tokenId, String scope, long limit, long delta, long ttlSeconds) {
        String key = tokenId + '|' + scope;
        AtomicLong c = used.computeIfAbsent(key, k -> new AtomicLong());
        while (true) {
            long cur = c.get();
            long next = cur + Math.max(0, delta);
            if (limit > 0 && next > limit) return false;
            if (c.compareAndSet(cur, next)) return true;
        }
    }

    @Override
    public long used(String tokenId, String scope) {
        AtomicLong c = used.get(tokenId + '|' + scope);
        return c == null ? 0 : c.get();
    }

    @Override
    public void reset(String tokenId) {
        used.keySet().removeIf(k -> k.startsWith(tokenId + '|'));
    }
}
