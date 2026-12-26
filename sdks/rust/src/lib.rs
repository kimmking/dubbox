//! Dubbox/1 Rust SDK（主题 19 生态，第四种语言实现）：
//! HTTP/2 + mTLS 上的调用信封（spec 0.8）、两层错误模型、预算令牌验签（HMAC-SHA256，
//! 与 Java 内核共用规范串口径）、流式调用（server-stream / client-stream / full-duplex / cancel），
//! 以及跨语言 conformance 与差分 fuzz 的两个执行器（`dubbox-wire-diff` / `dubbox-fuzz-runner`）。
//!
//! 与 Go/TS SDK 的差异：
//! - 直接使用 `h2` crate 的 HTTP/2 客户端（非 `hyper`），显式控制流控与流取消；
//! - 预算令牌验签在 SDK 侧实现（`budget` 模块），与 `spec/conformance/golden/budget-vectors.json` 逐字节一致；
//! - 头值校验与 Java/Go/TS 同口径（RFC 9113 §8.2.1：仅 0x09 与 0x20–0x7e）。

use std::collections::{BTreeMap, HashMap};
use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use std::sync::Arc;
use std::time::Duration;

use bytes::{Bytes, BytesMut};
use http::{HeaderMap, HeaderName, HeaderValue, Method, Request, Uri};
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::sync::{mpsc, Mutex};

pub mod budget;

/// 进程级 rustls CryptoProvider 安装（`ring` 特性；可重复调用；测试/并发安全）。
#[allow(deprecated)]
pub fn init_crypto_provider() {
    static ONCE: std::sync::Once = std::sync::Once::new();
    ONCE.call_once(|| {
        // 若调用方已安装其它 provider，install_default 返回 Err，忽略即可
        let _ = rustls::crypto::ring::default_provider().install_default();
    });
}

// ===== 错误模型（spec §4） =====

/// gRPC 状态码 → 语义名（spec §4.1）。
pub fn grpc_name(code: i32) -> &'static str {
    match code {
        0 => "ok", 1 => "cancelled", 2 => "unknown", 3 => "invalid_argument",
        4 => "deadline_exceeded", 5 => "not_found", 6 => "already_exists",
        7 => "permission_denied", 8 => "resource_exhausted", 9 => "failed_precondition",
        10 => "aborted", 11 => "out_of_range", 12 => "unimplemented", 13 => "internal",
        14 => "unavailable", 15 => "data_loss", 16 => "unauthenticated",
        _ => "unknown",
    }
}

/// gRPC 状态码 → HTTP 状态（spec §4.1，Google 标准映射）。
pub fn grpc_http(code: i32) -> i32 {
    match code {
        0 => 200, 1 => 499, 2 => 500, 3 => 400, 4 => 504, 5 => 404, 6 => 409, 7 => 403,
        8 => 429, 9 => 400, 10 => 409, 11 => 400, 12 => 501, 13 => 500, 14 => 503,
        15 => 500, 16 => 401, _ => 500,
    }
}

/// 两层错误（spec §4）：`DUBBOX_*` 语义 reason + gRPC 基础码。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DubboxError {
    pub code: String,
    pub grpc: String,
    pub grpc_code: i32,
    pub http_status: i32,
    pub retryable: bool,
    pub retry_after_ms: i64,
    pub fix_hint: String,
    pub details: BTreeMap<String, String>,
}

impl std::fmt::Display for DubboxError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}: {}", self.code, self.fix_hint)
    }
}

impl std::error::Error for DubboxError {}

/// 客户端传输层错误（连接失败 / 非 HTTP/2 / 超时），不携带 Dubbox 语义。
#[derive(Debug, Clone)]
pub struct TransportError(pub String);

impl std::fmt::Display for TransportError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "transport error: {}", self.0)
    }
}

impl std::error::Error for TransportError {}

/// SDK 错误：Dubbox 语义错误或传输错误。
#[derive(Debug, Clone)]
pub enum SdkError {
    Dubbox(DubboxError),
    Transport(TransportError),
}

