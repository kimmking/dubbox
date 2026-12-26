//! Dubbox/1 跨语言 conformance（Rust 侧，主题 19 生态）：
//! 读取共享夹具 `spec/conformance/cases.json`（28 用例），对 Java 内核 `ConformanceServer`（mTLS）逐字段断言。
//! 口径与 Go/TS 侧一致：
//!   - trailers-only 错误的 H2 :status 恒 200；http_status 由 SDK 映射层核验（413 语义覆盖）；
//!   - grpc-message 即 fix_hint；
//!   - details 断言「夹具字段存在且相等」，method 归一化去前导 /；
//!   - 4 个夹具用例如实声明 Skip（不静默丢弃）。
//!
//! 环境变量 `DUBBOX_CONFORMANCE_TARGET=https://host:port` 指向外部 ConformanceServer 时不再本地拉起。

use std::collections::HashMap;

use std::process::{Child, Command, Stdio};
use std::time::Duration;

use dubbox::{error_from, validate_headers, CallOptions, Client, ClientOptions, DubboxError, SdkError};
use serde_json::Value;

const HASH: &str = "8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc";

fn golden_msg() -> Vec<u8> {
    let mut m = vec![0x08, 0x01, 0x12, 0x40];
    m.extend(std::iter::repeat(0x78u8).take(64));
    m
}

struct Fixture {
    cases: Vec<Value>,
    golden: Value,
}

fn load_fixture() -> Fixture {
    let here = std::env::current_dir().expect("cwd");
    let path = here.join("../../spec/conformance/cases.json");
    let raw = std::fs::read_to_string(&path)
        .unwrap_or_else(|e| panic!("read {}: {e}", path.display()));
    let root: Value = serde_json::from_str(&raw).expect("parse fixture");
    Fixture {
        cases: root["cases"].as_array().expect("cases").clone(),
        golden: root["golden"].clone(),
    }
}

struct Server {
    child: Child,
    target: String,
    bridge_target: Option<String>,
    certs: String,
}

impl Drop for Server {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

fn free_port() -> u16 {
    let l = std::net::TcpListener::bind("127.0.0.1:0").expect("bind 0");
    l.local_addr().unwrap().port()
}

fn wait_tcp(port: u16, within: Duration) -> bool {
    let end = std::time::Instant::now() + within;
    while std::time::Instant::now() < end {
        if std::net::TcpStream::connect_timeout(
            &format!("127.0.0.1:{port}").parse().unwrap(), Duration::from_millis(300)).is_ok() {
            return true;
        }
        std::thread::sleep(Duration::from_millis(50));
    }
    false
}

fn start_server() -> Server {
    if let Ok(target) = std::env::var("DUBBOX_CONFORMANCE_TARGET") {
        let certs = std::env::var("DUBBOX_CONFORMANCE_CERTS")
            .unwrap_or_else(|_| "dubbox-transport-http/certs".to_string());
        return Server {
            child: Command::new("true").spawn().expect("true"),
            target,
            bridge_target: std::env::var("DUBBOX_CONFORMANCE_BRIDGE_TARGET").ok(),
            certs,
        };
    }
    let repo = std::env::current_dir().expect("cwd").join("../..");
    let repo = repo.canonicalize().unwrap_or(repo);
    let certs = repo.join("dubbox-transport-http/certs");
    let cp = format!(
        "{}:{}:{}",
        repo.join("dubbox-transport-http/target/classes").display(),
        repo.join("dubbox-core/target/classes").display(),
        repo.join("dubbox-codec-proto/target/classes").display()
    );
    let java = match std::env::var("JAVA_HOME") {
        Ok(home) if !home.is_empty() => format!("{home}/bin/java"),
        _ => "java".to_string(),
    };
    let port = free_port();
    let bridge_port = free_port();
    let child = Command::new(&java)
        .arg("-cp").arg(&cp)
        .arg("dev.dubbox.transport.ConformanceServer")
        .arg(port.to_string())
        .arg(certs.join("server.pem"))
        .arg(certs.join("server.key"))
        .arg(certs.join("ca.pem"))
        .arg(bridge_port.to_string())
        .current_dir(&repo)
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .unwrap_or_else(|e| panic!("spawn ConformanceServer: {e}"));
    assert!(wait_tcp(port, Duration::from_secs(15)), "ConformanceServer not listening in 15s");
    assert!(wait_tcp(bridge_port, Duration::from_secs(15)), "bridge port not listening in 15s");
    Server {
        child,
        target: format!("https://127.0.0.1:{port}"),
        bridge_target: Some(format!("https://127.0.0.1:{bridge_port}")),
        certs: certs.to_string_lossy().to_string(),
    }
}

fn make_client(server: &Server, target: &str) -> Client {
    Client::new(ClientOptions {
        address: target.to_string(),
        ca_file: Some(format!("{}/ca.pem", server.certs)),
        cert_file: Some(format!("{}/client.pem", server.certs)),
        key_file: Some(format!("{}/client.key", server.certs)),
        timeout_ms: 20_000,
    })
    .expect("client")
}

fn find_case<'a>(f: &'a Fixture, id: &str) -> &'a Value {
    f.cases.iter().find(|c| c["id"] == id)
        .unwrap_or_else(|| panic!("case {id} not in fixture"))
}

