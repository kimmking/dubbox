package dev.dubbox.core;

/** 客户端：按方法名 + 信封调用，返回响应体字节。 */
public interface Client {
    byte[] call(String method, CallContext context, byte[] body) throws DubboxException;
}
