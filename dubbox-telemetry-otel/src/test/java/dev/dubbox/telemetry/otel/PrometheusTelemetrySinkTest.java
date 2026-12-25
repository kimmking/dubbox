package dev.dubbox.telemetry.otel;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.TelemetrySink;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** B8：OTel 语义指标 → Prometheus 0.0.4 文本与 /metrics 抓取。 */
class PrometheusTelemetrySinkTest {
    @Test
    void scrapeExposesOtelMetricsWithSanitizedNamesAndLabels() {
        try (PrometheusTelemetrySink sink = new PrometheusTelemetrySink()) {
            sink.emit(TelemetrySink.CLIENT_DURATION, "ms", 12.5, Map.of("method", "Echo/Echo", "status", "OK"));
            sink.emit(TelemetrySink.CLIENT_DURATION, "ms", 7.5, Map.of("method", "Echo/Echo", "status", "OK"));
            sink.emit(TelemetrySink.POLICY_DENIED, "1", 1, Map.of("status", "denied\n"));
            String text = sink.scrape();
            assertTrue(text.contains("# TYPE rpc_dubbox_client_duration gauge"), text);
            assertTrue(text.contains("rpc_dubbox_client_duration_count{method=\"Echo/Echo\",status=\"OK\"} 2"), text);
            assertTrue(text.contains("rpc_dubbox_client_duration_sum{method=\"Echo/Echo\",status=\"OK\"} 20"), text);
            assertTrue(text.contains("rpc_dubbox_client_duration{method=\"Echo/Echo\",status=\"OK\",window=\"latest\"} 7.5"), text);
            assertTrue(text.contains("status=\"denied\\n\""), text);
            assertEquals(2, sink.seriesCount());
        }
    }

    @Test
    void boundedSeriesCountDropsOverflow() {
        try (PrometheusTelemetrySink sink = new PrometheusTelemetrySink(2)) {
            sink.emit("m", "1", 1, Map.of("k", "a"));
            sink.emit("m", "1", 1, Map.of("k", "b"));
            sink.emit("m", "1", 1, Map.of("k", "c"));
            assertEquals(2, sink.seriesCount());
            assertEquals(1, sink.droppedSeries());
        }
    }

    @Test
    void httpEndpointServesPrometheusText() throws Exception {
        try (PrometheusTelemetrySink sink = new PrometheusTelemetrySink()) {
            int port = sink.startHttpServer(0);
            sink.emit(TelemetrySink.SERVER_DURATION, "ms", 3, Map.of("method", "Echo"));
            HttpResponse<String> resp = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/metrics")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, resp.statusCode());
            assertTrue(resp.headers().firstValue("content-type").orElse("").startsWith("text/plain; version=0.0.4"));
            assertTrue(resp.body().contains("rpc_dubbox_server_duration_count{method=\"Echo\"} 1"), resp.body());
        }
    }
}
