# GAPS-RAW — clean-room Dubbox/1 implementation notes

> 原始逐条记录（隔离实现者视角，未读 `dubbox-*` 源码）。归类处置版见 [`SPEC-GAPS.md`](SPEC-GAPS.md)（GA-01..GA-25）。注：G06 指出的 `spec/conformance/runner.py` 5 字节 SETTINGS 缺陷已在实验后修复为 6 字节；`server.mjs` 原样保留以维持隔离产物可追溯，其前端修复逻辑对合法帧透明。

Scope: `experiments/p12-cleanroom/server.mjs` was implemented from `spec/dubbox-1.md`,
`spec/schema/`, `spec/registry.json`, and the allowed `spec/conformance/` fixtures only.
Final result: **22/22 PASS** via `spec/conformance/runner.py`.

Each item records: what was needed, what the spec says (section/quote) or omits, where
the answer had to be inferred from fixtures/runner, and the implementation choice.

---

## A. Resolved by existing spec files

### G01 — Envelope header set, unknown-header rejection, required headers
- **Needed:** exact list of legal `dubbox-*` headers, lower-case handling, unknown-header behavior, required fields.
- **Spec says:** §3 table and processing rule 1: unknown `dubbox-*` MUST reject with `DUBBOX_UNKNOWN_HEADER` + metadata `header`; non-`dubbox-` headers ignored; `dubbox-principal` client-supplied rejected. `schema/envelope-headers.schema.json` enumerates the same header properties and `additionalProperties:false`.
- **Inference needed:** none for header set; `x-dubbox-method-kind` is explicitly described in the schema as a fixture auxiliary field, not an HTTP header.
- **Implementation choice:** validate the 10 known headers; reject any other `dubbox-*`; ignore `x-*` and non-Dubbox headers (including the runner-sent `x-dubbox-method-kind`). Ordering when multiple headers are invalid is in G22.

### G02 — Error reason ↔ gRPC code ↔ metadata mapping
- **Needed:** exact gRPC numeric code, `retryable`, `retry_after_ms`, `details` keys, and trailer/header naming for each `DUBBOX_*` reason.
- **Spec says:** §4.2 registry table gives base gRPC code + HTTP mapping + required metadata; §4.3/§4.4 define the projection shape; §4.4.1 names trailer headers `grpc-status`, `grpc-message`, `dubbox-error-code`, `dubbox-error-retryable`, `dubbox-error-retry-after-ms`, `dubbox-error-details-<key>`. `schema/error-body.schema.json` encodes the per-reason required details.
- **Inference needed:** header values in `cases.json` are strings (e.g. `deadline_ms: "1600000000000"`, `limit_bytes: "4194304"`), and `runner.py` `expect_error()` compares them as exact strings; details are emitted as strings and `retryable` lowercase `true`/`false`.
- **Implementation choice:** build a single error table and always emit trailers-only HEADERS with `:status: 200`, `grpc-status`, `grpc-message`, `dubbox-error-code`, `dubbox-error-retryable`, `dubbox-error-retry-after-ms`, `dubbox-error-fix-hint`, and `dubbox-error-details-<key>` for every metadata field.

### G03 — Schema hash value and expected/actual direction
- **Needed:** exact descriptor hash to compare and which value goes into `expected_hash`/`actual_hash`.
- **Spec says:** §3 fixes hash algorithm/source (`echo.pb`, SHA-256 lowercase hex `a4f44c04…b97ff`); §4.2 says `DUBBOX_SCHEMA_MISMATCH` metadata MUST carry `expected_hash` and `actual_hash`. `registry.json` registers the same hash.
- **Inference needed:** `cases.json` confirms `expected_hash` is the registry/server descriptor hash and `actual_hash` is the client-supplied header value.
- **Implementation choice:** compare `dubbox-schema-hash` to constant `a4f44c04c3d9ec5208eb34f635373dc29bebf0ae76f1021011e656ddcb8b97ff`; on mismatch emit expected = registry, actual = supplied.

