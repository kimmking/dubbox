//! Dubbox/1 Rust 服务端实现（主题 19：第二种服务端语言实现，验证规范可复现性）：
//! 独立于 Java `H2Server` 与 Node 洁净室（`experiments/p12-cleanroom/server.mjs`）的第三种服务端，
//! 仅用 `h2::server` + `tokio` 实现 `spec/conformance/cases.json` 28 用例的全部端点与错误语义。
//!
//! 用法：
//!   dubbox-server --port <nativePort> [--bridge-port <bridgePort>] [--host 127.0.0.1]
//!                 [--tls-cert server.pem --tls-key server.key --tls-ca ca.pem]
//!   不带 --tls-* 时监听明文 h2c（prior knowledge，与 `runner.py` / Node 洁净室同口径）；
//!   带 --tls-* 时做 mTLS（needClientAuth，同 Java `ConformanceServer`）。
//!   端口就绪后打印 `READY dubbox-rust-server port=<p> bridge=<b>`。
//!
//! 覆盖范围（与 cases.json 28 用例对齐）：
//!   Echo / Create / TooLarge / Echo.Budget / Echo.BudgetCalls / Echo.Deny / Echo.Passthrough /
//!   Echo.RateLimit(50 qps) / Echo.StreamStats / Echo.StreamN / Echo.Chat / Echo.Collect /
//!   Echo.Slow / Echo.ChatDuplex / Echo.Hang；信封校验（§3 规则 5 固定优先级）、
//!   预算令牌验签（§5）、幂等重放与冲突（§6.1，进程内存储）、4 MiB 上限、404/方法未知。
//!
//! 边界：不实现 B4 流控窗口微调、记录账本、策略引擎；`StreamStats` 只统计活跃/取消流数
//! （与 Node 洁净室同口径）；明文模式下 `grpc-timeout` 与 `dubbox-deadline` 取更早者（GA-13）。

use std::collections::{BTreeMap, HashMap};
use std::net::SocketAddr;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use bytes::Bytes;
use http::{HeaderMap, HeaderName, HeaderValue, Request, Response, StatusCode};
use tokio::net::TcpListener;

const SERVICE: &str = "dubbox.conformance.v1.Echo";
const REGISTRY_HASH: &str = "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc";
const MAX_MESSAGE_BYTES: u64 = 4 * 1024 * 1024;
const RATE_LIMIT_QPS: u64 = 50;
const RATE_LIMIT_RETRY_AFTER_MS: u64 = 20;

const KNOWN_ENVELOPE: &[&str] = &[
    "dubbox-version", "dubbox-deadline", "dubbox-schema-hash", "dubbox-idempotency-key",
    "dubbox-budget", "dubbox-principal", "dubbox-tenant", "dubbox-intent",
    "dubbox-delegation", "dubbox-retry-budget",
];

/// 成功/错误共享的运行状态（进程内）。
struct Shared {
    stats: Arc<Stats>,
    rate: Mutex<HashMap<String, Bucket>>,
    budget_counts: Mutex<HashMap<String, u64>>,
    idem: Mutex<HashMap<String, IdemEntry>>,
    budget_key: Vec<u8>,
}

#[derive(Default)]
struct Stats {
    active: AtomicU64,
    cancelled: AtomicU64,
}

struct Bucket {
    tokens: f64,
    last_ms: u128,
}

struct IdemEntry {
    fingerprint: String,
    body: Vec<u8>,
}

fn now_ms() -> u128 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis()).unwrap_or(0)
}

fn now_sec() -> i64 {
    (now_ms() / 1000) as i64
}

fn test_budget_key() -> Vec<u8> {
    (0u8..32).collect()
}

#[derive(Clone, Debug)]
struct ErrDef {
    reason: &'static str,
    grpc_code: i32,
    #[allow(dead_code)]
    grpc: &'static str,
    #[allow(dead_code)]
    message: &'static str,
    retryable: bool,
    retry_after_ms: u64,
    fix_hint: &'static str,
    details: BTreeMap<String, String>,
}

