package dev.dubbox.bridge.bench;

/** 2.7 泛化桥基准契约：String echo(String payload)，与 Triple 契约的 string payload 同口径。 */
public interface EchoService27 {
    String echo(String payload);
}