impl std::fmt::Display for SdkError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            SdkError::Dubbox(e) => e.fmt(f),
            SdkError::Transport(e) => e.fmt(f),
        }
    }
}

impl std::error::Error for SdkError {}

impl From<DubboxError> for SdkError {
    fn from(e: DubboxError) -> Self { SdkError::Dubbox(e) }
}

impl From<TransportError> for SdkError {
    fn from(e: TransportError) -> Self { SdkError::Transport(e) }
}

fn terr(msg: impl Into<String>) -> SdkError {
    SdkError::Transport(TransportError(msg.into()))
}

/// 头值中是否含非法字节（spec §4.4 / RFC 9113 §8.2.1：拒绝 CR/LF/NUL/非 ASCII）。
pub fn validate_header_value(v: &str) -> Result<(), String> {
    for b in v.bytes() {
        if b == b'\r' || b == b'\n' || b == 0 || b > 0x7e || (b < 0x20 && b != 0x09) {
            return Err(format!("invalid HTTP/2 header value byte 0x{:02x}", b));
        }
    }
    Ok(())
}

/// 校验全部调用方头（键必须是合法小写 token 名，值必须是合法 ASCII 可打印）。
pub fn validate_headers(headers: &HashMap<String, String>) -> Result<(), String> {
    for (k, v) in headers {
        if k.is_empty()
            || !k.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit()
                || matches!(b, b'-' | b'_' | b'.'))
        {
            return Err(format!("invalid HTTP/2 header name: {k}"));
        }
        validate_header_value(v)?;
    }
    Ok(())
}

/// spec §4.4 容错读取：去前后空白后须为 1–3 位十进制数字且 ≤16；否则 2（unknown）。
pub fn parse_grpc_status(raw: Option<&str>) -> i32 {
    let s = match raw {
        None => return 0, // 缺失 = 成功（trailers-only 语义）
        Some(s) => s.trim(),
    };
    if s.is_empty() || s.len() > 3 {
        return 2;
    }
    let mut v = 0i32;
    for b in s.bytes() {
        if !b.is_ascii_digit() {
            return 2;
        }
        v = v * 10 + (b - b'0') as i32;
    }
    if v > 16 { 2 } else { v }
}

/// 已合并（键小写）响应头里的 gRPC 状态码（缺失 = 0 成功）。
pub fn grpc_status_from(headers: &BTreeMap<String, String>) -> i32 {
    parse_grpc_status(headers.get("grpc-status").map(|s| s.as_str()))
}

/// spec §4.4 容错读取：`dubbox-error-retry-after-ms` 去空白后为 ≤18 位十进制数字，否则 0。
pub fn parse_retry_after_ms(raw: Option<&str>) -> i64 {
    let s = match raw { None => return 0, Some(s) => s.trim() };
    if s.is_empty() || s.len() > 18 || !s.bytes().all(|b| b.is_ascii_digit()) {
        return 0;
    }
    s.parse::<i64>().unwrap_or(0)
}

/// 从响应头（已小写合并）构造 `DubboxError`（spec §4.2）。
pub fn error_from(headers: &BTreeMap<String, String>, grpc_code: i32) -> DubboxError {
    let mut details = BTreeMap::new();
    for (k, v) in headers {
        if let Some(name) = k.strip_prefix("dubbox-error-details-") {
            details.insert(name.to_string(), v.clone());
        }
    }
    let code = match headers.get("dubbox-error-code") {
        Some(c) if !c.is_empty() => c.clone(),
        _ => "DUBBOX_INTERNAL".to_string(),
    };
    let http_status = if code == "DUBBOX_MESSAGE_TOO_LARGE" {
        413
    } else {
        grpc_http(grpc_code)
    };
    DubboxError {
        code,
        grpc: grpc_name(grpc_code).to_string(),
        grpc_code,
        http_status,
        retryable: headers.get("dubbox-error-retryable").map(|s| s.as_str()) == Some("true"),
        retry_after_ms: parse_retry_after_ms(headers.get("dubbox-error-retry-after-ms").map(|s| s.as_str())),
        fix_hint: headers.get("grpc-message").filter(|s| !s.is_empty()).cloned().unwrap_or_else(|| "error".to_string()),
        details,
    }
}