fn err_def(reason: &str) -> ErrDef {
    let (code, grpc, msg, fix): (i32, &str, &str, &str) = match reason {
        "DUBBOX_VERSION_REQUIRED" => (3, "invalid_argument", "dubbox-version is required", "Add dubbox-version: 1 to the request headers."),
        "DUBBOX_VERSION_UNSUPPORTED" => (3, "invalid_argument", "unsupported dubbox-version", "Use dubbox-version 1."),
        "DUBBOX_DEADLINE_REQUIRED" => (3, "invalid_argument", "dubbox-deadline is required", "Set dubbox-deadline to an absolute Unix millisecond timestamp."),
        "DUBBOX_DEADLINE_INVALID" => (3, "invalid_argument", "dubbox-deadline is invalid", "Use a decimal absolute Unix millisecond timestamp."),
        "DUBBOX_DEADLINE_EXPIRED" => (4, "deadline_exceeded", "deadline expired before call started", "Re-issue the call with a future dubbox-deadline."),
        "DUBBOX_SCHEMA_HASH_REQUIRED" => (3, "invalid_argument", "dubbox-schema-hash is required", "Attach the SHA-256 of the service descriptor set."),
        "DUBBOX_SCHEMA_MISMATCH" => (3, "invalid_argument", "schema hash mismatch", "Regenerate the client stub from the published descriptor."),
        "DUBBOX_IDEMPOTENCY_KEY_REQUIRED" => (3, "invalid_argument", "write method requires dubbox-idempotency-key", "Attach a stable dubbox-idempotency-key to make the write retry-safe."),
        "DUBBOX_UNKNOWN_HEADER" => (3, "invalid_argument", "unknown dubbox header", "Remove the unknown dubbox-* header or upgrade the client SDK."),
        "DUBBOX_PRINCIPAL_CLIENT_SUPPLIED" => (7, "permission_denied", "principal is transport-injected", "Remove the header; principal is injected from the mTLS layer only."),
        "DUBBOX_POLICY_DENIED" => (7, "permission_denied", "denied by policy", "Request an exemption via the control plane (policy_id below)."),
        "DUBBOX_BUDGET_EXHAUSTED" => (8, "resource_exhausted", "budget calls exhausted", "Do not retry this call; request a new budget token from the control plane."),
        "DUBBOX_UNKNOWN_METHOD" => (5, "not_found", "unknown method", "Call a method declared in the service descriptor."),
        "DUBBOX_MESSAGE_TOO_LARGE" => (8, "resource_exhausted", "message exceeds max_message_bytes", "Split the payload or raise policy max_message_bytes via the control plane."),
        "DUBBOX_RATE_LIMITED" => (8, "resource_exhausted", "rate limit exceeded", "Back off for retry_after_ms, then retry; reduce the call rate for this method/principal."),
        "DUBBOX_INTERNAL" => (13, "internal", "internal error", "Inspect the server logs."),
        "DUBBOX_SIMULATED" => (2, "unknown", "simulated backend failure", "Inspect the backend service logs; the original grpc code is preserved."),
        "DUBBOX_BUDGET_INVALID" => (3, "invalid_argument", "budget token invalid", "Request a fresh dubbox-budget token from the control plane; do not edit or reuse expired tokens."),
        "DUBBOX_IDEMPOTENCY_CONFLICT" => (6, "already_exists", "idempotency key conflict", "Use a new dubbox-idempotency-key for a different request payload."),
        _ => (13, "internal", "internal error", "Inspect the server logs."),
    };
    ErrDef {
        reason: Box::leak(reason.to_owned().into_boxed_str()),
        grpc_code: code,
        grpc: Box::leak(grpc.to_owned().into_boxed_str()),
        message: Box::leak(msg.to_owned().into_boxed_str()),
        retryable: reason == "DUBBOX_RATE_LIMITED",
        retry_after_ms: if reason == "DUBBOX_BUDGET_EXHAUSTED" { 1000 } else if reason == "DUBBOX_RATE_LIMITED" { RATE_LIMIT_RETRY_AFTER_MS } else { 0 },
        fix_hint: Box::leak(fix.to_owned().into_boxed_str()),
        details: BTreeMap::new(),
    }
}

fn err(reason: &str, details: &[(&str, String)]) -> ErrDef {
    let mut d = err_def(reason);
    for (k, v) in details {
        d.details.insert(k.to_string(), v.clone());
    }
    d
}

fn map_headers(map: &HeaderMap) -> BTreeMap<String, String> {
    let mut out = BTreeMap::new();
    for (k, v) in map {
        let key = k.as_str().to_ascii_lowercase();
        let val = v.to_str().unwrap_or("").to_string();
        out.entry(key).and_modify(|e: &mut String| {
            e.push_str(", ");
            e.push_str(&val);
        }).or_insert(val);
    }
    out
}

fn header_str<'a>(h: &'a BTreeMap<String, String>, name: &str) -> Option<&'a str> {
    h.get(name).map(|s| s.as_str())
}

fn parse_path(raw: &str) -> Option<(String, String)> {
    let mut p = raw;
    if let Some(q) = p.find('?') {
        p = &p[..q];
    }
    if let Some(rest) = p.strip_prefix("/dubbox/") {
        let owned = format!("/{rest}");
        return parse_path(&owned);
    }
    let mut it = p.strip_prefix('/')?.split('/');
    let svc = it.next()?;
    let method = it.next()?;
    if it.next().is_some() || svc.is_empty() || method.is_empty() {
        return None;
    }
    Some((svc.to_string(), method.to_string()))
}

fn is_grpc(h: &BTreeMap<String, String>) -> bool {
    header_str(h, "content-type").map(|ct| ct.starts_with("application/grpc")).unwrap_or(false)
}

fn is_write_method(m: &str) -> bool {
    matches!(m, "Create" | "IdempotentWrite")
}