### G04 — Deadline syntax/expiry error shape
- **Needed:** validation and response for missing, invalid, and past `dubbox-deadline`.
- **Spec says:** §3 + schema require decimal Unix milliseconds (schema pattern `^[0-9]{13}$`); §4.2 gives `DUBBOX_DEADLINE_REQUIRED` (3/400), `DUBBOX_DEADLINE_INVALID` (3/400, metadata `value`), `DUBBOX_DEADLINE_EXPIRED` (4/504, metadata `deadline_ms`).
- **Inference needed:** expiry uses wall-clock comparison and fixture expects `details.deadline_ms` as the original decimal string.
- **Implementation choice:** require decimal digits, reject past deadline before schema hash, preserve original deadline text in `deadline_ms`.

### G05 — Write-method idempotency-key requirement (method discovery resolved partially)
- **Needed:** reject `Create` without `dubbox-idempotency-key` using `details.method` without leading slash.
- **Spec says:** §3 table + §6.1 say write methods MUST carry key; §4.2 explicitly fixes `method` format as fully qualified with no leading `/` (`shop.v1.OrderService/CreateOrder` example). `echo.proto` comment states `Create` is the write method.
- **Inference needed:** none for path/error format; method classification itself is in G19.
- **Implementation choice:** make `Create` a write method and emit `DUBBOX_IDEMPOTENCY_KEY_REQUIRED` with `details.method = "dubbox.conformance.v1.Echo/Create"`.

---

## B. Gaps worked around from fixtures / runner

### G06 — `runner.py` sends a malformed HTTP/2 SETTINGS frame (fixture bug)
- **Needed:** runner must be able to establish an HTTP/2 session and open streams.
- **Spec/runner says:** `runner.py` docstring claims a minimal HTTP/2 client; line 246 sends `struct.pack(">BI", 0x04, 16 << 20)`. `B` is one byte, so the SETTINGS payload is **5 bytes** (instead of the RFC 9113 §6.5-required multiple of 6). `spec/dubbox-1.md` has no tolerance rule for malformed SETTINGS.
- **Observed:** Node's nghttp2 HTTP/2 server correctly answers `GOAWAY(FRAME_SIZE_ERROR=6)` and never emits `stream` events. No `server.mjs` logic can be reached without addressing this.
- **Implementation choice (workaround, spec untouched):** keep Node's `http2` backend on an ephemeral loopback port and expose each public `--port`/`--bridge-port` through a tiny `node:net` front end that repairs a 5-byte SETTINGS payload by prepending a zero high byte (`04 01 00 00 00` → `00 04 01 00 00 00`) before forwarding. **Reported as a likely defect in `spec/conformance/runner.py`, not edited.**

### G07 — Header name for `fix_hint` (and non-`grpc-message` error text) is not specified
- **Needed:** carry `fix_hint` in gRPC trailers-only error responses, since spec says every error MUST carry it.
- **Spec says/omits:** §4.4 says each error MUST carry `retryable`, `retry_after_ms`, `fix_hint`; §4.4.1 names headers for code/retryable/retry-after/details/message, but gives **no header name** for `fix_hint` or a separate reason/message field.
- **Inference from runner:** `runner.py` checks only `grpc-status`, `dubbox-error-code`, `dubbox-error-retryable` and `dubbox-error-details-*`; `fix_hint` is never read from headers in the runner.
- **Implementation choice:** use `dubbox-error-fix-hint` (matching the spec field name) and put human message in `grpc-message`.

### G08 — `retry_after_ms` appears in both a top-level header and `details`, with conflicting precision
- **Needed:** rate-limit/budget errors need `dubbox-error-retry-after-ms` header and `dubbox-error-details-retry_after_ms`.
- **Spec says/omits:** §4.4.1 defines reader normalization for `dubbox-error-retry-after-ms`; §4.2 says rate-limit metadata MUST have `retry_after_ms`; §4.5 says `retry_after_ms` is milliseconds to replenish one token, rounded up, ≥1. It does not explicitly say whether both headers must be emitted or whether metadata value equals top-level value.
- **Inference from runner/cases:** `runner.py` checks `dubbox-error-details-retry_after_ms == "20"` exactly via `expected_error.details`, while separately allowing `dubbox-error-retry-after-ms` in range `1..20` (GA-03 comment). Budget fixture expects top-level `retry_after_ms: 1000` and `details.retry_after_ms: "1000"`.
- **Implementation choice:** emit both locations with the same value; interpret §4.5 wording as time to replenish one token from empty = `ceil(1000 / limit_qps)` = 20 ms for `limit_qps=50`, so both headers/details are `"20"`.

