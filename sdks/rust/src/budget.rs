//! 预算令牌（spec 0.8 §5）Rust SDK 侧实现：
//! `v1;id=…;calls=…;bytes=…;cost=…;depth=…;exp=<unix秒>;kid=<key-id>;sig=<64hex>`；
//! `sig = HMAC-SHA256(密钥[kid], sig= 之前的整个 ASCII 串)` 小写 hex。
//! 数据面只验签不签发（签发在控制面，spec §5.1）；与 Java `Budget` / Go / TS 共用同一规范串。

use hmac::{Hmac, Mac};
use sha2::Sha256;

use crate::DubboxError;

pub const EXP_SKEW_SECONDS: i64 = 30;

/// 解析结果：字段 + 验签结论。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Budget {
    pub id: String,
    pub calls: u64,
    pub bytes: u64,
    pub cost: u64,
    pub depth: u32,
    pub exp: i64,
    pub kid: String,
    pub sig: String,
}

/// 规范序列化串（`sig=` 之前，字段顺序固定；spec 0.6 §5）。
pub fn canonical(id: &str, calls: u64, bytes: u64, cost: u64, depth: u32, exp: i64, kid: &str) -> String {
    format!("v1;id={id};calls={calls};bytes={bytes};cost={cost};depth={depth};exp={exp};kid={kid}")
}

/// 计算签名（小写 hex）；控制面签发与数据面验签同口径。
pub fn sign(payload: &str, key: &[u8]) -> String {
    let mut mac = Hmac::<Sha256>::new_from_slice(key).expect("HMAC accepts any key length");
    mac.update(payload.as_bytes());
    let tag = mac.finalize().into_bytes();
    let mut out = String::with_capacity(tag.len() * 2);
    for b in tag {
        out.push_str(&format!("{b:02x}"));
    }
    out
}

/// 数据面验签（spec §5 规则 2）：
/// 任何失败返回 `DubboxError { code: DUBBOX_BUDGET_INVALID, details.cause, details.token_id? }`；
/// `keys` 为 `kid → 密钥字节`；`now_epoch_sec` 为当前 Unix 秒；允许 30s 时钟偏差。
pub fn parse(token: &str, keys: &std::collections::HashMap<String, Vec<u8>>, now_epoch_sec: i64) -> Result<Budget, DubboxError> {
    let best = token_id_of(token);
    if token.is_empty() {
        return Err(invalid("malformed", None));
    }
    let parts: Vec<&str> = token.split(';').collect();
    if parts.len() != 9 || parts[0] != "v1" {
        return Err(invalid("malformed", best.as_deref()));
    }
    const FIELDS: [&str; 8] = ["id", "calls", "bytes", "cost", "depth", "exp", "kid", "sig"];
    let mut vals: [&str; 8] = [""; 8];
    for (i, name) in FIELDS.iter().enumerate() {
        let part = parts[i + 1];
        let eq = match part.find('=') {
            Some(e) if e > 0 => e,
            _ => return Err(invalid("malformed", best.as_deref())),
        };
        if &part[..eq] != *name {
            return Err(invalid("malformed", best.as_deref()));
        }
        vals[i] = &part[eq + 1..];
    }
    let (id, kid, sig) = (vals[0], vals[6], vals[7]);
    if id.is_empty() || id.chars().count() > 128 {
        return Err(invalid("malformed", None));
    }
    if kid.is_empty() || kid.len() > 32
        || !kid.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'))
    {
        return Err(invalid("malformed", Some(id)));
    }
    if sig.len() != 64 || !sig.bytes().all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase()) {
        return Err(invalid("malformed", Some(id)));
    }
    let calls = digits_u64(vals[1]).ok_or_else(|| invalid("malformed", Some(id)))?;
    let bytes = digits_u64(vals[2]).ok_or_else(|| invalid("malformed", Some(id)))?;
    let cost = digits_u64(vals[3]).ok_or_else(|| invalid("malformed", Some(id)))?;
    let depth = digits_u64(vals[4]).ok_or_else(|| invalid("malformed", Some(id)))?;
    let exp = digits_i64(vals[5]).ok_or_else(|| invalid("malformed", Some(id)))?;
    if depth > u32::MAX as u64 {
        return Err(invalid("malformed", Some(id)));
    }
    let key = keys.get(kid).ok_or_else(|| invalid("unknown_kid", Some(id)))?;
    let payload = &token[..token.len() - 5 - 64]; // 去掉 ";sig=" + 64 hex
    let want = sign(payload, key);
    if !constant_time_eq(want.as_bytes(), sig.as_bytes()) {
        return Err(invalid("bad_signature", Some(id)));
    }
    if now_epoch_sec > exp + EXP_SKEW_SECONDS {
        return Err(invalid("expired", Some(id)));
    }
    Ok(Budget {
        id: id.to_string(),
        calls,
        bytes,
        cost,
        depth: depth as u32,
        exp,
        kid: kid.to_string(),
        sig: sig.to_string(),
    })
}

fn token_id_of(token: &str) -> Option<String> {
    for p in token.split(';') {
        if let Some(id) = p.strip_prefix("id=") {
            if !id.is_empty() {
                return Some(id.chars().take(128).collect());
            }
        }
    }
    None
}

fn digits_u64(s: &str) -> Option<u64> {
    if s.is_empty() || s.len() > 18 || !s.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    s.parse::<u64>().ok()
}

fn digits_i64(s: &str) -> Option<i64> {
    if s.is_empty() || s.len() > 18 || !s.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    s.parse::<i64>().ok()
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for i in 0..a.len() {
        diff |= a[i] ^ b[i];
    }
    diff == 0
}

fn invalid(cause: &str, token_id: Option<&str>) -> DubboxError {
    let mut details = std::collections::BTreeMap::new();
    details.insert("cause".to_string(), cause.to_string());
    if let Some(id) = token_id {
        details.insert("token_id".to_string(), id.to_string());
    }
    DubboxError {
        code: "DUBBOX_BUDGET_INVALID".to_string(),
        grpc: "invalid_argument".to_string(),
        grpc_code: 3,
        http_status: 400,
        retryable: false,
        retry_after_ms: 0,
        fix_hint: "Request a fresh dubbox-budget token from the control plane; do not edit or reuse expired tokens.".to_string(),
        details,
    }
}