fn headers_of(case: &Value) -> HashMap<String, String> {
    let mut h = HashMap::new();
    if let Some(obj) = case["request"]["headers"].as_object() {
        for (k, v) in obj {
            h.insert(k.clone(), v.as_str().unwrap_or("").to_string());
        }
    }
    h
}

fn path_of(case: &Value, fallback: &str) -> String {
    for key in ["path", "endpoint"] {
        if let Some(p) = case["request"][key].as_str() {
            if !p.is_empty() {
                return p.to_string();
            }
        }
    }
    fallback.to_string()
}

fn assert_wire_error(exp: &Value, r: &dubbox::UnaryResult) {
    let err = error_from(&r.headers, r.grpc_code);
    assert_eq!(r.wire_status, 200, "trailers-only 错误的 H2 :status 恒为 200, got {}", r.wire_status);
    assert_eq!(err.code, exp["code"].as_str().unwrap_or(""), "code");
    assert_eq!(r.headers.get("dubbox-error-code").map(|s| s.as_str()), exp["code"].as_str(), "wire code");
    assert_eq!(err.grpc_code as i64, exp["grpc_code"].as_i64().unwrap_or(-1), "grpc_code");
    if let Some(g) = exp["grpc"].as_str() {
        assert_eq!(err.grpc, g, "grpc name");
    }
    if let Some(hs) = exp["http_status"].as_i64() {
        if hs != 0 {
            assert_eq!(err.http_status as i64, hs, "http_status");
        }
    }
    let want_retry = exp["retryable"].as_bool().unwrap_or(false);
    assert_eq!(err.retryable, want_retry, "retryable");
    assert_eq!(r.headers.get("dubbox-error-retryable").map(|s| s.as_str()),
               Some(if want_retry { "true" } else { "false" }), "wire retryable");
    assert_eq!(err.retry_after_ms, exp["retry_after_ms"].as_i64().unwrap_or(0), "retry_after_ms");
    assert_eq!(err.fix_hint, exp["fix_hint"].as_str().unwrap_or(""), "fix_hint");
    if let Some(details) = exp["details"].as_object() {
        for (k, v) in details {
            let actual = err.details.get(k).unwrap_or_else(|| panic!("missing detail {k}"));
            let want = v.as_str().map(|s| s.to_string()).unwrap_or_else(|| v.to_string());
            assert_eq!(norm_detail(k, actual), norm_detail(k, &want), "detail {k}");
        }
    }
}

fn norm_detail(k: &str, v: &str) -> String {
    if k == "method" { v.trim_start_matches('/').to_string() } else { v.to_string() }
}

fn rt() -> tokio::runtime::Runtime {
    tokio::runtime::Builder::new_multi_thread().enable_all().build().expect("runtime")
}

