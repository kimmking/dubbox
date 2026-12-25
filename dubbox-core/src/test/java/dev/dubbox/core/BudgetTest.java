package dev.dubbox.core;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

/** 预算令牌 0.6（GA-16）：HMAC-SHA256 / kid / exp 验签、时钟偏差与 fail-closed。 */
class BudgetTest {
    private static final byte[] KEY = HexFormat.of().parseHex(
            "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f");
    private static final Map<String, byte[]> KEYS = Map.of("k1", KEY);
    private static final long FUTURE = 4102444800L; // 2100-01-01
    private static final long NOW = 1700000000L;

    private static String sign(String payload, byte[] key) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String token(String id, long calls, long bytes, long cost, int depth, long exp, String kid)
            throws Exception {
        String payload = "v1;id=" + id + ";calls=" + calls + ";bytes=" + bytes + ";cost=" + cost
                + ";depth=" + depth + ";exp=" + exp + ";kid=" + kid;
        return payload + ";sig=" + sign(payload, KEY);
    }

    private static DubboxException invalid(String token, Map<String, byte[]> keys, long now) {
        return assertThrows(DubboxException.class, () -> Budget.parse(token, keys, now));
    }

    @Test void parseAndConsume() throws Exception {
        Budget b = Budget.parse(token("tok-1", 3, 1024, 500, 2, FUTURE, "k1"), KEYS, NOW);
        assertEquals("tok-1", b.id());
        assertEquals("k1", b.kid());
        assertEquals(FUTURE, b.expEpochSec());
        assertTrue(b.verify());
        b.consumeCall(); b.consumeCall(); b.consumeCall();
        var e = assertThrows(DubboxException.class, b::consumeCall);
        assertEquals("DUBBOX_BUDGET_EXHAUSTED", e.code());
        assertEquals("calls", e.details().get("scope"));
        assertEquals(8, e.grpcCode());
        assertEquals(429, e.httpStatus());
        assertFalse(e.retryable());
    }

    @Test void tamperedSignatureRejected() throws Exception {
        String t = token("tok-1", 3, 1024, 500, 2, FUTURE, "k1");
        String bad = t.replace("calls=3", "calls=9");
        DubboxException e = invalid(bad, KEYS, NOW);
        assertEquals("DUBBOX_BUDGET_INVALID", e.code());
        assertEquals("invalid_argument", e.grpc());
        assertEquals(3, e.grpcCode());
        assertEquals(400, e.httpStatus());
        assertEquals("bad_signature", e.details().get("cause"));
        assertEquals("tok-1", e.details().get("token_id"));
    }

    @Test void expiredRejectedWithSkewTolerance() throws Exception {
        String t = token("tok-exp", 3, 1024, 500, 2, NOW - 100, "k1");
        Budget.parse(t, KEYS, NOW - 100 + Budget.EXP_SKEW_SECONDS); // exp+30 内仍有效
        DubboxException e = invalid(t, KEYS, NOW - 100 + Budget.EXP_SKEW_SECONDS + 1);
        assertEquals("DUBBOX_BUDGET_INVALID", e.code());
        assertEquals("expired", e.details().get("cause"));
        assertEquals("tok-exp", e.details().get("token_id"));
    }

    @Test void unknownKidRejected() throws Exception {
        String t = token("tok-k9", 3, 1024, 500, 2, FUTURE, "k9");
        DubboxException e = invalid(t, KEYS, NOW);
        assertEquals("unknown_kid", e.details().get("cause"));
        assertEquals("tok-k9", e.details().get("token_id"));
        // 服务端未配置任何密钥时必须 fail-closed
        assertEquals("unknown_kid", invalid(t, Map.of(), NOW).details().get("cause"));
        assertEquals("unknown_kid", invalid(token("tok-1", 3, 1024, 500, 2, FUTURE, "k1"), null, NOW)
                .details().get("cause"));
    }

    @Test void malformedRejected() throws Exception {
        assertEquals("malformed", invalid("", KEYS, NOW).details().get("cause"));
        String good = token("tok-1", 3, 1024, 500, 2, FUTURE, "k1");
        assertEquals("malformed", invalid(good.substring(0, good.indexOf(";exp=")), KEYS, NOW)
                .details().get("cause"));
        assertEquals("malformed", invalid(good.replace(";exp=" + FUTURE, ";exp=12x"), KEYS, NOW)
                .details().get("cause"));
        assertEquals("malformed", invalid(good.replace(";kid=k1", ";kid=k 1"), KEYS, NOW)
                .details().get("cause"));
        assertEquals("malformed", invalid(good.substring(0, good.length() - 1) + "g", KEYS, NOW)
                .details().get("cause"));
    }

    @Test void depthDecrements() throws Exception {
        Budget b = Budget.parse(token("tok-1", 10, 1024, 500, 1, FUTURE, "k1"), KEYS, NOW);
        b.enterDepth();
        assertThrows(DubboxException.class, b::enterDepth);
        b.exitDepth();
        b.enterDepth();
    }

    @Test void bytesLimit() throws Exception {
        Budget b = Budget.parse(token("tok-1", 10, 100, 500, 2, FUTURE, "k1"), KEYS, NOW);
        b.consumeBytes(60);
        var e = assertThrows(DubboxException.class, () -> b.consumeBytes(41));
        assertEquals("bytes", e.details().get("scope"));
    }
}