/// 信封校验（spec §3 规则 5 固定优先级）；返回 None 表示通过。
fn validate_envelope(h: &BTreeMap<String, String>) -> Option<ErrDef> {
    // 1. 客户端自设 principal 优先（spec 0.6 GA-22）
    if h.contains_key("dubbox-principal") {
        return Some(err("DUBBOX_PRINCIPAL_CLIENT_SUPPLIED", &[]));
    }
    // 2. 未知 dubbox-* 头
    for k in h.keys() {
        if k.starts_with("dubbox-") && !KNOWN_ENVELOPE.contains(&k.as_str()) {
            return Some(err("DUBBOX_UNKNOWN_HEADER", &[("header", k.clone())]));
        }
    }
    // 3. version
    match header_str(h, "dubbox-version") {
        None | Some("") => return Some(err("DUBBOX_VERSION_REQUIRED", &[])),
        Some(v) if v != "1" => return Some(err("DUBBOX_VERSION_UNSUPPORTED", &[("version", v.to_string())])),
        _ => {}
    }
    // 4. deadline
    let dl_raw = match header_str(h, "dubbox-deadline") {
        None | Some("") => return Some(err("DUBBOX_DEADLINE_REQUIRED", &[])),
        Some(v) => v,
    };
    if !dl_raw.bytes().all(|b| b.is_ascii_digit()) || dl_raw.len() > 18 {
        return Some(err("DUBBOX_DEADLINE_INVALID", &[("value", dl_raw.to_string())]));
    }
    let dl: i64 = match dl_raw.parse() {
        Ok(v) => v,
        Err(_) => return Some(err("DUBBOX_DEADLINE_INVALID", &[("value", dl_raw.to_string())])),
    };
    if dl < now_ms() as i64 {
        return Some(err("DUBBOX_DEADLINE_EXPIRED", &[("deadline_ms", dl_raw.to_string())]));
    }
    // 5. schema hash
    match header_str(h, "dubbox-schema-hash") {
        None | Some("") => return Some(err("DUBBOX_SCHEMA_HASH_REQUIRED", &[])),
        Some(v) if v != REGISTRY_HASH => {
            return Some(err("DUBBOX_SCHEMA_MISMATCH", &[
                ("expected_hash", REGISTRY_HASH.to_string()),
                ("actual_hash", v.to_string()),
            ]));
        }
        _ => {}
    }
    None
}

/// 预算令牌验签（spec 0.8 §5 规则 2）；返回 None 表示通过。
fn verify_budget(h: &BTreeMap<String, String>, key: &[u8]) -> Option<ErrDef> {
    let token = match header_str(h, "dubbox-budget") {
        None => return None,
        Some(t) => t,
    };
    match dubbox::budget::parse(token, &single_key("k1", key), now_sec()) {
        Ok(_) => None,
        Err(e) => {
            let cause = e.details.get("cause").cloned().unwrap_or_else(|| "malformed".to_string());
            let mut d = vec![("cause", cause)];
            if let Some(id) = e.details.get("token_id") {
                d.push(("token_id", id.clone()));
            }
            Some(err("DUBBOX_BUDGET_INVALID", &d))
        }
    }
}

fn single_key(kid: &str, key: &[u8]) -> HashMap<String, Vec<u8>> {
    let mut m = HashMap::new();
    m.insert(kid.to_string(), key.to_vec());
    m
}

fn parse_grpc_frames(body: &[u8]) -> Option<Vec<Vec<u8>>> {
    let mut out = Vec::new();
    let mut off = 0;
    while off < body.len() {
        if off + 5 > body.len() || body[off] != 0 {
            return None;
        }
        let n = u32::from_be_bytes([body[off + 1], body[off + 2], body[off + 3], body[off + 4]]) as usize;
        if off + 5 + n > body.len() {
            return None;
        }
        out.push(body[off + 5..off + 5 + n].to_vec());
        off += 5 + n;
    }
    Some(out)
}

/// 请求体形态：gRPC 帧（runner / Node 洁净室口径）或裸消息体（Java HttpClientTransport 口径）。
enum Shape { Framed(Vec<Vec<u8>>), Raw(Vec<u8>) }

fn classify_body(body: &[u8]) -> Shape {
    match parse_grpc_frames(body) {
        Some(ms) if !ms.is_empty() || body.is_empty() => Shape::Framed(ms),
        _ => Shape::Raw(body.to_vec()),
    }
}

fn first_msg(shape: &Shape) -> Vec<u8> {
    match shape {
        Shape::Framed(ms) => ms.first().cloned().unwrap_or_default(),
        Shape::Raw(b) => b.clone(),
    }
}

fn reply_echo(shape: &Shape, grpc_shape: bool) -> Vec<u8> {
    if grpc_shape {
        // gRPC 兼容形态：总是 5 字节帧（请求若是 Raw 则直接包，Framed 则取首条消息再包）
        match shape {
            Shape::Framed(_) => grpc_frame(&first_msg(shape)),
            Shape::Raw(b) => grpc_frame(b),
        }
    } else {
        // Binary / 明文试验形态：按请求形态原样回显（不额外加帧）
        match shape {
            Shape::Framed(_) => grpc_frame(&first_msg(shape)),
            Shape::Raw(b) => b.clone(),
        }
    }
}

fn grpc_frame(msg: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(5 + msg.len());
    out.push(0);
    out.extend_from_slice(&(msg.len() as u32).to_be_bytes());
    out.extend_from_slice(msg);
    out
}

fn trailer_headers(d: &ErrDef) -> HeaderMap {
    let mut hm = HeaderMap::new();
    hm.insert(HeaderName::from_static("content-type"), HeaderValue::from_static("application/grpc"));
    hm.insert(HeaderName::from_static("grpc-status"), HeaderValue::from_str(&d.grpc_code.to_string()).unwrap());
    hm.insert(HeaderName::from_static("grpc-message"), HeaderValue::from_str(d.fix_hint).unwrap_or(HeaderValue::from_static("error")));
    hm.insert(HeaderName::from_static("dubbox-error-code"), HeaderValue::from_str(d.reason).unwrap());
    hm.insert(HeaderName::from_static("dubbox-error-retryable"), HeaderValue::from_static(if d.retryable { "true" } else { "false" }));
    hm.insert(HeaderName::from_static("dubbox-error-retry-after-ms"),
              HeaderValue::from_str(&d.retry_after_ms.to_string()).unwrap());
    hm.insert(HeaderName::from_static("dubbox-error-fix-hint"), HeaderValue::from_str(d.fix_hint).unwrap_or(HeaderValue::from_static("error")));
    // 同时写入 trailers 头名（gRPC trailers-only 语义：头里已含所有字段，客户端按 spec §4.4 读取）
    for (k, v) in &d.details {
        if let (Ok(n), Ok(v)) = (
            HeaderName::from_bytes(format!("dubbox-error-details-{k}").as_bytes()),
            HeaderValue::from_str(v),
        ) {
            hm.insert(n, v);
        }
    }
    hm
}