// ===== 头集（小写合并） =====

/// 将 h2/HTTP `HeaderMap` 展平为「小写键 → 逗号连接值」的头集。
pub fn flatten_headers(map: &HeaderMap) -> BTreeMap<String, String> {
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

// ===== 结果类型 =====

/// 一次 unary 调用的原始结果（conformance / fuzz 用）。
#[derive(Debug, Clone)]
pub struct UnaryResult {
    pub wire_status: i32,
    pub headers: BTreeMap<String, String>,
    pub body: Vec<u8>,
    pub grpc_code: i32,
}

/// 流式调用结果（server-stream / bidi 客户端流）。
#[derive(Debug, Clone)]
pub struct StreamResult {
    pub wire_status: i32,
    pub headers: BTreeMap<String, String>,
    pub messages: Vec<Vec<u8>>,
    pub grpc_code: i32,
}

/// 信封调用参数。
#[derive(Debug, Clone, Default)]
pub struct CallOptions {
    pub schema_hash: String,
    pub deadline_ms: i64,
    pub idempotency_key: Option<String>,
    pub budget_token: Option<String>,
}

/// 客户端构造选项。
#[derive(Debug, Clone, Default)]
pub struct ClientOptions {
    /// 形如 `https://127.0.0.1:9446`；无证书时用 `http://...`（仅测试/loopback 明文）
    pub address: String,
    pub ca_file: Option<String>,
    pub cert_file: Option<String>,
    pub key_file: Option<String>,
    pub timeout_ms: u64,
}

// ===== 客户端 =====

struct TlsConfig {
    config: Arc<rustls::ClientConfig>,
}

/// Dubbox 客户端：一条 HTTP/2 连接（h2 `SendRequest` 克隆多路复用）。
pub struct Client {
    address: String,
    tls: Option<TlsConfig>,
    timeout: Duration,
    conn: Mutex<Option<h2::client::SendRequest<Bytes>>>,
    conn_task: Mutex<Option<tokio::task::JoinHandle<()>>>,
}

fn parse_address(address: &str) -> Result<(bool, String, u16, String), String> {
    let uri: Uri = address.parse().map_err(|e| format!("bad address {address}: {e}"))?;
    let scheme = uri.scheme_str().unwrap_or("https").to_string();
    let host = uri.host().ok_or_else(|| "address without host".to_string())?.to_string();
    let port = uri.port_u16().unwrap_or(if scheme == "https" { 443 } else { 80 });
    Ok((scheme == "https", host, port, scheme))
}

fn load_certs(path: &str) -> Result<Vec<rustls::pki_types::CertificateDer<'static>>, String> {
    let f = std::fs::File::open(path).map_err(|e| format!("open {path}: {e}"))?;
    let mut r = std::io::BufReader::new(f);
    rustls_pemfile::certs(&mut r)
        .collect::<Result<Vec<_>, _>>()
        .map_err(|e| format!("read certs {path}: {e}"))
}

fn load_key(path: &str) -> Result<rustls::pki_types::PrivateKeyDer<'static>, String> {
    let f = std::fs::File::open(path).map_err(|e| format!("open {path}: {e}"))?;
    let mut r = std::io::BufReader::new(f);
    rustls_pemfile::private_key(&mut r)
        .map_err(|e| format!("read key {path}: {e}"))?
        .ok_or_else(|| format!("no private key in {path}"))
}

