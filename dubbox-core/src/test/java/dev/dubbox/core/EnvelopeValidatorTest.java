package dev.dubbox.core;

import static org.junit.jupiter.api.Assertions.*;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EnvelopeValidatorTest {
    private static final String HASH = "f68924144f6a6112383e0e3287dfb9452a591fde4f20353684e325eebef359cc";
    private static final long NOW = 1_700_000_000_000L;
    private static final long FUTURE = 1_800_000_000_000L;

    private Map<String, String> ok() {
        return Map.of("dubbox-version", "1", "dubbox-deadline", Long.toString(FUTURE),
                "dubbox-schema-hash", HASH);
    }

    @Test void okPasses() {
        assertDoesNotThrow(() -> EnvelopeValidator.validate(ok(), "/Echo/Echo", false, HASH, NOW));
    }

    @Test void missingVersion() {
        assertEquals("DUBBOX_VERSION_REQUIRED", assertThrows(DubboxException.class,
                () -> EnvelopeValidator.validate(Map.of("dubbox-deadline", Long.toString(FUTURE)), "/m", false, HASH, NOW)).code());
    }

    @Test void unsupportedVersion() {
        assertEquals("DUBBOX_VERSION_UNSUPPORTED", assertThrows(DubboxException.class,
                () -> EnvelopeValidator.validate(Map.of("dubbox-version", "2", "dubbox-deadline", Long.toString(FUTURE)), "/m", false, HASH, NOW)).code());
    }

    @Test void missingDeadline() {
        assertEquals("DUBBOX_DEADLINE_REQUIRED", assertThrows(DubboxException.class,
                () -> EnvelopeValidator.validate(Map.of("dubbox-version", "1"), "/m", false, HASH, NOW)).code());
    }

    @Test void invalidDeadline() {
        assertEquals("DUBBOX_DEADLINE_INVALID", assertThrows(DubboxException.class,
                () -> EnvelopeValidator.validate(Map.of("dubbox-version", "1", "dubbox-deadline", "soon"), "/m", false, HASH, NOW)).code());
    }

    @Test void expiredDeadline() {
        var e = assertThrows(DubboxException.class,
                () -> EnvelopeValidator.validate(Map.of("dubbox-version", "1", "dubbox-deadline", "1600000000000"), "/m", false, HASH, NOW));
        assertEquals("DUBBOX_DEADLINE_EXPIRED", e.code());
        assertEquals("deadline_exceeded", e.grpc());
        assertEquals(4, e.grpcCode());
    }

    @Test void unknownHeaderRejected() {
        var h = new java.util.HashMap<>(ok());
        h.put("dubbox-tyop", "oops");
        var e = assertThrows(DubboxException.class, () -> EnvelopeValidator.validate(h, "/m", false, HASH, NOW));
        assertEquals("DUBBOX_UNKNOWN_HEADER", e.code());
        assertEquals("dubbox-tyop", e.details().get("header"));
    }

    @Test void nonDubboxUnknownHeaderIgnored() {
        var h = new java.util.HashMap<>(ok());
        h.put("traceparent", "00-abc-def-01");
        assertDoesNotThrow(() -> EnvelopeValidator.validate(h, "/m", false, HASH, NOW));
    }

    @Test void clientSuppliedPrincipalRejected() {
        var h = new java.util.HashMap<>(ok());
        h.put("dubbox-principal", "spiffe://evil/ns/default/sa/fake");
        assertEquals("DUBBOX_PRINCIPAL_CLIENT_SUPPLIED",
                assertThrows(DubboxException.class, () -> EnvelopeValidator.validate(h, "/m", false, HASH, NOW)).code());
    }

    @Test void schemaMismatch() {
        var e = assertThrows(DubboxException.class,
                () -> EnvelopeValidator.validate(Map.of("dubbox-version", "1", "dubbox-deadline", Long.toString(FUTURE),
                        "dubbox-schema-hash", "0".repeat(64)), "/m", false, HASH, NOW));
        assertEquals("DUBBOX_SCHEMA_MISMATCH", e.code());
        assertEquals(HASH, e.details().get("expected_hash"));
    }

    @Test void writeRequiresIdempotencyKey() {
        var e = assertThrows(DubboxException.class,
                () -> EnvelopeValidator.validate(ok(), "/Echo/Create", true, HASH, NOW));
        assertEquals("DUBBOX_IDEMPOTENCY_KEY_REQUIRED", e.code());
        var h = new java.util.HashMap<>(ok());
        h.put("dubbox-idempotency-key", "ord-1");
        assertDoesNotThrow(() -> EnvelopeValidator.validate(h, "/Echo/Create", true, HASH, NOW));
    }
}