/// 发送 trailers-only 错误（:status 200 + 全部头，END_STREAM）。
fn send_trailers_only(mut respond: h2::server::SendResponse<Bytes>, d: &ErrDef) {
    let hm = trailer_headers(d);
    let mut b = Response::builder().status(StatusCode::OK);
    for (k, v) in &hm {
        b = b.header(k, v);
    }
    let resp = match b.body(()) {
        Ok(r) => r,
        Err(e) => { eprintln!("trailers_only body err: {e}"); return; }
    };
    if let Err(e) = respond.send_response(resp, true) {
        eprintln!("trailers_only send_response err: {e}");
    }
}




async fn handle_request(
    shared: Arc<Shared>,
    req: Request<h2::RecvStream>,
    mut respond: h2::server::SendResponse<Bytes>,
    bridge: bool,
) {
    let (parts, mut recv) = req.into_parts();
    let path = parts.uri.path().to_string();
    let hdr_map = map_headers(&parts.headers);
    let arrival_ms = now_ms();
    let grpc_shape = is_grpc(&hdr_map);
    let trace = std::env::var("DUBBOX_SERVER_TRACE").is_ok();
    if trace {
        eprintln!("REQ {path} headers={:?}", hdr_map.keys().collect::<Vec<_>>());
    }

    // 路径解析：service/method
    let parsed = parse_path(&path);
    let (service, method) = match &parsed {
        Some((s, m)) => (s.clone(), m.clone()),
        None => {
            // 非法路径 → UNKNOWN_METHOD
            let d = err("DUBBOX_UNKNOWN_METHOD", &[("method", path.trim_start_matches('/').to_string())]);
            send_trailers_only(respond, &d);
            return;
        }
    };

    // 信封校验（bridge 端点跳过）
    let env_err = if bridge { None } else { validate_envelope(&hdr_map) };
    // 预算令牌验签（在信封校验通过后；spec §3 规则 5 / §4.5 顺序）
    let budget_err = if env_err.is_none() {
        verify_budget(&hdr_map, &shared.budget_key)
    } else {
        None
    };
    let known_method = service == SERVICE;

    // Hang：流立即建立并等待取消/截止（即使信封校验失败？spec：先校验 → 拒绝；仅合法请求才挂起）
    if env_err.is_none() && budget_err.is_none() && known_method && method == "Hang" {
        let dl = effective_deadline(&hdr_map, arrival_ms);
        let active = shared.stats.active.fetch_add(1, Ordering::SeqCst) + 1;
        let _ = active;
        // 发送响应头（不结束），等待 deadline 或客户端取消
        let resp = Response::builder().status(StatusCode::OK).header("content-type", "application/grpc").body(()).unwrap();
        let Ok(mut stream) = respond.send_response(resp, false) else {
            shared.stats.active.fetch_sub(1, Ordering::SeqCst);
            return;
        };
        let cancelled_flag = Arc::new(AtomicBool::new(false));
        let cf = cancelled_flag.clone();
        let dl_task = tokio::time::timeout(Duration::from_millis(remaining_ms(dl)), async {
            // 读请求体直至 EOF（客户端未 CloseSend 时会阻塞）
            while let Some(c) = recv.data().await {
                if c.is_err() { cf.store(true, Ordering::SeqCst); break; }
            }
        });
        // 同时监控客户端是否 RST_STREAM（h2 在 receive 端报错或用 poll_reset）
        let reset = std::future::poll_fn(|cx| stream.poll_reset(cx));
        tokio::select! {
            _ = dl_task => {
                if cancelled_flag.load(Ordering::SeqCst) {
                    // 客户端 RST_STREAM(CANCEL) 使 recv.data() 报错返回 → 记 cancelled
                    shared.stats.cancelled.fetch_add(1, Ordering::SeqCst);
                } else {
                    let d = err("DUBBOX_DEADLINE_EXPIRED", &[("deadline_ms", dl.to_string())]);
                    let _ = send_trailers_err(&mut stream, &d);
                }
                shared.stats.active.fetch_sub(1, Ordering::SeqCst);
            }
            r = reset => {
                if matches!(r, Ok(h2::Reason::CANCEL)) || r.is_err() {
                    shared.stats.cancelled.fetch_add(1, Ordering::SeqCst);
                }
                shared.stats.active.fetch_sub(1, Ordering::SeqCst);
            }
        }
        return;
    }

    // ChatDuplex：必须在缓冲请求体之前处理（需增量回显，不等待 END_STREAM）
    if env_err.is_none() && budget_err.is_none() && known_method && method == "ChatDuplex" {
        let resp = Response::builder().status(StatusCode::OK).header("content-type", "application/grpc").body(()).unwrap();
        let Ok(mut stream) = respond.send_response(resp, false) else { return; };
        let mut pending = Vec::new();
        let mut total = 0usize;
        'outer: while let Some(chunk) = recv.data().await {
            match chunk {
                Ok(c) => {
                    total += c.len();
                    if total > MAX_MESSAGE_BYTES as usize { break; }
                    pending.extend_from_slice(&c);
                    loop {
                        if pending.len() < 5 { break; }
                        let n = u32::from_be_bytes([pending[1], pending[2], pending[3], pending[4]]) as usize;
                        if pending.len() < 5 + n { break; }
                        let frame: Vec<u8> = pending.drain(..5 + n).collect();
                        if stream.send_data(Bytes::from(frame), false).is_err() { break 'outer; }
                    }
                    let _ = recv.flow_control().release_capacity(c.len());
                }
                Err(_) => break,
            }
        }
        let mut tr = HeaderMap::new();
        tr.insert(HeaderName::from_static("grpc-status"), HeaderValue::from_static("0"));
        let _ = stream.send_trailers(tr);
        return;
    }

    // buffer 请求体（上限 4MiB；超过后继续读但不保存，最终报 MESSAGE_TOO_LARGE）
    let mut body = Vec::new();
    let mut over_limit = false;
    let mut total: u64 = 0;
    while let Some(chunk) = recv.data().await {
        match chunk {
            Ok(c) => {
                total += c.len() as u64;
                if total > MAX_MESSAGE_BYTES {
                    over_limit = true;
                    body.clear();
                } else if !over_limit {
                    body.extend_from_slice(&c);
                }
                let _ = recv.flow_control().release_capacity(c.len());
            }
            Err(_) => break,
        }
    }

    if let Some(d) = env_err {
        send_trailers_only(respond, &d);
        return;
    }
    if let Some(d) = budget_err {
        send_trailers_only(respond, &d);
        return;
    }
    if !known_method || !is_known_method(&method) {
        let d = err("DUBBOX_UNKNOWN_METHOD", &[("method", format!("{service}/{method}"))]);
        send_trailers_only(respond, &d);
        return;
    }
    // 写方法无幂等键
    if is_write_method(&method) && header_str(&hdr_map, "dubbox-idempotency-key").map(|s| s.is_empty()).unwrap_or(true) {
        let d = err("DUBBOX_IDEMPOTENCY_KEY_REQUIRED", &[("method", format!("{service}/{method}"))]);
        send_trailers_only(respond, &d);
        return;
    }
    if over_limit {
        let d = err("DUBBOX_MESSAGE_TOO_LARGE", &[
            ("limit_bytes", MAX_MESSAGE_BYTES.to_string()),
            ("actual_bytes", total.to_string()),
        ]);
        send_trailers_only(respond, &d);
        return;
    }

    // 幂等重放/冲突（IdempotentWrite；spec §6.1）
    if method == "IdempotentWrite" {
        let key = header_str(&hdr_map, "dubbox-idempotency-key").unwrap_or("").to_string();
        let fp = sha256_hex(&body);
        let scope = format!("|{service}/{method}|{key}");
        enum IdemOutcome { Conflict, Replay(Vec<u8>), First }
        let outcome = {
            let mut g = shared.idem.lock().unwrap();
            match g.get(&scope) {
                Some(prev) if prev.fingerprint != fp => IdemOutcome::Conflict,
                Some(prev) => IdemOutcome::Replay(prev.body.clone()),
                None => {
                    let payload = first_msg(&classify_body(&body));
                    g.insert(scope, IdemEntry { fingerprint: fp, body: payload });
                    IdemOutcome::First
                }
            }
        };
        match outcome {
            IdemOutcome::Conflict => {
                let d = err("DUBBOX_IDEMPOTENCY_CONFLICT", &[
                    ("method", format!("{service}/{method}")),
                    ("key", key),
                ]);
                send_trailers_only(respond, &d);
            }
            IdemOutcome::Replay(msg) => {
                send_ok(respond, &BTreeMap::new(), grpc_frame(&msg), Some(("dubbox-idempotent-replay", "true"))).await;
            }
            IdemOutcome::First => {
                let payload = first_msg(&classify_body(&body));
                send_ok(respond, &BTreeMap::new(), grpc_frame(&payload), None).await;
            }
        }
        return;
    }

    // 业务端点
    match method.as_str() {
        "Deny" => {
            let d = err("DUBBOX_POLICY_DENIED", &[("policy_id", "pol-deny-pii-region".to_string())]);
            send_trailers_only(respond, &d);
        }
        "Passthrough" => {
            send_trailers_only(respond, &err("DUBBOX_SIMULATED", &[]));
        }
        "Budget" => {
            let (id, calls) = parse_budget_token(header_str(&hdr_map, "dubbox-budget"));
            let d = err("DUBBOX_BUDGET_EXHAUSTED", &[
                ("scope", "calls".to_string()),
                ("limit", calls.to_string()),
                ("retry_after_ms", "1000".to_string()),
                ("policy_id", format!("budget:{id}")),
            ]);
            send_trailers_only(respond, &d);
        }
        "BudgetCalls" => {
            let (id, calls) = parse_budget_token(header_str(&hdr_map, "dubbox-budget"));
            let ok = {
                let mut g = shared.budget_counts.lock().unwrap();
                let used = *g.get(&id).unwrap_or(&0);
                if used < calls {
                    g.insert(id.clone(), used + 1);
                    true
                } else {
                    false
                }
            };
            if ok {
                let shape = classify_body(&body);
                send_ok(respond, &BTreeMap::new(), reply_echo(&shape, grpc_shape), None).await;
            } else {
                let d = err("DUBBOX_BUDGET_EXHAUSTED", &[
                    ("scope", "calls".to_string()),
                    ("limit", calls.to_string()),
                    ("retry_after_ms", "1000".to_string()),
                    ("policy_id", format!("budget:{id}")),
                ]);
                send_trailers_only(respond, &d);
            }
        }
        "RateLimit" => {
            let principal = header_str(&hdr_map, "dubbox-principal").unwrap_or("anonymous");
            if !allow_rate(&shared.rate, &format!("{service}/{method}"), principal, now_ms()) {
                let d = err("DUBBOX_RATE_LIMITED", &[
                    ("limit_qps", RATE_LIMIT_QPS.to_string()),
                    ("retry_after_ms", RATE_LIMIT_RETRY_AFTER_MS.to_string()),
                ]);
                send_trailers_only(respond, &d);
                return;
            }
            let shape = classify_body(&body);
            send_ok(respond, &BTreeMap::new(), reply_echo(&shape, grpc_shape), None).await;
        }
        "TooLarge" | "Echo" | "Create" => {
            let shape = classify_body(&body);
            send_ok(respond, &BTreeMap::new(), reply_echo(&shape, grpc_shape), None).await;
        }
        "StreamStats" => {
            let payload = format!("active={};cancelled={}",
                shared.stats.active.load(Ordering::SeqCst), shared.stats.cancelled.load(Ordering::SeqCst));
            let payload_bytes = if grpc_shape { grpc_frame(payload.as_bytes()) } else { payload.into_bytes() };
            send_ok(respond, &BTreeMap::new(), payload_bytes, None).await;
        }
        "StreamN" => {
            let shape = classify_body(&body);
            let msg = first_msg(&shape);
            let mut frames = Vec::new();
            for _ in 0..3 { frames.extend_from_slice(&grpc_frame(&msg)); }
            send_with_trailers(respond, &BTreeMap::new(), frames, None, true).await;
        }
        "Chat" => {
            let shape = classify_body(&body);
            let msgs = match &shape { Shape::Framed(ms) => ms.clone(), Shape::Raw(b) => vec![b.clone()] };
            let mut frames = Vec::new();
            for m in &msgs { frames.extend_from_slice(&grpc_frame(m)); }
            send_with_trailers(respond, &BTreeMap::new(), frames, None, true).await;
        }
        "Collect" => {
            let shape = classify_body(&body);
            let msgs = match &shape { Shape::Framed(ms) => ms.clone(), Shape::Raw(b) => vec![b.clone()] };
            let nbytes: usize = msgs.iter().map(|m| m.len()).sum();
            let payload = format!("count={};bytes={}", msgs.len(), nbytes);
            send_with_trailers(respond, &BTreeMap::new(), grpc_frame(payload.as_bytes()), None, true).await;
        }
        "Slow" => {
            let dl = effective_deadline(&hdr_map, arrival_ms);
            let remaining = remaining_ms(dl);
            if remaining <= 2000 {
                tokio::time::sleep(Duration::from_millis(remaining)).await;
                let d = err("DUBBOX_DEADLINE_EXPIRED", &[("deadline_ms", dl.to_string())]);
                send_trailers_only(respond, &d);
            } else {
                tokio::time::sleep(Duration::from_millis(2000)).await;
                send_ok(respond, &BTreeMap::new(), grpc_frame(&[0x01]), None).await;
            }
        }
        _ => {
            let d = err("DUBBOX_UNKNOWN_METHOD", &[("method", format!("{service}/{method}"))]);
            send_trailers_only(respond, &d);
        }
    }
}