#[test]
fn golden_frame_byte_equality() {
    let f = load_fixture();
    let msg = golden_msg();
    let got_hex: String = msg.iter().map(|b| format!("{b:02x}")).collect();
    assert_eq!(got_hex, f.golden["message_hex"].as_str().unwrap_or(""));
    let mut frame = vec![0u8, 0, 0, 0, msg.len() as u8];
    frame.extend_from_slice(&msg);
    let want_hex: String = frame.iter().map(|b| format!("{b:02x}")).collect();
    for name in ["unary-request-frame.hex", "unary-response-frame.hex"] {
        let raw = std::fs::read_to_string(format!("../../spec/conformance/golden/{name}")).expect(name);
        assert_eq!(raw.trim(), want_hex, "{name} mismatch");
    }
}

#[test]
fn unary_get_ok_and_create_idempotent() {
    let f = load_fixture();
    let srv = start_server();
    let c = make_client(&srv, &srv.target);
    let msg = golden_msg();
    let rt = rt();
    rt.block_on(async {
        let c_ok = find_case(&f, "unary_get_ok");
        let r = c.unary(&path_of(c_ok, "/dubbox.conformance.v1.Echo/Echo"), &headers_of(c_ok), &msg).await.expect("unary");
        assert_eq!(r.wire_status, 200);
        assert_eq!(r.grpc_code, 0);
        assert_eq!(r.body, msg);
        // Java 服务端 unary 成功亦带 trailers(grpc-status: 0)（H2Server.OS.TRAILERS）；Rust SDK 合并 trailers 进 header map
        if let Some(gs) = r.headers.get("grpc-status") {
            assert_eq!(gs, "0", "成功响应若带 grpc-status 必须为 0");
        }

        let c_cr = find_case(&f, "unary_create_idempotent");
        let p = path_of(c_cr, "/dubbox.conformance.v1.Echo/Create");
        let r1 = c.unary(&p, &headers_of(c_cr), &msg).await.expect("create1");
        let r2 = c.unary(&p, &headers_of(c_cr), &msg).await.expect("create2");
        assert_eq!(r1.grpc_code, 0);
        assert_eq!(r1.body, msg);
        assert_eq!(r2.body, r1.body, "idempotent replay must return same object");
    });
}

#[test]
fn envelope_rejects() {
    let f = load_fixture();
    let srv = start_server();
    let c = make_client(&srv, &srv.target);
    let msg = golden_msg();
    let rt = rt();
    rt.block_on(async {
        for id in ["missing_deadline", "expired_deadline", "unknown_dubbox_header",
                   "client_supplied_principal", "schema_hash_mismatch", "write_missing_idempotency_key"] {
            let case = find_case(&f, id);
            let p = path_of(case, "/dubbox.conformance.v1.Echo/Echo");
            let r = c.unary(&p, &headers_of(case), &msg).await.expect("unary");
            assert_wire_error(&case["expected_error"], &r);
        }
    });
}

#[test]
fn message_too_large() {
    let f = load_fixture();
    let srv = start_server();
    let c = make_client(&srv, &srv.target);
    let case = find_case(&f, "message_too_large");
    let body = vec![0x61u8; 5_242_880];
    let rt = rt();
    rt.block_on(async {
        let r = c.unary("/dubbox.conformance.v1.Echo/TooLarge", &headers_of(case), &body).await.expect("unary");
        assert_wire_error(&case["expected_error"], &r);
    });
}

