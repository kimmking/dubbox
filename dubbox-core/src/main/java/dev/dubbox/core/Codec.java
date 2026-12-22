package dev.dubbox.core;

/** 编解码抽象：core 只依赖接口，proto 实现在 dubbox-codec-proto。 */
public interface Codec {
    byte[] encode(Object message);
    Object decode(byte[] bytes);
}
