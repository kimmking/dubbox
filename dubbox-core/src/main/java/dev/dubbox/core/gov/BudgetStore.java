package dev.dubbox.core.gov;

import dev.dubbox.core.Budget;

/**
 * 跨副本预算扣减存储扩展点（主题 16 残余，spec §5 规则 5/6）：
 * 进程内 {@link Budget} 的计数只覆盖单实例；多副本部署时同一令牌的调用/字节/成本需要
 * <b>跨副本原子扣减</b>（否则 N 个副本各自可花满一次配额，预算形同虚设）。
 *
 * <p>语义约定：</p>
 * <ul>
 *   <li>{@link #consume(String, String, long, long, long)} 对同一 tokenId 的某维度做原子
 *       「检查上限并累加」：若 {@code current + delta > limit} 则拒绝且<b>不累加</b>，返回 false；
 *       否则累加并返回 true。实现必须保证跨进程原子（例如 Redis {@code INCRBY} + 回滚或 Lua）。</li>
 *   <li>{@code limit <= 0} 表示该维度不限额（总是允许并累加）。</li>
 *   <li>本接口只做计数存取，签名/过期/协议错误仍由 {@link Budget} / 传输层负责。</li>
 *   <li>实现应为 best-effort 可 fail-closed：存储不可用时由调用方决定（内核默认拒绝，
 *       避免配额漂移变相放宽）。</li>
 * </ul>
 *
 * <p>参考实现：{@code dubbox-budget-redis}（仅 JDK Socket + Redis RESP，无第三方依赖）。</p>
 */
public interface BudgetStore {
    /** 维度名常量（与 {@code DUBBOX_BUDGET_EXHAUSTED} 的 {@code scope} 对齐）。 */
    String SCOPE_CALLS = "calls";
    String SCOPE_BYTES = "bytes";
    String SCOPE_COST = "cost";
    String SCOPE_DEPTH = "depth";

    /**
     * 原子扣减：{@code used[scope] + delta <= limit} 则累加并返回 true；否则不累加返回 false。
     *
     * @param tokenId 令牌 id（{@code Budget.id()}）
     * @param scope   {@link #SCOPE_CALLS} / {@link #SCOPE_BYTES} / {@link #SCOPE_COST}
     * @param limit   该维度上限（{@code <= 0} 视为不限额）
     * @param delta   本次增量（{@code >= 0}）
     * @param ttlSeconds 计数在存储中的保留时长（通常取令牌剩余有效期 + 余量；{@code <= 0} 用实现默认）
     * @return true = 扣减成功；false = 超限（本次未扣减）
     * @throws BudgetStoreException 存储不可用/超时（调用方按 fail-closed 处理）
     */
    boolean consume(String tokenId, String scope, long limit, long delta, long ttlSeconds) throws BudgetStoreException;

    /** 查询当前已用值（诊断/测试用）。 */
    long used(String tokenId, String scope) throws BudgetStoreException;

    /** 释放/清理该令牌的全部计数（测试/吊销用）。 */
    default void reset(String tokenId) throws BudgetStoreException { }

    /** 预算存储失败（fail-closed）。 */
    final class BudgetStoreException extends RuntimeException {
        public BudgetStoreException(String message) { super(message); }
        public BudgetStoreException(String message, Throwable cause) { super(message, cause); }
    }

    /** 不做跨副本扣减（单实例进程内 Budget 语义；默认）。 */
    BudgetStore NONE = new BudgetStore() {
        @Override public boolean consume(String tokenId, String scope, long limit, long delta, long ttlSeconds) { return true; }
        @Override public long used(String tokenId, String scope) { return 0; }
    };
}
