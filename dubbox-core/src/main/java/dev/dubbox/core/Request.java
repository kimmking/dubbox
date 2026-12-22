package dev.dubbox.core;

import java.util.Map;

public record Request(String method, Map<String, String> headers, byte[] body) {}