fn is_known_method(m: &str) -> bool {
    matches!(m, "Echo" | "Create" | "Deny" | "RateLimit" | "TooLarge" | "Budget" | "BudgetCalls" |
                "Passthrough" | "StreamStats" | "StreamN" | "Chat" | "Collect" | "Slow" | "ChatDuplex" |
                "Hang" | "IdempotentWrite")
}

fn parse_budget_token(v: Option<&str>) -> (String, u64) {
    let s = match v { Some(s) => s, None => return ("unknown".to_string(), 0) };
    let mut id = "unknown".to_string();
    let mut calls = 0u64;
    for part in s.split(';') {
        if let Some(eq) = part.find('=') {
            let k = &part[..eq];
            let val = &part[eq + 1..];
            if k == "id" { id = val.to_string(); }
            if k == "calls" { calls = val.parse().unwrap_or(0); }
        }
    }
    (id, calls)
}

fn allow_rate(rate: &Mutex<HashMap<String, Bucket>>, method: &str, principal: &str, now: u128) -> bool {
    let key = format!("{method}\0{principal}");
    let mut g = rate.lock().unwrap();
    let b = g.entry(key).or_insert_with(|| Bucket { tokens: RATE_LIMIT_QPS as f64, last_ms: now });
    let elapsed = now.saturating_sub(b.last_ms);
    if elapsed > 0 {
        b.tokens = (b.tokens + (elapsed as f64 / 1000.0) * RATE_LIMIT_QPS as f64).min(RATE_LIMIT_QPS as f64);
        b.last_ms = now;
    }
    if b.tokens >= 1.0 {
        b.tokens -= 1.0;
        true
    } else {
        false
    }
}