#[test]
fn rate_limited_per_principal() {
    let f = load_fixture();
    let srv = start_server();
    let c = make_client(&srv, &srv.target);
    let case = find_case(&f, "rate_limited_per_principal");
    let rt = rt();
    rt.block_on(async {
        let mut last = None;
        for _ in 0..300 {
            let r = c.unary("/dubbox.conformance.v1.Echo/RateLimit", &headers_of(case), &golden_msg()).await.expect("unary");
            if r.grpc_code != 0 { last = Some(r); break; }
        }
        let last = last.expect("300 次突发内必须触发限流");
        let header = last.headers.get("dubbox-error-retry-after-ms").cloned().unwrap_or_default();
        let detail = last.headers.get("dubbox-error-details-retry_after_ms").cloned().unwrap_or_default();
        assert!(!header.is_empty() && header == detail, "retry_after_ms header={header:?} details={detail:?}");
        let n: i64 = header.parse().expect("numeric retry_after_ms");
        assert!((1..=20).contains(&n), "retry_after_ms={header:?} want 1..20 (GA-03)");
        let mut exp = case["expected_error"].clone();
        exp.as_object_mut().unwrap().insert("retry_after_ms".to_string(), serde_json::json!(n));
        exp["details"].as_object_mut().unwrap()
            .insert("retry_after_ms".to_string(), serde_json::json!(header));
        assert_wire_error(&exp, &last);
    });
}

#[test]
fn server_side_errors() {
    let f = load_fixture();
    let srv = start_server();
    let c = make_client(&srv, &srv.target);
    let rt = rt();
    rt.block_on(async {
        for (id, path) in [("error_policy_denied", "/dubbox.conformance.v1.Echo/Deny"),
                           ("error_budget_exhausted", "/dubbox.conformance.v1.Echo/Budget"),
                           ("error_grpc_code_passthrough", "/dubbox.conformance.v1.Echo/Passthrough")] {
            let case = find_case(&f, id);
            let r = c.unary(path, &headers_of(case), &golden_msg()).await.expect("unary");
            assert_wire_error(&case["expected_error"], &r);
        }
    });
}

#[test]
fn unknown_method() {
    let srv = start_server();
    let c = make_client(&srv, &srv.target);
    let rt = rt();
    rt.block_on(async {
        let mut h = HashMap::new();
        h.insert("dubbox-version".to_string(), "1".to_string());
        h.insert("dubbox-deadline".to_string(), "1799999999000".to_string());
        h.insert("dubbox-schema-hash".to_string(), HASH.to_string());
        let r = c.unary("/dubbox.conformance.v1.Echo/Nope", &h, &golden_msg()).await.expect("unary");
        assert_eq!(r.headers.get("dubbox-error-code").map(|s| s.as_str()), Some("DUBBOX_UNKNOWN_METHOD"));
        assert_eq!(r.grpc_code, 5);
    });
}

#[test]
fn server_stream_and_bidi_chat() {
    let f = load_fixture();
    let srv = start_server();
    let c = make_client(&srv, &srv.target);
    let msg = golden_msg();
    let rt = rt();
    rt.block_on(async {
        let case = find_case(&f, "server_stream_ok");
        let r = c.stream(&path_of(case, "/dubbox.conformance.v1.Echo/StreamN"), &headers_of(case),
                         std::slice::from_ref(&msg)).await.expect("stream");
        assert_eq!(r.wire_status, 200);
        assert_eq!(r.grpc_code, 0);
        let min = case["expect"]["min_messages"].as_i64().unwrap_or(3) as usize;
        assert!(r.messages.len() >= min, "messages={} want >= {min}", r.messages.len());
        for m in &r.messages { assert_eq!(m, &msg, "stream echo mismatch"); }

        let case = find_case(&f, "bidi_chat_ok");
        let b = vec![1u8, 2, 3, 4];
        let d = vec![9u8, 8, 7];
        let r = c.stream(&path_of(case, "/dubbox.conformance.v1.Echo/Chat"), &headers_of(case),
                         &[msg.clone(), b.clone(), d.clone()]).await.expect("bidi");
        assert_eq!(r.wire_status, 200);
        assert_eq!(r.grpc_code, 0);
        assert_eq!(r.messages.len(), 3);
        assert_eq!(r.messages[0], msg);
        assert_eq!(r.messages[1], b);
        assert_eq!(r.messages[2], d);
    });
}

