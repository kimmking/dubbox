package dev.dubbox.core;

import java.util.Map;

/** 支持流式方法调用的客户端（client-stream / server-stream / full-duplex）。 */
public interface StreamClient {
    ClientStream newStream(String method, Map<String, String> headers) throws DubboxException;
}
