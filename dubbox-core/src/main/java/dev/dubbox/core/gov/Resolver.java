package dev.dubbox.core.gov;

import java.util.function.Consumer;

/**
 * 端点解析扩展点（白皮书 6.7）：只产出 EndpointSet，不计算端点、不做服务注册。
 * 实现：static（内核）、dns、xds（可选 artifact）。
 */
public interface Resolver extends AutoCloseable {
    EndpointSet resolve(String service);

    /** 订阅端点集变化；实现可选。 */
    default void watch(String service, Consumer<EndpointSet> listener) {}

    @Override
    default void close() {}
}
