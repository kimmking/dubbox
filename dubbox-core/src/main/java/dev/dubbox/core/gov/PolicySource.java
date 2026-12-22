package dev.dubbox.core.gov;

import java.util.function.Consumer;

/**
 * 策略来源扩展点（白皮书 6.7）：只读、不在请求热路径上阻塞。
 * 实现：PolicyCache（LKG，内核）、xDS delta artifact（P1.2）。
 */
public interface PolicySource extends AutoCloseable {
    PolicySnapshot current();

    default void watch(Consumer<PolicySnapshot> listener) {}

    @Override
    default void close() {}
}