### G09 — `DUBBOX_SIMULATED` is absent from the §4.2 reason registry
- **Needed:** implement `Passthrough` → expected `DUBBOX_SIMULATED` / gRPC `unknown`(2) / HTTP 500 with message/fix_hint/retryable.
- **Spec says/omits:** `schema/error-body.schema.json` includes `DUBBOX_SIMULATED` in the `code` enum, and §8 says 22 fixtures exist, but §4.2's normative reason table has **no row** for `DUBBOX_SIMULATED` (no base code, HTTP code, metadata, retryability, or fix_hint).
- **Inference from `cases.json` (`error_grpc_code_passthrough`):** `grpc: "unknown"`, `grpc_code: 2`, `http_status: 500`, message `"simulated backend failure"`, `retryable: false`, `retry_after_ms: 0`, `details: {}`, fix_hint `"Inspect the backend service logs; the original grpc code is preserved."`.
- **Implementation choice:** add a local `DUBBOX_SIMULATED` definition matching the fixture; emit trailers-only error from `Passthrough`.

### G10 — `message_too_large`: what `actual_bytes` counts and when to reject
- **Needed:** reject 5,242,880-byte `TooLarge` request with `limit_bytes=4194304`, `actual_bytes=5242880`.
- **Spec says/omits:** §2 rule 4/§4.5 call it a **single-message** 4 MiB limit and say check request body length before handler; §2 rule 5 says bodies beyond 4 MiB must not be accumulated in memory and still report received length. It does not say whether `actual_bytes` includes the 5-byte gRPC frame prefix or is raw HTTP body length, nor how to reconcile "don't accumulate" with reporting full received length to a client that stops sending on early response.
- **Inference from `cases.json`/runner:** the fixture sends raw zero bytes (`b"\x00" * 5242880`, no valid gRPC message) and expects `actual_bytes: "5242880"`; `runner.py`'s `send_data()` stops sending if it observes stream end/RST/GOAWAY while pumping flow-control windows.
- **Implementation choice:** treat request body length as the checked size; consume/discard chunks beyond 4 MiB (no memory accumulation) but wait for `END_STREAM` to learn and report full `actual_bytes` before sending `DUBBOX_MESSAGE_TOO_LARGE`. Set backend `initialWindowSize=16 MiB` so the fixture can upload without stalls.

### G11 — `StreamStats` semantics (`active` / `cancelled`) are fixture-defined
- **Needed:** implement `/Echo/StreamStats` response `active=<n>;cancelled=<m>` and cancellation cleanup for `cancel_stream_ok`.
- **Spec says/omits:** `echo.proto` comment defines the ASCII shape and that `Hang` waits for `RST_STREAM`/deadline; `dubbox-1.md` §8 only points to fixtures, and no section defines whether the in-flight `StreamStats` request itself counts in `active`, when `cancelled` increments, or whether stats are per connection/process.
- **Inference from `runner.py` `cancel_stream_ok`:** baseline uses a `StreamStats` call, then opens `Hang`, sleeps 300 ms, sends `RST_STREAM(CANCEL=8)`, and polls until `cur.active <= base.active` and `cur.cancelled >= base.cancelled + 1` within 1.6 s.
- **Implementation choice:** process-wide native counters; `active` counts every currently open request stream (including the current `StreamStats` stream), decremented on stream `close`; `cancelled` increments on `close` when `stream.rstCode === 8`.

