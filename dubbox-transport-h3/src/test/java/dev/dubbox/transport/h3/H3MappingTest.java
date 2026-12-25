package dev.dubbox.transport.h3;

import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 附录 A HTTP/3 映射契约测试（资料性，不接入 conformance）。 */
class H3MappingTest {
    private static Map<String, String> headers() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put(":method", "POST");
        h.put(":scheme", "https");
        h.put(":authority", "dubbox.local");
        h.put(":path", "/dubbox.conformance.v1.Echo/Echo");
        h.put("dubbox-version", "1");
        h.put("te", "trailers");
        return h;
    }

    @Test
    void appendixAConstants() {
        assertEquals("h3", H3Mapping.ALPN);
        assertEquals("h3-29", H3Mapping.DRAFT_ALPN);
        assertEquals(16384, H3Mapping.MAX_FIELD_SECTION_SIZE);
        assertEquals(100, H3Mapping.INITIAL_MAX_STREAMS_BIDI);
        assertEquals(0x0102L, H3Mapping.H3_EXCESSIVE_LOAD);
        assertEquals(200, H3Mapping.GRPC_FORM_HTTP_STATUS);
        assertFalse(H3Mapping.implemented(), "0.6 不实现 QUIC/QPACK 传输");
    }

    @Test
    void validatesHeaderRules() {
        assertNull(H3Mapping.validateRequestHeaders(headers()));
        for (String bad : new String[]{"DUBBOX-VERSION", "bad name", "connection", "upgrade", "te"}) {
            Map<String, String> h = headers();
            if (bad.equals("te")) h.put("te", "gzip");
            else h.put(bad, "1");
            assertNotNull(H3Mapping.validateRequestHeaders(h), "expected reject: " + bad);
        }
        Map<String, String> crlf = headers();
        crlf.put("x-test", "a\nb");
        assertNotNull(H3Mapping.validateRequestHeaders(crlf));
        assertTrue(H3Mapping.isAllowedPseudoHeader(":status"));
        assertFalse(H3Mapping.isForbiddenConnectionHeader("dubbox-version"));
    }

    @Test
    void zeroRttWriteRequiresIdempotencyKey() {
        assertTrue(H3Mapping.zeroRttWriteAllowed(false, headers()));
        assertFalse(H3Mapping.zeroRttWriteAllowed(true, headers()));
        Map<String, String> h = headers();
        h.put(H3Mapping.IDEMPOTENCY_KEY_HEADER, "ord-1");
        assertTrue(H3Mapping.zeroRttWriteAllowed(true, h));
    }
}