impl Client {
    /// 构造客户端（不连接；首次调用时建立连接）。
    pub fn new(o: ClientOptions) -> Result<Self, String> {
        init_crypto_provider();
        let (is_tls, _, _, _) = parse_address(&o.address)?;
        let tls_cfg = if is_tls {
            let mut roots = rustls::RootCertStore::empty();
            if let Some(ca) = &o.ca_file {
                for c in load_certs(ca)? {
                    roots.add(c).map_err(|e| format!("add root: {e}"))?;
                }
            }
            #[allow(deprecated)]
            let builder = rustls::ClientConfig::builder()
                .with_root_certificates(roots);
            let config = if let (Some(cert), Some(key)) = (&o.cert_file, &o.key_file) {
                let certs = load_certs(cert)?;
                let key = load_key(key)?;
                builder.with_client_auth_cert(certs, key).map_err(|e| format!("client auth cert: {e}"))?
            } else {
                builder.with_no_client_auth()
            };
            Some(TlsConfig { config: Arc::new(config) })
        } else {
            None
        };
        let timeout_ms = if o.timeout_ms > 0 { o.timeout_ms } else { 10_000 };
        Ok(Client {
            address: o.address.trim_end_matches('/').to_string(),
            tls: tls_cfg,
            timeout: Duration::from_millis(timeout_ms),
            conn: Mutex::new(None),
            conn_task: Mutex::new(None),
        })
    }

    fn authority(&self) -> String {
        let (_, host, port, _) = parse_address(&self.address).expect("address validated");
        if host.contains(':') && !host.starts_with('[') {
            format!("[{host}]:{port}")
        } else {
            format!("{host}:{port}")
        }
    }

    async fn connect(&self) -> Result<h2::client::SendRequest<Bytes>, SdkError> {
        let mut guard = self.conn.lock().await;
        if let Some(send) = guard.as_ref() {
            let s = send.clone();
            if s.clone().ready().await.is_ok() {
                return Ok(s.clone());
            }
            *guard = None;
        }
        let (_, host, port, _) = parse_address(&self.address).map_err(terr)?;
        let addr = tokio::net::lookup_host((host.as_str(), port))
            .await
            .map_err(|e| terr(e.to_string()))?
            .next()
            .ok_or_else(|| terr("no address"))?;
        let tcp = tokio::time::timeout(self.timeout, tokio::net::TcpStream::connect(addr))
            .await
            .map_err(|_| terr("connect timeout"))?
            .map_err(|e| terr(e.to_string()))?;
        let _ = tcp.set_nodelay(true);
        let (send, task) = if let Some(tls) = &self.tls {
            let server_name = rustls::pki_types::ServerName::try_from(host.clone())
                .map_err(|e| terr(format!("server name: {e}")))?;
            let connector = tokio_rustls::TlsConnector::from(tls.config.clone());
            let stream = connector.connect(server_name, tcp).await
                .map_err(|e| terr(format!("tls: {e}")))?;
            let (send, conn) = handshake(stream).await.map_err(|e| terr(format!("h2: {e}")))?;
            (send, tokio::spawn(async move { let _ = conn.await; }))
        } else {
            let (send, conn) = handshake(tcp).await.map_err(|e| terr(format!("h2: {e}")))?;
            (send, tokio::spawn(async move { let _ = conn.await; }))
        };
        if let Some(old) = self.conn_task.lock().await.replace(task) {
            old.abort();
        }
        *guard = Some(send.clone());
        Ok(send)
    }

    fn base_request(&self, method: &str, headers: &HashMap<String, String>) -> Result<Request<()>, SdkError> {
        let (_, _, _, scheme) = parse_address(&self.address).map_err(terr)?;
        let path = if method.starts_with('/') { method.to_string() } else { format!("/{method}") };
        let uri: Uri = format!("{scheme}://{}{}", self.authority(), path)
            .parse()
            .map_err(|e| terr(format!("uri: {e}")))?;
        let mut b = Request::builder()
            .method(Method::POST)
            .uri(uri)
            .header("content-type", "application/dubbox+proto");
        for (k, v) in headers {
            b = b.header(
                HeaderName::from_bytes(k.as_bytes()).map_err(|e| terr(e.to_string()))?,
                HeaderValue::from_str(v).map_err(|e| terr(e.to_string()))?,
            );
        }
        b.body(()).map_err(|e| terr(e.to_string()))
    }