### G12 — `Collect` summary format and byte accounting
- **Needed:** respond to client-stream `Collect` with one message so runner sees `b"count=3;bytes=33"`.
- **Spec says/omits:** `echo.proto` only says ASCII `count=<N>;bytes=<M>`; `dubbox-1.md` does not define `<M>`.
- **Inference from `runner.py` `client_stream_ok`:** sends three messages of 10, 11, 12 bytes and checks `b"count=3;bytes=33"` in the response payload, i.e. sum of message payload bytes excluding the 5-byte gRPC framing per message and any type encoding.
- **Implementation choice:** parse gRPC frames, count frames and sum decoded message payload lengths, respond with raw ASCII gRPC message `count=N;bytes=M`.

### G13 — `Slow` + `grpc-timeout`: deadline semantics and timing tolerance
- **Needed:** `deadline_stream_ok` sends `grpc-timeout: 200m` plus a far-future `dubbox-deadline`, expects `grpc-status=4` after roughly 200 ms (runner fails if `< 100 ms`), while protobuf comment says `Slow` normally replies after 2 s.
- **Spec says/omits:** envelope deadline is `dubbox-deadline`; `dubbox-1.md` never mentions the gRPC `grpc-timeout` header or its units, nor how it combines with `dubbox-deadline`, nor error code precedence on stream timeout.
- **Inference from `runner.py`/`cases.json`:** `"200m"` is interpreted as 200 milliseconds; effective deadline is min(absolute `dubbox-deadline`, now + parsed `grpc-timeout`); timeout sends trailers-only `grpc-status: 4` (`DEADLINE_EXCEEDED`) and cancels the 2 s response timer.
- **Implementation choice:** parse gRPC timeout units `H/M/S/m/u/n`, use effective deadline, set timer for remaining time on `Slow` (send `DUBBOX_DEADLINE_EXPIRED` trailers-only with grpc code 4), and keep a 2 s success path sending one byte `0x01` when unrestricted.

### G14 — Successful streaming responses need trailers HEADERS, not DATA END_STREAM
- **Needed:** all successful unary/streaming cases end with observable `grpc-status: 0`.
- **Spec says/omits:** §4.4 specifies error trailers/trailers-only; it does not spell out that a successful server-stream must send trailing HEADERS after DATA rather than ending on a DATA frame with END_STREAM.
- **Inference from `runner.py`:** `_read_and_process()` sets `end=True` only for HEADERS with END_STREAM (and RST/GOAWAY); it ignores END_STREAM flag on DATA frames. So without trailing HEADERS `wait_stream()` would time out and `grpc_status()` would be `None`.
- **Implementation choice:** always use Node `stream.respond(..., {waitForTrailers: true})` + `sendTrailers({'grpc-status': '0'})` for successful unary, server-stream, client-stream, bidi, and `StreamStats`.

### G15 — Budget error `policy_id` and fixed `retry_after_ms` are not in §5
- **Needed:** produce `details.policy_id = "budget:tok-budget-3"`, `details.retry_after_ms = "1000"`, top-level `retry_after_ms = 1000` for budget exhaustion.
- **Spec says/omits:** §4.2/§5 require `scope`, `limit`, `retry_after_ms`, fix_hint and forbid `retryable`; §5 does **not** define `policy_id`, its derivation, or how to compute `retry_after_ms` for a token budget; §4.3 example happens to show `policy_id: "budget:tok-budget-3"` with retry_after 1000.
- **Inference from `cases.json` (`error_budget_exhausted`, `budget_calls_exhausted`):** token `id=tok-budget-3`, `calls=3`; details are `{scope:"calls", limit:"3", retry_after_ms:"1000", policy_id:"budget:tok-budget-3"}`, top-level `retry_after_ms: 1000`.
- **Implementation choice:** parse `dubbox-budget` key=value segments; use `policy_id = "budget:" + id`, `limit = calls`, fixed `retry_after_ms = 1000` in body and details.

