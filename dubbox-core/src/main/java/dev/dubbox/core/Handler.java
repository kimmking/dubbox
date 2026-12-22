package dev.dubbox.core;

/** 服务端处理器：收到请求体字节，返回响应体字节。 */
@FunctionalInterface
public interface Handler {
    byte[] handle(CallContext context, byte[] body) throws DubboxException;
}
