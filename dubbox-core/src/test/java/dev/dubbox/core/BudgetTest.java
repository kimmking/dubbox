package dev.dubbox.core;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

class BudgetTest {
    private static final byte[] SECRET = "test-only-placeholder-key".getBytes(StandardCharsets.US_ASCII);

    private static String sign(String payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET, "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String token(String id, long calls, long bytes, long cost, int depth) throws Exception {
        String payload = "v1;id=" + id + ";calls=" + calls + ";bytes=" + bytes + ";cost=" + cost + ";depth=" + depth;
        return payload + ";sig=" + sign(payload);
    }

    @Test void parseAndConsume() throws Exception {
        Budget b = Budget.parse(token("tok-1", 3, 1024, 500, 2), SECRET);
        b.consumeCall(); b.consumeCall(); b.consumeCall();
        var e = assertThrows(DubboxException.class, b::consumeCall);
        assertEquals("DUBBOX_BUDGET_EXHAUSTED", e.code());
        assertEquals("calls", e.details().get("scope"));
        assertEquals(8, e.grpcCode());
        assertEquals(429, e.httpStatus());
        assertFalse(e.retryable());
    }

    @Test void tamperedSignatureRejected() throws Exception {
        String t = token("tok-1", 3, 1024, 500, 2);
        String bad = t.replace("calls=3", "calls=99");
        assertThrows(DubboxException.class, () -> Budget.parse(bad, SECRET));
    }

    @Test void depthDecrements() throws Exception {
        Budget b = Budget.parse(token("tok-1", 10, 1024, 500, 1), SECRET);
        b.enterDepth();
        assertThrows(DubboxException.class, b::enterDepth);
        b.exitDepth();
        b.enterDepth();
    }

    @Test void bytesLimit() throws Exception {
        Budget b = Budget.parse(token("tok-1", 10, 100, 500, 2), SECRET);
        b.consumeBytes(60);
        var e = assertThrows(DubboxException.class, () -> b.consumeBytes(41));
        assertEquals("bytes", e.details().get("scope"));
    }
}