fn parse_grpc_timeout_ms(v: &str) -> Option<u64> {
    let (digits, unit) = v.split_at(v.len().saturating_sub(1));
    if digits.is_empty() || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let n: u64 = digits.parse().ok()?;
    let mult = match unit {
        "H" => 3600 * 1000,
        "M" => 60 * 1000,
        "S" => 1000,
        "m" => 1,
        "u" => return Some(n / 1000),
        "n" => return Some(n / 1_000_000),
        _ => return None,
    };
    Some(n * mult)
}

fn effective_deadline(h: &BTreeMap<String, String>, arrival_ms: u128) -> i128 {
    let mut dl: i128 = i128::MAX;
    if let Some(raw) = header_str(h, "dubbox-deadline") {
        if raw.bytes().all(|b| b.is_ascii_digit()) {
            if let Ok(v) = raw.parse::<i128>() {
                dl = v;
            }
        }
    }
    if let Some(t) = header_str(h, "grpc-timeout") {
        if let Some(ms) = parse_grpc_timeout_ms(t) {
            dl = dl.min(arrival_ms as i128 + ms as i128);
        }
    }
    dl
}

fn remaining_ms(dl: i128) -> u64 {
    let now = now_ms() as i128;
    if dl == i128::MAX { 60_000 } else { (dl - now).max(0) as u64 }
}

