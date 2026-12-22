package dev.dubbox.core.gov;

import static org.junit.jupiter.api.Assertions.*;
import dev.dubbox.core.CallContext;
import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Hashes;
import dev.dubbox.core.Response;
import dev.dubbox.core.TelemetrySink;
import dev.dubbox.core.Transport;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class GovernedClientTest {
    private static final String HASH = "f68924144f6a6112383e0e3287dfb9452a591fde4f20353684e325eebef359cc";

    private static long future() { return System.currentTimeMillis() + 60_000; }

    private static StaticResolver resolver(String service, String address) {
        return new StaticResolver().put(service, Endpoint.of(address));
    }

    @Test void retriesUnavailableWithinBudget() {
        AtomicInteger attempts = new AtomicInteger();
        Transport flaky = req -> {
            if (attempts.incrementAndGet() <= 2) throw DubboxException.unavailable("svc/M");
            return new Response(200, "ok", 0, Map.of(), new byte[]{7});
        };
        GovernedClient client = GovernedClient.builder(resolver("svc", "https://e1:1"), ep -> flaky)
                .balancer(new PickFirstBalancer())
                .retryBudget(new RetryBudget(1.0))
                .backoff(0, 0)
                .build();
        byte[] out = client.call("svc/M",
                CallContext.builder(future()).schemaHash(HASH).build(), new byte[]{1});
        assertArrayEquals(new byte[]{7}, out);
        assertEquals(3, attempts.get());
        assertEquals(3, client.retryBudget().callsInWindow());
        assertEquals(2, client.retryBudget().retriesInWindow());
    }

    @Test void stopsRetryingWhenBudgetExhausted() {
        AtomicInteger attempts = new AtomicInteger();
        Transport down = req -> {
            attempts.incrementAndGet();
            throw DubboxException.unavailable("svc/M");
        };
        // ratio=0 -> 永远没有重试令牌
        GovernedClient client = GovernedClient.builder(resolver("svc", "https://e1:1"), ep -> down)
                .balancer(new PickFirstBalancer())
                .retryBudget(new RetryBudget(0.0))
                .backoff(0, 0)
                .build();
        var e = assertThrows(DubboxException.class, () -> client.call("svc/M",
                CallContext.builder(future()).schemaHash(HASH).build(), new byte[]{1}));
        assertEquals("DUBBOX_UNAVAILABLE", e.code());
        assertEquals(14, e.grpcCode());
        assertTrue(e.retryable());
        assertEquals(1, attempts.get());
    }

    @Test void writeWithoutIdempotencyKeyIsNotRetried() {
        AtomicInteger attempts = new AtomicInteger();
        Transport down = req -> {
            attempts.incrementAndGet();
            throw DubboxException.unavailable("svc/Write");
        };
        GovernedClient client = GovernedClient.builder(resolver("svc", "https://e1:1"), ep -> down)
                .balancer(new PickFirstBalancer())
                .retryBudget(new RetryBudget(1.0))
                .backoff(0, 0)
                .build();
        assertThrows(DubboxException.class, () -> client.call("svc/Write",
                CallContext.builder(future()).schemaHash(HASH).write(true).build(), new byte[]{1}));
        assertEquals(1, attempts.get());
    }

    @Test void writeWithIdempotencyKeyIsRetried() {
        AtomicInteger attempts = new AtomicInteger();
        Transport flaky = req -> {
            if (attempts.incrementAndGet() == 1) throw DubboxException.unavailable("svc/Write");
            return new Response(200, "ok", 0, Map.of(), new byte[]{9});
        };
        GovernedClient client = GovernedClient.builder(resolver("svc", "https://e1:1"), ep -> flaky)
                .balancer(new PickFirstBalancer())
                .retryBudget(new RetryBudget(1.0))
                .backoff(0, 0)
                .build();
        byte[] out = client.call("svc/Write", CallContext.builder(future()).schemaHash(HASH)
                .write(true).idempotencyKey("idem-1").build(), new byte[]{1});
        assertArrayEquals(new byte[]{9}, out);
        assertEquals(2, attempts.get());
    }

    @Test void nonRetryableErrorOrCodeNotInPolicyIsNotRetried() {
        AtomicInteger attempts = new AtomicInteger();
        Transport internal = req -> {
            attempts.incrementAndGet();
            throw DubboxException.of("DUBBOX_INTERNAL", "internal", 13, 500, true, 0, "boom", Map.of());
        };
        GovernedClient client = GovernedClient.builder(resolver("svc", "https://e1:1"), ep -> internal)
                .balancer(new PickFirstBalancer())
                .retryBudget(new RetryBudget(1.0))
                .backoff(0, 0)
                .build();
        assertThrows(DubboxException.class, () -> client.call("svc/M",
                CallContext.builder(future()).schemaHash(HASH).build(), new byte[]{1}));
        assertEquals(1, attempts.get()); // 策略默认 retryableCodes={14}
    }

    @Test void policyDenyShortCircuitsTransportAndIsAudited() {
        PolicyCache cache = new PolicyCache();
        cache.apply(PolicySnapshot.builder(1).retryBudgetRatio(0.10)
                .deny("svc/Refund", "pol-deny-refund-2026-12", "needs finance approval").build());
        AtomicInteger attempts = new AtomicInteger();
        List<CallRecord> records = new ArrayList<>();
        List<String> metrics = new ArrayList<>();
        CallLedger ledger = records::add;
        TelemetrySink telemetry = (name, unit, value, attrs) -> metrics.add(name);
        GovernedClient client = GovernedClient.builder(resolver("svc", "https://e1:1"), ep -> req -> {
                    attempts.incrementAndGet();
                    return new Response(200, "ok", 0, Map.of(), new byte[0]);
                })
                .balancer(new PickFirstBalancer())
                .policySource(cache)
                .backoff(0, 0)
                .ledger(ledger)
                .telemetry(telemetry)
                .build();
        var e = assertThrows(DubboxException.class, () -> client.call("svc/Refund",
                CallContext.builder(future()).schemaHash(HASH).build(), new byte[]{1, 2}));
        assertEquals("DUBBOX_POLICY_DENIED", e.code());
        assertEquals(403, e.httpStatus());
        assertEquals("pol-deny-refund-2026-12", e.details().get("policy_id"));
        assertEquals("needs finance approval", e.fixHint());
        assertEquals(0, attempts.get());
        assertEquals(1, records.size());
        CallRecord r = records.get(0);
        assertEquals("client", r.side());
        assertEquals("svc/Refund", r.method());
        assertEquals("DUBBOX_POLICY_DENIED", r.status());
        assertEquals(0, r.attempts());
        assertEquals("pol-deny-refund-2026-12", r.policyId());
        assertEquals(Hashes.sha256Hex(new byte[]{1, 2}), r.requestSha256());
        assertTrue(metrics.contains(TelemetrySink.POLICY_DENIED));
        assertTrue(metrics.contains(TelemetrySink.CLIENT_DURATION));
    }

    @Test void ledgerRecordsSuccessfulCallMetadataWithoutPayload() {
        byte[] body = new byte[]{1, 2, 3};
        List<CallRecord> records = new ArrayList<>();
        GovernedClient client = GovernedClient.builder(resolver("svc", "https://e1:1"),
                        ep -> req -> new Response(200, "ok", 0, Map.of(), new byte[]{4}))
                .balancer(new PickFirstBalancer())
                .retryBudget(new RetryBudget(0.1))
                .backoff(0, 0)
                .ledger(records::add)
                .build();
        client.call("svc/M", CallContext.builder(future()).schemaHash(HASH)
                .tenant("t-1").intent("task-99").delegation("chain-a")
                .budgetToken("v1;id=tok-7;calls=3;bytes=10;cost=1;depth=2;sig=deadbeef").build(), body);
        assertEquals(1, records.size());
        CallRecord r = records.get(0);
        assertEquals("OK", r.status());
        assertEquals(1, r.attempts());
        assertEquals("https://e1:1", r.endpoint());
        assertEquals("t-1", r.tenant());
        assertEquals("task-99", r.intent());
        assertEquals(Hashes.sha256Hex("chain-a"), r.delegationHash());
        assertEquals("tok-7", r.budgetId());
        assertEquals(3, r.requestBytes());
        assertEquals(Hashes.sha256Hex(body), r.requestSha256());
        assertFalse(r.toJson().contains("\"payload\""));
        assertTrue(r.toJson().contains("\"request_sha256\":\"" + Hashes.sha256Hex(body) + "\""));
    }

    @Test void maxMessageBytesPolicyRejectsOversizedBodyBeforeTransport() {
        PolicyCache cache = new PolicyCache();
        cache.apply(PolicySnapshot.builder(1).maxMessageBytes(64).build());
        AtomicInteger attempts = new AtomicInteger();
        List<String> metrics = new ArrayList<>();
        GovernedClient client = GovernedClient.builder(resolver("svc", "https://e1:1"), ep -> req -> {
                    attempts.incrementAndGet();
                    return new Response(200, "ok", 0, Map.of(), new byte[0]);
                })
                .balancer(new PickFirstBalancer())
                .policySource(cache)
                .telemetry((name, unit, value, attrs) -> metrics.add(name))
                .backoff(0, 0)
                .build();
        var e = assertThrows(DubboxException.class, () -> client.call("svc/M",
                CallContext.builder(future()).schemaHash(HASH).build(), new byte[65]));
        assertEquals("DUBBOX_MESSAGE_TOO_LARGE", e.code());
        assertEquals(8, e.grpcCode());
        assertEquals(413, e.httpStatus());
        assertFalse(e.retryable());
        assertEquals("64", e.details().get("limit_bytes"));
        assertEquals("65", e.details().get("actual_bytes"));
        assertEquals(0, attempts.get()); // 预检不打传输层
        assertTrue(metrics.contains(TelemetrySink.MESSAGE_TOO_LARGE));

        // 恰好等于上限放行
        assertArrayEquals(new byte[0], client.call("svc/M",
                CallContext.builder(future()).schemaHash(HASH).build(), new byte[64]));
        assertEquals(1, attempts.get());
    }
}