    /// 原始 unary 调用：头集原样发送（conformance 夹具逐字段断言用）。
    pub async fn unary(&self, method: &str, headers: &HashMap<String, String>, body: &[u8]) -> Result<UnaryResult, SdkError> {
        validate_headers(headers).map_err(terr)?;
        let mut send = self.connect().await?;
        let req = self.base_request(method, headers)?;
        let (resp_future, mut stream) = send.send_request(req, false)
            .map_err(|e| terr(format!("send_request: {e}")))?;
        tokio::time::timeout(self.timeout, send_all(&mut stream, Bytes::from(body.to_vec()), true))
            .await
            .map_err(|_| terr("send timeout (flow control window)"))??;
        let resp = tokio::time::timeout(self.timeout, resp_future)
            .await
            .map_err(|_| terr("response timeout"))?
            .map_err(|e| terr(format!("response: {e}")))?;
        let status = resp.status().as_u16() as i32;
        let mut headers = flatten_headers(resp.headers());
        headers.entry(":status".to_string()).or_insert_with(|| status.to_string());
        let mut stream = resp.into_body();
        let mut body_buf = Vec::new();
        while let Some(chunk) = stream.data().await {
            let c = chunk.map_err(|e| terr(format!("data: {e}")))?;
            body_buf.extend_from_slice(&c);
            let n = c.len();
            let _ = stream.flow_control().release_capacity(n);
        }
        if let Ok(Some(trailers)) = stream.trailers().await {
            for (k, v) in flatten_headers(&trailers) {
                headers.entry(k).or_insert(v);
            }
        }
        let grpc_code = grpc_status_from(&headers);
        Ok(UnaryResult { wire_status: status, headers, body: body_buf, grpc_code })
    }

    /// 流式调用（server-stream / bidi 客户端流）：frames 逐条加 5 字节 gRPC 帧前缀写出并半关闭。
    pub async fn stream(&self, method: &str, headers: &HashMap<String, String>, frames: &[Vec<u8>]) -> Result<StreamResult, SdkError> {
        validate_headers(headers).map_err(terr)?;
        let mut send = self.connect().await?;
        let req = self.base_request(method, headers)?;
        let (resp_future, mut stream) = send.send_request(req, false)
            .map_err(|e| terr(format!("send_request: {e}")))?;
        let mut all = BytesMut::new();
        for f in frames {
            all.extend_from_slice(&grpc_frame(f));
        }
        tokio::time::timeout(self.timeout, send_all(&mut stream, all.freeze(), true))
            .await
            .map_err(|_| terr("send timeout (flow control window)"))??;
        let resp = tokio::time::timeout(self.timeout, resp_future)
            .await
            .map_err(|_| terr("response timeout"))?
            .map_err(|e| terr(format!("response: {e}")))?;
        let status = resp.status().as_u16() as i32;
        let mut headers = flatten_headers(resp.headers());
        headers.entry(":status".to_string()).or_insert_with(|| status.to_string());
        let mut stream = resp.into_body();
        let mut raw = Vec::new();
        while let Some(chunk) = stream.data().await {
            let c = chunk.map_err(|e| terr(format!("data: {e}")))?;
            raw.extend_from_slice(&c);
            let _ = stream.flow_control().release_capacity(c.len());
        }
        if let Ok(Some(trailers)) = stream.trailers().await {
            for (k, v) in flatten_headers(&trailers) {
                headers.entry(k).or_insert(v);
            }
        }
        let grpc_code = grpc_status_from(&headers);
        let messages = parse_grpc_frames(&raw);
        Ok(StreamResult { wire_status: status, headers, messages, grpc_code })
    }

