package dev.dubbox.core.gov;

import dev.dubbox.core.Transport;

/** 每端点 Transport 的构造器（显式装配，不做全局连接池单例）。 */
@FunctionalInterface
public interface TransportFactory {
    Transport create(Endpoint endpoint);
}