async fn send_ok(
    respond: h2::server::SendResponse<Bytes>,
    extra: &BTreeMap<String, String>,
    body: Vec<u8>,
    hdr_extra: Option<(&str, &str)>,
) {
    send_with_trailers(respond, extra, body, hdr_extra, true).await
}

/// `with_grpc_status=true`：流式响应以 trailing HEADERS(`grpc-status: 0`) 结束（spec §4.4 GA-14）；
/// `false`：unary 成功响应 DATA+END_STREAM 结束，不带 grpc-status（runner unary 断言）。
async fn send_with_trailers(
    mut respond: h2::server::SendResponse<Bytes>,
    extra: &BTreeMap<String, String>,
    body: Vec<u8>,
    hdr_extra: Option<(&str, &str)>,
    with_grpc_status: bool,
) {
    let mut b = Response::builder().status(StatusCode::OK).header("content-type", "application/grpc");
    for (k, v) in extra {
        b = b.header(k.as_str(), v.as_str());
    }
    if let Some((k, v)) = hdr_extra {
        b = b.header(k, v);
    }
    let resp = match b.body(()) {
        Ok(r) => r,
        Err(_) => return,
    };
    let Ok(mut stream) = respond.send_response(resp, false) else { return; };
    if with_grpc_status {
        if !body.is_empty() {
            if stream.send_data(Bytes::from(body), false).is_err() { return; }
        }
        let mut tr = HeaderMap::new();
        tr.insert(HeaderName::from_static("grpc-status"), HeaderValue::from_static("0"));
        let _ = stream.send_trailers(tr);
    } else if !body.is_empty() {
        let _ = stream.send_data(Bytes::from(body), true);
    } else {
        let _ = stream.send_data(Bytes::new(), true);
    }
}

fn send_trailers_err(stream: &mut h2::SendStream<Bytes>, d: &ErrDef) -> Result<(), h2::Error> {
    let mut tr = HeaderMap::new();
    tr.insert(HeaderName::from_static("grpc-status"), HeaderValue::from_str(&d.grpc_code.to_string()).unwrap());
    tr.insert(HeaderName::from_static("grpc-message"),
               HeaderValue::from_str(d.fix_hint).unwrap_or(HeaderValue::from_static("error")));
    tr.insert(HeaderName::from_static("dubbox-error-code"), HeaderValue::from_str(d.reason).unwrap());
    tr.insert(HeaderName::from_static("dubbox-error-retryable"), HeaderValue::from_static(if d.retryable { "true" } else { "false" }));
    tr.insert(HeaderName::from_static("dubbox-error-retry-after-ms"),
              HeaderValue::from_str(&d.retry_after_ms.to_string()).unwrap());
    tr.insert(HeaderName::from_static("dubbox-error-fix-hint"), HeaderValue::from_str(d.fix_hint).unwrap());
    for (k, v) in &d.details {
        if let (Ok(n), Ok(v)) = (
            HeaderName::from_bytes(format!("dubbox-error-details-{k}").as_bytes()),
            HeaderValue::from_str(v),
        ) {
            tr.insert(n, v);
        }
    }
    stream.send_trailers(tr)
}

fn sha256_hex(data: &[u8]) -> String {
    use sha2::{Digest, Sha256};
    let d = Sha256::digest(data);
    let mut s = String::with_capacity(64);
    for b in d { s.push_str(&format!("{b:02x}")); }
    s
}

async fn serve_conn(io: impl tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send + 'static,
                    shared: Arc<Shared>, bridge: bool) {
    let mut conn = match h2::server::handshake(io).await {
        Ok(c) => c,
        Err(_) => return,
    };
    while let Some(res) = conn.accept().await {
        let (req, respond) = match res {
            Ok(x) => x,
            Err(_) => break,
        };
        let sh = shared.clone();
        tokio::spawn(async move {
            handle_request(sh, req, respond, bridge).await;
        });
    }
}