    /// 信封调用：自动补 `dubbox-version` / `dubbox-deadline` / `dubbox-schema-hash`（+ 幂等键/预算）。
    pub async fn call(&self, method: &str, body: &[u8], o: &CallOptions) -> Result<Vec<u8>, SdkError> {
        let mut headers = HashMap::new();
        headers.insert("dubbox-version".to_string(), "1".to_string());
        headers.insert("dubbox-deadline".to_string(), o.deadline_ms.to_string());
        headers.insert("dubbox-schema-hash".to_string(), o.schema_hash.clone());
        if let Some(k) = &o.idempotency_key {
            headers.insert("dubbox-idempotency-key".to_string(), k.clone());
        }
        if let Some(t) = &o.budget_token {
            headers.insert("dubbox-budget".to_string(), t.clone());
        }
        let r = self.unary(method, &headers, body).await?;
        if r.grpc_code != 0 {
            return Err(SdkError::Dubbox(error_from(&r.headers, r.grpc_code)));
        }
        Ok(r.body)
    }

    /// 全双工 / 客户端流式调用句柄（`send` / `close_send` / `recv` / `cancel` / `close`）。
    pub async fn new_stream(&self, method: &str, headers: &HashMap<String, String>) -> Result<ClientStream, SdkError> {
        validate_headers(headers).map_err(terr)?;
        let mut send = self.connect().await?;
        let req = self.base_request(method, headers)?;
        let (resp_future, send_stream) = send.send_request(req, false)
            .map_err(|e| terr(format!("send_request: {e}")))?;
        let (event_tx, event_rx) = mpsc::unbounded_channel::<StreamEvent>();

        // 读任务：等响应头 → 读 DATA 帧 → 读 trailers，全部经事件通道推给 facade
        let reader = tokio::spawn(async move {
            let resp = match resp_future.await {
                Ok(r) => r,
                Err(e) => {
                    let _ = event_tx.send(StreamEvent::Error(TransportError(format!("response: {e}"))));
                    return;
                }
            };
            let status = resp.status().as_u16() as i32;
            let mut headers = flatten_headers(resp.headers());
            headers.entry(":status".to_string()).or_insert_with(|| status.to_string());
            let _ = event_tx.send(StreamEvent::Headers(headers.clone()));
            let mut stream = resp.into_body();
            let mut acc: Vec<u8> = Vec::new();
            loop {
                match stream.data().await {
                    Some(Ok(chunk)) => {
                        acc.extend_from_slice(&chunk);
                        let _ = stream.flow_control().release_capacity(chunk.len());
                        while let Some(msg) = take_grpc_frame(&mut acc) {
                            if event_tx.send(StreamEvent::Message(msg)).is_err() {
                                return;
                            }
                        }
                    }
                    Some(Err(e)) => {
                        let _ = event_tx.send(StreamEvent::Error(TransportError(format!("data: {e}"))));
                        return;
                    }
                    None => break,
                }
            }
            if let Ok(Some(trailers)) = stream.trailers().await {
                for (k, v) in flatten_headers(&trailers) {
                    headers.entry(k).or_insert(v);
                }
            }
            let grpc_code = grpc_status_from(&headers);
            if grpc_code != 0 {
                let _ = event_tx.send(StreamEvent::Dubbox(error_from(&headers, grpc_code)));
            } else {
                let _ = event_tx.send(StreamEvent::Done(headers));
            }
        });

        Ok(ClientStream {
            inner: Arc::new(StreamInner {
                send: Mutex::new(Some(send_stream)),
                events: Mutex::new(event_rx),
                headers: Mutex::new(BTreeMap::new()),
                pending: Mutex::new(std::collections::VecDeque::new()),
                reader: Mutex::new(Some(reader)),
                grpc_code: AtomicI32::new(0),
                cancelled: AtomicBool::new(false),
                done: AtomicBool::new(false),
            }),
        })
    }
}

enum StreamEvent {
    Headers(BTreeMap<String, String>),
    Message(Vec<u8>),
    Done(BTreeMap<String, String>),
    Error(TransportError),
    Dubbox(DubboxError),
}

// ===== 全双工 / 客户端流句柄 =====