#[test]
fn budget_calls_exhausted_repeat() {
    let f = load_fixture();
    let srv = start_server();
    let c = make_client(&srv, &srv.target);
    let case = find_case(&f, "budget_calls_exhausted");
    let rt = rt();
    rt.block_on(async {
        for n in 1..=3 {
            let r = c.unary("/dubbox.conformance.v1.Echo/BudgetCalls", &headers_of(case), &golden_msg()).await.expect("unary");
            assert_eq!(r.grpc_code, 0, "call {n} should succeed");
            assert_eq!(r.body, golden_msg());
        }
        for _ in 0..5 {
            let r = c.unary("/dubbox.conformance.v1.Echo/BudgetCalls", &headers_of(case), &golden_msg()).await.expect("unary");
            assert_wire_error(&case["expected_error"], &r);
        }
    });
}

#[test]
fn legacy_no_envelope_bridge() {
    let f = load_fixture();
    let srv = start_server();
    let c = make_client(&srv, &srv.target);
    let case = find_case(&f, "legacy_no_envelope");
    let rt = rt();
    rt.block_on(async {
        let bridge = match &srv.bridge_target {
            Some(t) => make_client(&srv, t),
            None => panic!("bridge 端点未启动（外部目标模式需设置 DUBBOX_CONFORMANCE_BRIDGE_TARGET）"),
        };
        let r = bridge.unary("/dubbox.conformance.v1.Echo/Echo", &headers_of(case), &golden_msg()).await.expect("bridge");
        assert_eq!(r.wire_status, 200);
        assert_eq!(r.grpc_code, 0);
        assert_eq!(r.body, golden_msg());
        // 原生端点必须拒绝无信封调用
        let native = c.unary("/dubbox.conformance.v1.Echo/Echo", &headers_of(case), &golden_msg()).await.expect("native");
        assert!(native.grpc_code != 0 && native.headers.contains_key("dubbox-error-code"),
                "native endpoint must reject no-envelope call: grpc={}", native.grpc_code);
    });
}

// —— P3-3 全双工 / 客户端流 / 取消 / deadline ——

fn parse_stats(body: &str) -> (i64, i64) {
    // 形如 active=0;cancelled=3
    let mut active = -1;
    let mut cancelled = -1;
    for part in body.split(';') {
        if let Some(v) = part.strip_prefix("active=") { active = v.parse().unwrap_or(-1); }
        if let Some(v) = part.strip_prefix("cancelled=") { cancelled = v.parse().unwrap_or(-1); }
    }
    (active, cancelled)
}

async fn stream_stats(c: &Client) -> (i64, i64) {
    let mut h = HashMap::new();
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_millis() as i64;
    h.insert("dubbox-version".to_string(), "1".to_string());
    h.insert("dubbox-deadline".to_string(), (now + 5000).to_string());
    h.insert("dubbox-schema-hash".to_string(), HASH.to_string());
    let r = c.unary("/dubbox.conformance.v1.Echo/StreamStats", &h, &[]).await.expect("stats");
    parse_stats(&String::from_utf8_lossy(&r.body))
}

async fn wait_active_zero(c: &Client, within: Duration) {
    let end = tokio::time::Instant::now() + within;
    loop {
        let (active, _) = stream_stats(c).await;
        if active == 0 { return; }
        if tokio::time::Instant::now() >= end {
            panic!("active streams not released within {within:?}");
        }
        tokio::time::sleep(Duration::from_millis(5)).await;
    }
}

#[test]
fn client_stream_collect() {
    let f = load_fixture();
    let srv = start_server();
    let c = make_client(&srv, &srv.target);
    let case = find_case(&f, "client_stream_ok");
    let rt = rt();
    rt.block_on(async {
        let s = c.new_stream(&path_of(case, "/dubbox.conformance.v1.Echo/Collect"), &headers_of(case)).await.expect("new_stream");
        let msgs = [golden_msg(), vec![1u8, 2, 3], vec![4u8, 5]];
        let mut total = 0usize;
        for m in &msgs {
            s.send(m).await.expect("send");
            total += m.len();
        }
        s.close_send().await.expect("close_send");
        let got = s.recv().await.expect("recv").expect("one message");
        assert_eq!(String::from_utf8_lossy(&got), format!("count=3;bytes={total}"));
        assert!(s.recv().await.expect("eof").is_none(), "want EOF");
        assert_eq!(s.grpc_code(), 0);
        let hs = s.response_headers().await.expect("headers");
        assert_eq!(hs.get("grpc-status").map(|v| v.as_str()), Some("0"));
        wait_active_zero(&c, Duration::from_secs(1)).await;
    });
}