### G16 — Budget HMAC signature cannot be verified from the spec/fixtures
- **Needed:** decide whether to validate `dubbox-budget` `sig` before returning budget errors.
- **Spec says/omits:** §5 defines `sig = HMAC-SHA256(control-plane key, canonical serialization)` but does not define the key distribution, canonical serialization details, or test secret; `spec/README.md` lists HMAC parameters as an open item. Fixture tokens use `sig=a4f44c04…b97ff` (the schema hash, not a verifiable HMAC for any known key).
- **Inference from fixtures:** runner/cases expect these tokens to parse far enough to produce specific `calls`, `id`, and metadata; no negative signature case exists among the 22.
- **Implementation choice:** validate token shape loosely, parse fields, do not verify HMAC (impossible without key/canonicalization), document as unresolved spec gap.

### G17 — `BudgetCalls` counting scope and interaction with `Budget`
- **Needed:** `budget_calls_exhausted` expects exactly 3 successful calls then stable `DUBBOX_BUDGET_EXHAUSTED` on calls 4+.
- **Spec says/omits:** §5 describes token `calls` consumption but not state scope (per token id, per method, per connection, process lifetime) or how demo endpoints `Budget` vs `BudgetCalls` share state. `echo.proto` says `BudgetCalls` counts by token id; `Budget` always returns exhausted in its comment.
- **Inference from `cases.json`/runner:** both endpoints use the same token id `tok-budget-3`, yet `Budget` must always reject and `BudgetCalls` must allow 3 calls first; therefore counters are endpoint-local in practice and persist across repeated calls in the runner process.
- **Implementation choice:** `Budget` always errors; `BudgetCalls` keeps an in-memory map keyed by token id, increments until `calls` limit, then rejects with the same budget error details.

### G18 — Bridge port contract and `DUBBOX_BRIDGE_BAD_REQUEST` metadata values
- **Needed:** CLI `--bridge-port`, accept legacy requests with no envelope on bridge, reject missing envelope on native; know bridge bad-request metadata values.
- **Spec says/omits:** §7.2/§7.4 require bridge compatibility, structured errors, and `DUBBOX_BRIDGE_BAD_REQUEST` with metadata `backend`, `bridge`; the spec itself does not define the CLI flag/port separation, nor what values `backend`/`bridge` should contain, nor whether bridge accepts requests that also have envelopes.
- **Inference from task/runner:** task fixes `--port`/`--bridge-port`; `runner.py` `legacy_no_envelope` connects a second HTTP/2 client to bridge, sends `{}` headers to `/Echo/Echo`, expects echo + status 0, and verifies native rejects the same no-envelope call.
- **Implementation choice:** second listener in `bridge:true` mode skips envelope validation and echoes; native runs full validation (missing version → `DUBBOX_VERSION_REQUIRED`); malformed gRPC body on bridge emits `DUBBOX_BRIDGE_BAD_REQUEST` with `backend = "dubbox.conformance.v1.Echo"` and `bridge = request path`.

### G19 — Write-method annotation missing; fixture sends non-normative `x-dubbox-method-kind`
- **Needed:** determine which methods are "write" for mandatory idempotency key.
- **Spec says/omits:** §6.1 says write methods are "由 descriptor 注解声明" (declared by descriptor annotation), but `echo.proto` contains only a comment that `Create` is a write method and declares no custom method option. `schema/envelope-headers.schema.json` says `x-dubbox-method-kind` is a **fixture helper field, not an HTTP header**, yet `runner.py`/`cases.json` actually send it as an HTTP header (`x-dubbox-method-kind: write`).
- **Inference from fixtures:** server must ignore the `x-` header per §3 non-`dubbox-` rule and classify `Create` as write from the proto comment.
- **Implementation choice:** hardcode `WRITE_METHODS = new Set(['Create'])`; ignore `x-dubbox-method-kind`.