struct StreamInner {
    send: Mutex<Option<h2::SendStream<Bytes>>>,
    events: Mutex<mpsc::UnboundedReceiver<StreamEvent>>,
    headers: Mutex<BTreeMap<String, String>>,
    pending: Mutex<std::collections::VecDeque<Vec<u8>>>,
    reader: Mutex<Option<tokio::task::JoinHandle<()>>>,
    grpc_code: AtomicI32,
    cancelled: AtomicBool,
    done: AtomicBool,
}

/// 客户端流式调用句柄（`send` / `close_send` / `recv` / `cancel` / `close`）。
pub struct ClientStream {
    inner: Arc<StreamInner>,
}

impl ClientStream {
    /// 发送一条消息（加 5 字节 gRPC 帧前缀；遵守 HTTP/2 流控窗口）。
    pub async fn send(&self, msg: &[u8]) -> Result<(), SdkError> {
        let grp = grpc_frame(msg);
        let mut guard = self.inner.send.lock().await;
        let stream = guard.as_mut().ok_or_else(|| terr("stream closed"))?;
        send_all(stream, Bytes::from(grp), false).await
    }

    /// 半关闭请求流（END_STREAM）。
    pub async fn close_send(&self) -> Result<(), SdkError> {
        let mut guard = self.inner.send.lock().await;
        if let Some(mut stream) = guard.take() {
            stream.send_data(Bytes::new(), true)
                .map_err(|e| terr(format!("end_stream: {e}")))?;
        }
        Ok(())
    }

    /// 等待服务端响应头（流建立；含 trailers-only 错误头）。
    pub async fn response_headers(&self) -> Result<BTreeMap<String, String>, SdkError> {
        // 先消费事件直到拿到 Headers（并缓冲途中到达的消息）
        let mut ev = self.inner.events.lock().await;
        loop {
            if !self.inner.headers.lock().await.is_empty() {
                return Ok(self.inner.headers.lock().await.clone());
            }
            match ev.recv().await {
                Some(StreamEvent::Headers(h)) => {
                    *self.inner.headers.lock().await = h.clone();
                    return Ok(h);
                }
                Some(StreamEvent::Message(m)) => self.inner.pending.lock().await.push_back(m),
                Some(StreamEvent::Done(h)) => {
                    *self.inner.headers.lock().await = h.clone();
                    self.inner.done.store(true, Ordering::SeqCst);
                    return Ok(h);
                }
                Some(StreamEvent::Error(e)) => {
                    self.inner.done.store(true, Ordering::SeqCst);
                    return Err(SdkError::Transport(e));
                }
                Some(StreamEvent::Dubbox(e)) => {
                    self.inner.done.store(true, Ordering::SeqCst);
                    self.inner.grpc_code.store(e.grpc_code, Ordering::SeqCst);
                    return Err(SdkError::Dubbox(e));
                }
                None => return Err(terr("stream closed")),
            }
        }
    }

    /// 读取下一条消息。流正常结束返回 `Ok(None)`；非 0 grpc-status 返回 `DubboxError`。
    pub async fn recv(&self) -> Result<Option<Vec<u8>>, SdkError> {
        if let Some(m) = self.inner.pending.lock().await.pop_front() {
            return Ok(Some(m));
        }
        let mut ev = self.inner.events.lock().await;
        loop {
            match ev.recv().await {
                Some(StreamEvent::Message(m)) => return Ok(Some(m)),
                Some(StreamEvent::Headers(h)) => {
                    *self.inner.headers.lock().await = h;
                }
                Some(StreamEvent::Done(h)) => {
                    *self.inner.headers.lock().await = h;
                    self.inner.done.store(true, Ordering::SeqCst);
                    self.inner.grpc_code.store(0, Ordering::SeqCst);
                    return Ok(None);
                }
                Some(StreamEvent::Error(e)) => {
                    self.inner.done.store(true, Ordering::SeqCst);
                    return Err(SdkError::Transport(e));
                }
                Some(StreamEvent::Dubbox(e)) => {
                    self.inner.done.store(true, Ordering::SeqCst);
                    self.inner.grpc_code.store(e.grpc_code, Ordering::SeqCst);
                    return Err(SdkError::Dubbox(e));
                }
                None => return Ok(None),
            }
        }
    }