#[test]
fn full_duplex_incremental() {
    let f = load_fixture();
    let srv = start_server();
    let c = make_client(&srv, &srv.target);
    let case = find_case(&f, "full_duplex_ok");
    let rt = rt();
    rt.block_on(async {
        let s = c.new_stream(&path_of(case, "/dubbox.conformance.v1.Echo/ChatDuplex"), &headers_of(case)).await.expect("new_stream");
        let hs = s.response_headers().await.expect("headers");
        assert_eq!(hs.get(":status").map(|v| v.as_str()), Some("200"));
        let a = golden_msg();
        let b = vec![1u8, 2, 3];
        s.send(&a).await.expect("send a");
        let got1 = s.recv().await.expect("recv1").expect("echo1");
        assert_eq!(got1, a, "echo 1 mismatch (client 尚未 CloseSend 即应回显)");
        s.send(&b).await.expect("send b");
        let got2 = s.recv().await.expect("recv2").expect("echo2");
        assert_eq!(got2, b);
        s.close_send().await.expect("close_send");
        assert!(s.recv().await.expect("eof").is_none(), "want EOF after half-close");
        assert_eq!(s.grpc_code(), 0);
        wait_active_zero(&c, Duration::from_secs(1)).await;
    });
}

#[test]
fn cancel_stream_releases_resources() {
    let f = load_fixture();
    let srv = start_server();
    let c = make_client(&srv, &srv.target);
    let case = find_case(&f, "cancel_stream_ok");
    let rt = rt();
    rt.block_on(async {
        let (_before_active, before_cancelled) = stream_stats(&c).await;
        let s = c.new_stream(&path_of(case, "/dubbox.conformance.v1.Echo/Hang"), &headers_of(case)).await.expect("new_stream");
        let _ = s.response_headers().await.expect("headers");
        let end = tokio::time::Instant::now() + Duration::from_secs(2);
        loop {
            let (active, _) = stream_stats(&c).await;
            if active > 0 { break; }
            if tokio::time::Instant::now() >= end { panic!("stream never became active"); }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
        let release_ms = case["expect"]["release_ms"].as_i64().unwrap_or(100);
        let t0 = std::time::Instant::now();
        s.cancel();
        let end = tokio::time::Instant::now() + Duration::from_secs(2);
        loop {
            let (active, cancelled) = stream_stats(&c).await;
            if active == 0 && cancelled > before_cancelled { break; }
            if tokio::time::Instant::now() >= end {
                panic!("stream not released after cancel: active={active} cancelled={cancelled}");
            }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
        let elapsed = t0.elapsed();
        assert!(elapsed <= Duration::from_millis(release_ms as u64),
                "cancel release took {elapsed:?} > {release_ms}ms");
        s.close();
    });
}

#[test]
fn deadline_stream_exceeded() {
    let f = load_fixture();
    let srv = start_server();
    let c = make_client(&srv, &srv.target);
    let case = find_case(&f, "deadline_stream_ok");
    let rt = rt();
    rt.block_on(async {
        let mut h = headers_of(case);
        let timeout_ms = case["expect"]["timeout_ms"].as_i64().unwrap_or(200);
        h.insert("grpc-timeout".to_string(), format!("{timeout_ms}m"));
        let t0 = std::time::Instant::now();
        let r = c.stream(&path_of(case, "/dubbox.conformance.v1.Echo/Slow"), &h, &[golden_msg()]).await.expect("stream");
        let elapsed = t0.elapsed();
        assert_eq!(r.grpc_code, 4, "grpc want 4 (deadline_exceeded)");
        assert_eq!(r.headers.get("dubbox-error-code").map(|s| s.as_str()), Some("DUBBOX_DEADLINE_EXPIRED"));
        assert!(elapsed <= Duration::from_millis(1500), "deadline not enforced in time: {elapsed:?}");
        wait_active_zero(&c, Duration::from_millis(500)).await;
    });
}

#[test]
fn wire_ctrl_char_rejected() {
    let f = load_fixture();
    let case = find_case(&f, "wire_ctrl_char_rejected");
    let h = headers_of(case);
    assert!(validate_headers(&h).is_err(), "expected client-side rejection of CR/LF in header value");
    let _ = (HASH, CallOptions::default());
    // 同时验证网络路径也拒绝（先校验后发包）
    let srv = start_server();
    let c = make_client(&srv, &srv.target);
    let rt = rt();
    rt.block_on(async {
        let r = c.unary(&path_of(case, "/dubbox.conformance.v1.Echo/Echo"), &h, &golden_msg()).await;
        assert!(matches!(r, Err(SdkError::Transport(_))), "must fail before sending");
    });
}

#[test]
fn idempotent_replay_and_conflict() {
    let f = load_fixture();
    let srv = start_server();
    let c = make_client(&srv, &srv.target);
    let rt = rt();
    rt.block_on(async {
        let ok = find_case(&f, "idempotent_replay_ok");
        let p = path_of(ok, "/dubbox.conformance.v1.Echo/IdempotentWrite");
        let r1 = c.unary(&p, &headers_of(ok), &golden_msg()).await.expect("first");
        assert_eq!(r1.grpc_code, 0);
        assert!(!r1.headers.contains_key("dubbox-idempotent-replay"), "first must not have replay header");
        let r2 = c.unary(&p, &headers_of(ok), &golden_msg()).await.expect("second");
        assert_eq!(r2.grpc_code, 0);
        assert_eq!(r2.body, r1.body);
        assert_eq!(r2.headers.get("dubbox-idempotent-replay").map(|s| s.as_str()), Some("true"),
                   "second must carry dubbox-idempotent-replay: true");

        let conflict = find_case(&f, "idempotency_conflict");
        let p = path_of(conflict, "/dubbox.conformance.v1.Echo/IdempotentWrite");
        let h = headers_of(conflict);
        let first = c.unary(&p, &h, &golden_msg()).await.expect("first");
        assert_eq!(first.grpc_code, 0);
        let other = vec![1u8, 2, 3, 4, 5];
        let bad = c.unary(&p, &h, &other).await.expect("conflict");
        assert_wire_error(&conflict["expected_error"], &bad);
    });
}

#[test]
fn priority_rules() {
    let f = load_fixture();
    let srv = start_server();
    let c = make_client(&srv, &srv.target);
    let rt = rt();
    rt.block_on(async {
        for id in ["priority_missing_version_and_deadline", "priority_principal_over_unknown_header"] {
            let case = find_case(&f, id);
            let r = c.unary(&path_of(case, "/dubbox.conformance.v1.Echo/Echo"), &headers_of(case), &golden_msg()).await.expect("unary");
            assert_wire_error(&case["expected_error"], &r);
        }
    });
}

#[test]
fn budget_invalid_and_expired() {
    let f = load_fixture();
    let srv = start_server();
    let c = make_client(&srv, &srv.target);
    let rt = rt();
    rt.block_on(async {
        for id in ["budget_invalid_signature", "budget_expired"] {
            let case = find_case(&f, id);
            let r = c.unary(&path_of(case, "/dubbox.conformance.v1.Echo/Echo"), &headers_of(case), &golden_msg()).await.expect("unary");
            assert_wire_error(&case["expected_error"], &r);
        }
    });
}

#[allow(dead_code)]
fn unused(_: DubboxError, _: &dyn std::io::Write) -> HashMap<String, String> { HashMap::new() }