### G20 — Demo endpoint semantics live in `echo.proto` comments/runner, not in `dubbox-1.md`
- **Needed:** implement `Deny` (always policy denied `pol-deny-pii-region`), `RateLimit` (50 QPS per principal), `TooLarge` (4 MiB), `Budget` (always budget exhausted), `Passthrough` (always unknown/simulated), `StreamStats`, `StreamN` (3 copies), `Hang`, `Slow`, `Collect`, `Chat` (half-duplex after end), `ChatDuplex` (incremental echo).
- **Spec says/omits:** §8 only names `echo.proto`/`cases.json` as conformance contract; the behavioral definitions are in `echo.proto` comments plus assertions embedded in `runner.py`, not in the normative protocol sections. In particular `StreamN` message count, `Chat` half-duplex vs `ChatDuplex` incremental timing, and `Deny` policy_id are fixture-only.
- **Inference from fixtures:** `echo.proto` + `cases.json` expect fields and `runner.py` assertions (e.g. `StreamStats` exact ASCII, `full_duplex_ok` waits for each echo before half-close, `RateLimit` must reject within 55 sequential calls).
- **Implementation choice:** route by method name with the semantics described above; stream full-duplex by parsing complete gRPC frames from incoming DATA chunks and writing each echo frame immediately.

### G21 — HTTP `:status` for gRPC-shape errors is not specified
- **Needed:** choose response `:status` for trailers-only errors.
- **Spec says/omits:** §4.1/§4.3 define HTTP status mapping for the **JSON form**; §4.4 says gRPC form errors travel in trailers or trailers-only response, but does not state whether `:status` should be 200 or the mapped HTTP code (e.g. 400/413/429).
- **Inference from `runner.py`:** `expect_error()` never asserts `:status`; it only reads gRPC/trailer headers, so either would pass the runner.
- **Implementation choice:** use `:status: 200` (typical gRPC-over-HTTP/2 trailers-only convention) and encode all error semantics in headers/trailers.

### G22 — Precedence when multiple envelope violations occur together
- **Needed:** deterministic order of validation checks.
- **Spec says/omits:** §4.5 specifies runtime order envelope → method deny → max_message_bytes → max_rate → handler, but §3/§4.2 do not state precedence among missing version, missing deadline, bad schema hash, unknown header, client principal, and missing idempotency key if several are violated at once. All 22 cases violate only one rule at a time.
- **Inference from cases:** each reject fixture isolates one violation; missing-envelope legacy native test only checks non-zero status, not reason.
- **Implementation choice:** unknown `dubbox-*` → client `dubbox-principal` → version → deadline syntax/expiry → schema hash → unknown method path → write idempotency key → method deny → size → rate limit → handler.

### G23 — Idempotent replay storage scope is undefined
- **Needed:** satisfy `unary_create_idempotent` ("same key replayed must return same object").
- **Spec says/omits:** §3/§6 say same key repeated call MUST be idempotent but do not define replay cache key scope, TTL, concurrent key handling, or whether payload equality is required.
- **Inference from runner:** `unary_create_idempotent` sends the identical golden message twice with the same key and checks the echoed message equals golden; because `Echo/Create` is byte echo, stateless echo already yields the same object.
- **Implementation choice:** no idempotency cache is kept; stateless byte echo satisfies the fixture.

### G24 — Fixture coverage is only gRPC binary form; other protocol forms untested
- **Needed:** implement standalone conformance server for all 22 cases.
- **Spec says/omits:** §2 defines Binary (`/dubbox/...`), gRPC-compatible, and JSON/SSE forms; `runner.py` docstring explicitly limits itself to gRPC binary form with prior-knowledge h2c and cannot test Connect/JSON/gRPC-Web matrices.
- **Inference from runner:** only `content-type: application/grpc` POST requests with h2c prior knowledge are exercised; gateways/JSON error bodies/SSE are not covered by these 22.
- **Implementation choice:** server listens plaintext HTTP/2 (`http2.createServer`) on loopback, routes both `/pkg.Service/Method` and `/dubbox/pkg.Service/Method`, and emits gRPC-framed responses; JSON HTTP/1.1/SSE forms and anti-DoS frame-rate limits from §2 rule 5 are not exercised/implemented beyond HTTP/2 settings (`maxConcurrentStreams=100`, `maxHeaderListSize=16384`).
