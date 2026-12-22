package dev.dubbox.core;

/** 服务端：按方法名注册 Handler，处理一次请求。 */
public interface Server {
    Server register(String method, Handler handler);
    Response handle(Request request) throws DubboxException;
}
