package dev.dubbox.core;

import java.util.Map;

public record Response(int httpStatus, String grpc, int grpcCode, Map<String, String> headers, byte[] body) {
    public boolean ok() { return grpcCode == 0; }
}
