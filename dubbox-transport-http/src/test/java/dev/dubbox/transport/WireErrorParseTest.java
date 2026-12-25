package dev.dubbox.transport;

import static org.junit.jupiter.api.Assertions.*;

import dev.dubbox.core.DubboxException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 主题 9：spec §4.4「错误载荷容错读取」的 Java 侧单测（三语言同口径，见 wire_fuzz.py 差分）。 */
class WireErrorParseTest {
    @Test void grpcStatusAcceptableForms() {
        assertEquals(8, HttpClientTransport.parseGrpcStatus("8"));
        assertEquals(16, HttpClientTransport.parseGrpcStatus("16"));
        assertEquals(0, HttpClientTransport.parseGrpcStatus("0"));
        assertEquals(0, HttpClientTransport.parseGrpcStatus(" 0 "));
        assertEquals(5, HttpClientTransport.parseGrpcStatus(" 5"));
        assertEquals(8, HttpClientTransport.parseGrpcStatus("08"));
        assertEquals(2, HttpClientTransport.parseGrpcStatus("abc"), "非数字 → unknown");
        assertEquals(2, HttpClientTransport.parseGrpcStatus(""), "空串 → unknown");
        assertEquals(2, HttpClientTransport.parseGrpcStatus("17"), "越界 → unknown");
        assertEquals(8, HttpClientTransport.parseGrpcStatus("008"), "3 位以内允许前导 0");
        assertEquals(2, HttpClientTransport.parseGrpcStatus("0008"), "4 位 → unknown");
        assertEquals(2, HttpClientTransport.parseGrpcStatus("-1"));
        assertEquals(2, HttpClientTransport.parseGrpcStatus("2.0"));
        assertEquals(2, HttpClientTransport.parseGrpcStatus("1e1"));
    }

    @Test void retryAfterTolerance() {
        assertEquals(0, HttpClientTransport.parseRetryAfterMs(null));
        assertEquals(1200, HttpClientTransport.parseRetryAfterMs("1200"));
        assertEquals(100, HttpClientTransport.parseRetryAfterMs(" 100 "));
        assertEquals(7, HttpClientTransport.parseRetryAfterMs("007"));
        assertEquals(0, HttpClientTransport.parseRetryAfterMs("abc"));
        assertEquals(0, HttpClientTransport.parseRetryAfterMs("-5"));
        assertEquals(0, HttpClientTransport.parseRetryAfterMs("1e3"));
        assertEquals(0, HttpClientTransport.parseRetryAfterMs("999999999999999999999999"), "溢出 → 0");
    }

    @Test void wireErrorDefaultsAndStrictness() {
        Map<String, String> h = new LinkedHashMap<>();
        DubboxException e = HttpClientTransport.wireError(13, h);
        assertEquals("DUBBOX_INTERNAL", e.code(), "缺 dubbox-error-code → DUBBOX_INTERNAL");
        assertEquals("internal", e.grpc());
        assertEquals(500, e.httpStatus());
        assertFalse(e.retryable());
        assertEquals(0, e.retryAfterMs());
        assertEquals("error", e.fixHint(), "缺 grpc-message → error");

        Map<String, String> h2 = new LinkedHashMap<>();
        h2.put("dubbox-error-code", "");
        h2.put("dubbox-error-retryable", "TRUE"); // 严格小写才 true
        h2.put("dubbox-error-retry-after-ms", "nope");
        h2.put("grpc-message", "");
        DubboxException e2 = HttpClientTransport.wireError(2, h2);
        assertEquals("DUBBOX_INTERNAL", e2.code(), "空 code → DUBBOX_INTERNAL");
        assertEquals("unknown", e2.grpc());
        assertEquals(500, e2.httpStatus());
        assertFalse(e2.retryable(), "只有严格 'true' 才 retryable");
        assertEquals(0, e2.retryAfterMs());
        assertEquals("error", e2.fixHint(), "空 grpc-message → error");

        Map<String, String> h3 = new LinkedHashMap<>();
        h3.put("dubbox-error-code", "DUBBOX_MESSAGE_TOO_LARGE");
        h3.put("dubbox-error-details-limit_bytes", "65536");
        h3.put("dubbox-error-details-actual_bytes", "70000");
        DubboxException e3 = HttpClientTransport.wireError(8, h3);
        assertEquals(413, e3.httpStatus(), "gRPC 8 下按 reason 区分 413");
        assertEquals("65536", e3.details().get("limit_bytes"));
        assertEquals("70000", e3.details().get("actual_bytes"));
        assertEquals("resource_exhausted", e3.grpc());
    }
}