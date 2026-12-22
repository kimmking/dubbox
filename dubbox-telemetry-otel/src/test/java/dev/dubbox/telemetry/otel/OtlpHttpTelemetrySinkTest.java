package dev.dubbox.telemetry.otel;

import static org.junit.jupiter.api.Assertions.*;
import com.sun.net.httpserver.HttpServer;
import dev.dubbox.core.TelemetrySink;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * P1.4 OTLP/HTTP 导出器：真实 HttpServer 收包，核对 OTLP ExportMetricsServiceRequest(JSON) 形状、
 * 周期 flush、失败计数与有界缓冲。
 */
class OtlpHttpTelemetrySinkTest {
    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    private URI startCollector(List<String> bodies, AtomicReference<String> contentType) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/metrics", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(body);
            if (contentType != null) contentType.set(ex.getRequestHeaders().getFirst("content-type"));
            byte[] resp = "{}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("content-type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        server.start();
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/metrics");
    }

    private static void await(BooleanSupplier cond, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) return;
            Thread.sleep(10);
        }
        fail("timeout waiting for " + what);
    }

    private static void assertBalancedJson(String s) {
        int depth = 0;
        boolean inStr = false, esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
            } else if (c == '"') {
                inStr = true;
            } else if (c == '{' || c == '[') {
                depth++;
            } else if (c == '}' || c == ']') {
                if (--depth < 0) fail("unbalanced json: " + s);
            }
        }
        assertFalse(inStr, "unterminated string: " + s);
        assertEquals(0, depth, "unbalanced json: " + s);
    }

    private static int occurrences(String haystack, String needle) {
        int n = 0, i = 0;
        while ((i = haystack.indexOf(needle, i)) >= 0) { n++; i += needle.length(); }
        return n;
    }

    @Test
    void exportsOtlpJsonWithResourceScopeAndDataPoints() throws Exception {
        List<String> bodies = new CopyOnWriteArrayList<>();
        AtomicReference<String> contentType = new AtomicReference<>();
        URI endpoint = startCollector(bodies, contentType);

        OtlpHttpTelemetrySink sink = OtlpHttpTelemetrySink.builder(endpoint)
                .serviceName("dubbox-orders")
                .resourceAttribute("deployment.environment", "staging")
                .flushIntervalMs(60_000) // 手动 flush，避免测试抖动
                .build();
        try {
            sink.emit(TelemetrySink.CLIENT_DURATION, "ms", 1.25,
                    Map.of("rpc.method", "shop.v1.OrderService/GetOrder", "status", "OK"));
            sink.emit(TelemetrySink.CLIENT_DURATION, "ms", 2.5,
                    Map.of("rpc.method", "shop.v1.OrderService/GetOrder", "status", "UNAVAILABLE"));
            sink.emit(TelemetrySink.RATE_LIMITED, "1", 1, Map.of("rpc.method", "shop.v1.OrderService/GetOrder"));
            assertEquals(3, sink.flush());
            assertEquals(3, sink.exportedPoints());
            assertEquals(0, sink.failedExports());
            assertEquals(0, sink.bufferedPoints());

            assertEquals(1, bodies.size());
            assertEquals("application/json", contentType.get());
            String json = bodies.get(0);
            assertBalancedJson(json);
            assertTrue(json.contains("\"resourceMetrics\":[{"), json);
            assertTrue(json.contains("{\"key\":\"service.name\",\"value\":{\"stringValue\":\"dubbox-orders\"}}"), json);
            assertTrue(json.contains("{\"key\":\"deployment.environment\",\"value\":{\"stringValue\":\"staging\"}}"), json);
            assertTrue(json.contains("\"scopeMetrics\":[{\"scope\":{\"name\":\"dubbox\""), json);
            assertTrue(json.contains("{\"name\":\"rpc.dubbox.client.duration\",\"unit\":\"ms\",\"gauge\":{\"dataPoints\":["), json);
            assertTrue(json.contains("\"timeUnixNano\":\""), json);
            assertTrue(json.contains("\"asDouble\":1.25"), json);
            assertTrue(json.contains("\"asDouble\":2.5"), json);
            assertTrue(json.contains("{\"key\":\"rpc.method\",\"value\":{\"stringValue\":\"shop.v1.OrderService/GetOrder\"}}"), json);
            assertTrue(json.contains("{\"key\":\"status\",\"value\":{\"stringValue\":\"UNAVAILABLE\"}}"), json);
            assertTrue(json.contains("{\"name\":\"rpc.dubbox.rate.limited\",\"unit\":\"1\""), json);
            // duration 聚合了两个点 + 一个 rate.limited 点 = 3 个 dataPoint
            assertEquals(3, occurrences(json, "\"asDouble\":"));
        } finally {
            sink.close();
        }
    }

    @Test
    void periodicFlushExportsWithoutManualFlush() throws Exception {
        List<String> bodies = new CopyOnWriteArrayList<>();
        URI endpoint = startCollector(bodies, null);
        OtlpHttpTelemetrySink sink = OtlpHttpTelemetrySink.builder(endpoint)
                .flushIntervalMs(30)
                .build();
        try {
            sink.emit(TelemetrySink.BUDGET_EXHAUSTED, "1", 1, Map.of("rpc.method", "svc/M"));
            await(() -> !bodies.isEmpty(), "periodic flush POST");
            assertTrue(bodies.get(0).contains("rpc.dubbox.budget.exhausted"), bodies.toString());
        } finally {
            sink.close();
        }
    }

    @Test
    void failedPostIsCountedAndNeverThrows() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) { port = probe.getLocalPort(); } // 绑定后立刻关闭：端口无人监听
        OtlpHttpTelemetrySink sink = OtlpHttpTelemetrySink.builder(
                        URI.create("http://127.0.0.1:" + port + "/v1/metrics"))
                .flushIntervalMs(0)
                .timeoutMs(500)
                .build();
        try {
            sink.emit(TelemetrySink.CLIENT_DURATION, "ms", 1.0, Map.of("rpc.method", "svc/M"));
            assertEquals(0, sink.flush());
            assertEquals(1, sink.failedExports());
            assertEquals(0, sink.exportedPoints());
        } finally {
            sink.close();
        }
    }

    @Test
    void boundedBufferDropsNewPointsWhenFull() {
        OtlpHttpTelemetrySink sink = OtlpHttpTelemetrySink.builder(URI.create("http://127.0.0.1:1/v1/metrics"))
                .flushIntervalMs(0)
                .maxBufferedPoints(2)
                .build();
        try {
            sink.emit(TelemetrySink.CLIENT_DURATION, "ms", 1.0, Map.of());
            sink.emit(TelemetrySink.CLIENT_DURATION, "ms", 2.0, Map.of());
            sink.emit(TelemetrySink.CLIENT_DURATION, "ms", 3.0, Map.of());
            assertEquals(2, sink.bufferedPoints());
            assertEquals(1, sink.droppedPoints());
        } finally {
            sink.close();
        }
    }
}