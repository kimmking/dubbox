package dev.dubbox.core.gov;

import java.util.Map;

/**
 * 端点（白皮书 6.6 EndpointSet 条目）：地址、区域、权重、健康、schema-hash、标签。
 * {@code address} 是传输层可用的 base URI（如 {@code https://10.0.0.7:8443}）。
 */
public record Endpoint(String address, String zone, int weight, boolean healthy,
                       String schemaHash, Map<String, String> tags) {
    public Endpoint {
        if (address == null || address.isBlank()) throw new IllegalArgumentException("endpoint address required");
        if (weight <= 0) weight = 1;
        if (zone == null) zone = "";
        tags = tags == null ? Map.of() : Map.copyOf(tags);
    }

    public static Endpoint of(String address) {
        return new Endpoint(address, "", 1, true, null, Map.of());
    }

    public Endpoint withHealthy(boolean healthy) {
        return new Endpoint(address, zone, weight, healthy, schemaHash, tags);
    }

    public Endpoint withWeight(int weight) {
        return new Endpoint(address, zone, weight, healthy, schemaHash, tags);
    }

    public Endpoint withZone(String zone) {
        return new Endpoint(address, zone, weight, healthy, schemaHash, tags);
    }

    public Endpoint withSchemaHash(String schemaHash) {
        return new Endpoint(address, zone, weight, healthy, schemaHash, tags);
    }
}
