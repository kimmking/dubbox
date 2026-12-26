package dev.dubbox.core.gov;

import static org.junit.jupiter.api.Assertions.*;
import dev.dubbox.core.CallContext;
import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Interceptor;
import dev.dubbox.core.Response;
import dev.dubbox.core.TelemetrySink;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** P5 异步批量账本/遥测与客户端拦截器链单测。 */
class AsyncSinksTest {
    @TempDir Path tmp;

    @Test
    void asyncLedgerFlushesAllRecordsOnClose() throws Exception {
        Path path = tmp.resolve("ledger.jsonl");
        AsyncJsonlCallLedger ledger = new AsyncJsonlCallLedger(path, 4096);
        for (int i = 0; i < 1000; i++) {
            ledger.record(CallRecord.builder().side("client").method("svc/M").status("OK").grpcCode(0).build());
        }
        ledger.close();
        assertEquals(1000, ledger.written());
        assertEquals(0, ledger.dropped());
        assertEquals(1000, Files.readAllLines(path).size());
    }

    @Test
    void asyncLedgerDropsWhenBoundedQueueFullWithoutBlocking() throws Exception {
        Path path = tmp.resolve("ledger-small.jsonl");
        AsyncJsonlCallLedger ledger = new AsyncJsonlCallLedger(path, 16);
        for (int i = 0; i < 5000; i++) {
            ledger.record(CallRecord.builder().side("server").method("svc/M").build());
        }
        ledger.close();
        assertTrue(ledger.dropped() > 0, "expected bounded-queue drops");
        assertEquals(ledger.written(), Files.readAllLines(path).size());
    }

    @Test
    void samplingTelemetrySamplesDurationButAlwaysKeepsErrors() throws Exception {
        Path path = tmp.resolve("telemetry.jsonl");
        SamplingJsonlTelemetrySink sink = new SamplingJsonlTelemetrySink(path, 0.0, 1024);
        for (int i = 0; i < 100; i++) {
            sink.emit(TelemetrySink.CLIENT_DURATION, "ms", 1.0, Map.of("rpc.method", "svc/M"));
            sink.emit(TelemetrySink.RETRY_BUDGET_REMAINING, "1", 0.9, Map.of("rpc.method", "svc/M"));
        }
        sink.emit(TelemetrySink.POLICY_DENIED, "1", 1, Map.of("rpc.method", "svc/M"));
        sink.close();
        List<String> lines = Files.readAllLines(path);
        assertEquals(1, lines.size());
        assertTrue(lines.get(0).contains(TelemetrySink.POLICY_DENIED));
    }

    @Test
    void governedClientInvokesInterceptorChainAndBlocksOnRequestDeny() {
        AtomicInteger sent = new AtomicInteger();
        AtomicInteger responses = new AtomicInteger();
        Interceptor deny = new Interceptor() {
            @Override public dev.dubbox.core.Request onRequest(dev.dubbox.core.Request r) {
                throw DubboxException.policyDenied("p1", "blocked");
            }
            @Override public Response onResponse(Response r) { responses.incrementAndGet(); return r; }
        };
        GovernedClient client = GovernedClient.builder(
                        new StaticResolver().put("svc", Endpoint.of("https://e1:1")),
                        ep -> req -> { sent.incrementAndGet(); return new Response(200, "OK", 0, Map.of(), new byte[]{1}); })
                .interceptors(List.of(deny)).build();
        DubboxException e = assertThrows(DubboxException.class, () -> client.call("svc/M",
                CallContext.builder(System.currentTimeMillis() + 60_000).build(), new byte[]{1}));
        assertEquals("DUBBOX_POLICY_DENIED", e.code());
        assertEquals(0, sent.get());
        assertEquals(0, responses.get());

        AtomicInteger seen = new AtomicInteger();
        Interceptor counting = new Interceptor() {
            @Override public Response onResponse(Response r) { seen.incrementAndGet(); return r; }
        };
        GovernedClient ok = GovernedClient.builder(
                        new StaticResolver().put("svc", Endpoint.of("https://e1:1")),
                        ep -> req -> new Response(200, "OK", 0, Map.of(), new byte[]{2}))
                .interceptors(List.of(counting)).build();
        assertArrayEquals(new byte[]{2}, ok.call("svc/M",
                CallContext.builder(System.currentTimeMillis() + 60_000).build(), new byte[]{1}));
        assertEquals(1, seen.get());
    }

    /** 主题 15：每线程 64 条批量入队——跨线程并发写后 close() 必须把本地缓冲（含不足 64 条的尾批）全部落盘。 */
    @Test
    void batchedAsyncLedgerFlushesLocalBatchesFromAllThreadsOnClose() throws Exception {
        Path path = tmp.resolve("ledger-batched.jsonl");
        AsyncJsonlCallLedger ledger = new AsyncJsonlCallLedger(path, 8192);
        int threads = 4, per = 1000; // 1000 不是 64 的倍数：验证尾批也被冲刷
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int id = t;
            new Thread(() -> {
                try {
                    for (int i = 0; i < per; i++) {
                        ledger.record(CallRecord.builder().side("client").method("svc/M" + id)
                                .status("OK").grpcCode(0).build());
                    }
                } finally {
                    done.countDown();
                }
            }).start();
        }
        done.await();
        ledger.close();
        assertEquals((long) threads * per, ledger.written());
        assertEquals(0, ledger.dropped());
        assertEquals(threads * per, Files.readAllLines(path).size());
    }

    /** 主题 15：小容量下批量入队整批丢弃且不阻塞热路径。 */
    @Test
    void batchedAsyncLedgerDropsWholeBatchesWhenQueueFull() throws Exception {
        Path path = tmp.resolve("ledger-batched-small.jsonl");
        AsyncJsonlCallLedger ledger = new AsyncJsonlCallLedger(path, 16); // 16 批 × 64 = 1024 条容量
        for (int i = 0; i < 5000; i++) {
            ledger.record(CallRecord.builder().side("server").method("svc/M").build());
        }
        ledger.close();
        assertTrue(ledger.dropped() > 0, "expected whole-batch drops");
        assertEquals(ledger.written() + ledger.dropped(), 5000);
        assertEquals(ledger.written(), Files.readAllLines(path).size());
    }
}