#[tokio::main]
async fn main() {
    let args: Vec<String> = std::env::args().collect();
    let mut port: u16 = 0;
    let mut bridge_port: u16 = 0;
    let mut host = "127.0.0.1".to_string();
    let mut tls: Option<(String, String, String)> = None;
    let mut i = 1;
    while i < args.len() {
        match args[i].as_str() {
            "--port" => { port = args[i + 1].parse().unwrap(); i += 2; }
            "--bridge-port" => { bridge_port = args[i + 1].parse().unwrap(); i += 2; }
            "--host" => { host = args[i + 1].clone(); i += 2; }
            "--tls-cert" => {
                let ca = if i + 5 < args.len() && args[i + 4] == "--tls-ca" { args[i + 5].clone() } else { String::new() };
                tls = Some((args[i + 1].clone(), args[i + 3].clone(), ca));
                i += 6;
            }
            other => { eprintln!("unknown arg {other}"); std::process::exit(2); }
        }
    }
    if port == 0 {
        eprintln!("usage: dubbox-server --port <p> [--bridge-port <b>] [--host 127.0.0.1] [--tls-cert c --tls-key k --tls-ca a]");
        std::process::exit(2);
    }
    let shared = Arc::new(Shared {
        stats: Arc::new(Stats::default()),
        rate: Mutex::new(HashMap::new()),
        budget_counts: Mutex::new(HashMap::new()),
        idem: Mutex::new(HashMap::new()),
        budget_key: test_budget_key(),
    });
    let addr: SocketAddr = format!("{host}:{port}").parse().unwrap();
    let listener = match TcpListener::bind(addr).await {
        Ok(l) => l,
        Err(e) => { eprintln!("bind {addr}: {e}"); std::process::exit(1); }
    };
    let actual = listener.local_addr().unwrap().port();
    let bridge_listener = if bridge_port != 0 {
        let baddr: SocketAddr = format!("{host}:{bridge_port}").parse().unwrap();
        Some(TcpListener::bind(baddr).await.expect("bind bridge"))
    } else { None };
    println!("READY dubbox-rust-server port={actual} bridge={bridge_port} tls={}", tls.is_some());
    use std::io::Write as _;
    let _ = std::io::stdout().flush();

    let tls_acceptor: Option<tokio_rustls::TlsAcceptor> = match &tls {
        Some((cert, key, ca)) => match build_tls(cert, key, ca, true) {
            Ok(c) => Some(tokio_rustls::TlsAcceptor::from(Arc::new(c))),
            Err(e) => { eprintln!("tls config: {e}"); std::process::exit(1); }
        },
        None => None,
    };
    // bridge 循环（可选；与主监听共用同一 TLS 配置）
    if let Some(bl) = bridge_listener {
        let sh_b = shared.clone();
        let acc_b = tls_acceptor.clone();
        tokio::spawn(async move {
            loop {
                let (tcp, _) = match bl.accept().await { Ok(x) => x, Err(_) => continue };
                let sh = sh_b.clone();
                let acc = acc_b.clone();
                tokio::spawn(async move {
                    match acc {
                        Some(a) => {
                            if let Ok(stream) = a.accept(tcp).await {
                                serve_conn(stream, sh, true).await;
                            }
                        }
                        None => serve_conn(tcp, sh, true).await,
                    }
                });
            }
        });
    }
    loop {
        let (tcp, _) = match listener.accept().await { Ok(x) => x, Err(_) => continue };
        let sh = shared.clone();
        let acc = tls_acceptor.clone();
        tokio::spawn(async move {
            match acc {
                Some(a) => {
                    if let Ok(stream) = a.accept(tcp).await {
                        serve_conn(stream, sh, false).await;
                    }
                }
                None => serve_conn(tcp, sh, false).await,
            }
        });
    }
}

fn build_tls(cert: &str, key: &str, ca: &str, need_client_auth: bool) -> Result<rustls::ServerConfig, String> {
    dubbox::init_crypto_provider();
    let certs = load_certs(cert)?;
    let key = load_key(key)?;
    #[allow(deprecated)]
    let builder = rustls::ServerConfig::builder();
    let cfg = if need_client_auth && !ca.is_empty() {
        let mut roots = rustls::RootCertStore::empty();
        for c in load_certs(ca)? {
            roots.add(c).map_err(|e| e.to_string())?;
        }
        #[allow(deprecated)]
        let verifier = rustls::server::WebPkiClientVerifier::builder(Arc::new(roots))
            .build().map_err(|e| e.to_string())?;
        builder.with_client_cert_verifier(verifier)
            .with_single_cert(certs, key).map_err(|e| e.to_string())?
    } else {
        builder.with_no_client_auth()
            .with_single_cert(certs, key).map_err(|e| e.to_string())?
    };
    let mut cfg = cfg;
    cfg.alpn_protocols = vec![b"h2".to_vec()];
    Ok(cfg)
}

fn load_certs(path: &str) -> Result<Vec<rustls::pki_types::CertificateDer<'static>>, String> {
    let f = std::fs::File::open(path).map_err(|e| format!("open {path}: {e}"))?;
    let mut r = std::io::BufReader::new(f);
    rustls_pemfile::certs(&mut r).collect::<Result<Vec<_>, _>>().map_err(|e| e.to_string())
}

fn load_key(path: &str) -> Result<rustls::pki_types::PrivateKeyDer<'static>, String> {
    let f = std::fs::File::open(path).map_err(|e| format!("open {path}: {e}"))?;
    let mut r = std::io::BufReader::new(f);
    rustls_pemfile::private_key(&mut r).map_err(|e| e.to_string())?
        .ok_or_else(|| format!("no key in {path}"))
}