    /// 流结束后的 gRPC 状态码（未结束前为 0）。
    pub fn grpc_code(&self) -> i32 {
        self.inner.grpc_code.load(Ordering::SeqCst)
    }

    /// 取消流：发送 `RST_STREAM(CANCEL)`（幂等）。
    pub fn cancel(&self) {
        if self.inner.cancelled.swap(true, Ordering::SeqCst) {
            return;
        }
        // 立即发 RST_STREAM；h2 SendStream::send_reset 是同步方法
        if let Ok(mut guard) = self.inner.send.try_lock() {
            if let Some(mut stream) = guard.take() {
                stream.send_reset(h2::Reason::CANCEL);
            }
        } else {
            // 若写任务正持有锁（阻塞在容量等待），用独立任务在稍后重试
            let inner = self.inner.clone();
            tokio::spawn(async move {
                let mut guard = inner.send.lock().await;
                if let Some(mut stream) = guard.take() {
                    stream.send_reset(h2::Reason::CANCEL);
                }
            });
        }
        if let Some(handle) = self.inner.reader.try_lock().ok().and_then(|mut g| g.take()) {
            handle.abort();
        }
    }

    /// 释放资源（取消 + 回收任务句柄）。
    pub fn close(&self) {
        self.cancel();
        if let Ok(mut g) = self.inner.reader.try_lock() {
            if let Some(h) = g.take() {
                h.abort();
            }
        }
    }
}

impl Drop for ClientStream {
    fn drop(&mut self) {
        self.close();
    }
}

// ===== 帧与流控工具 =====

fn grpc_frame(msg: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(5 + msg.len());
    out.push(0);
    out.extend_from_slice(&(msg.len() as u32).to_be_bytes());
    out.extend_from_slice(msg);
    out
}

fn take_grpc_frame(acc: &mut Vec<u8>) -> Option<Vec<u8>> {
    if acc.len() < 5 {
        return None;
    }
    if acc[0] != 0 {
        return None;
    }
    let n = u32::from_be_bytes([acc[1], acc[2], acc[3], acc[4]]) as usize;
    if acc.len() < 5 + n {
        return None;
    }
    let msg = acc[5..5 + n].to_vec();
    acc.drain(0..5 + n);
    Some(msg)
}

fn parse_grpc_frames(raw: &[u8]) -> Vec<Vec<u8>> {
    let mut acc = raw.to_vec();
    let mut out = Vec::new();
    while let Some(m) = take_grpc_frame(&mut acc) {
        out.push(m);
    }
    out
}

/// 写出数据并（可选）半关闭：直接缓冲给 h2（与 Go/TS 缓冲整包一致），
/// 避免等流控窗口而服务端已拒绝时的死锁；h2 内部按窗口分帧。
async fn send_all(stream: &mut h2::SendStream<Bytes>, data: Bytes, end_stream: bool) -> Result<(), SdkError> {
    if data.is_empty() {
        if end_stream {
            stream.send_data(Bytes::new(), true)
                .map_err(|e| terr(format!("send_data: {e}")))?;
        }
        return Ok(());
    }
    stream.send_data(data, end_stream)
        .map_err(|e| terr(format!("send_data: {e}")))
}

async fn handshake<T: AsyncRead + AsyncWrite + Unpin>(io: T) -> Result<(h2::client::SendRequest<Bytes>, impl std::future::Future<Output = Result<(), h2::Error>>), h2::Error> {
    h2::client::handshake(io).await
}

/// 便捷：构造默认 deadline（当前时间 + 60s）的 CallOptions。
pub fn default_options(schema_hash: &str) -> CallOptions {
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0);
    CallOptions {
        schema_hash: schema_hash.to_string(),
        deadline_ms: now + 60_000,
        idempotency_key: None,
        budget_token: None,
    }
}
