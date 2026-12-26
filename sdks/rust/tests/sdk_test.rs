//! Rust SDK 单元测试：错误归一化（spec §4.4 容错读取）、预算令牌验签（spec 0.8 §5）、头值校验。

use std::collections::{BTreeMap, HashMap};

use dubbox::budget;
use dubbox::{error_from, grpc_status_from, parse_grpc_status, parse_retry_after_ms, validate_header_value, validate_headers};

fn hs(pairs: &[(&str, &str)]) -> BTreeMap<String, String> {
    pairs.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect()
}

#[test]
fn grpc_status_tolerant_read() {
    assert_eq!(parse_grpc_status(None), 0, "缺失 = 成功");
    assert_eq!(parse_grpc_status(Some("0")), 0);
    assert_eq!(parse_grpc_status(Some(" 3 ")), 3);
    assert_eq!(parse_grpc_status(Some("16")), 16);
    assert_eq!(parse_grpc_status(Some("003")), 3);
    assert_eq!(parse_grpc_status(Some("17")), 2, ">16 → unknown");
    assert_eq!(parse_grpc_status(Some("abc")), 2);
    assert_eq!(parse_grpc_status(Some("1000")), 2, ">3 digits");
    assert_eq!(parse_grpc_status(Some("")), 2);
    assert_eq!(parse_grpc_status(Some("-1")), 2);
}

#[test]
fn retry_after_ms_tolerant_read() {
    assert_eq!(parse_retry_after_ms(None), 0);
    assert_eq!(parse_retry_after_ms(Some("0")), 0);
    assert_eq!(parse_retry_after_ms(Some(" 20 ")), 20);
    assert_eq!(parse_retry_after_ms(Some("-1")), 0);
    assert_eq!(parse_retry_after_ms(Some("1.5")), 0);
    assert_eq!(parse_retry_after_ms(Some("1e3")), 0);
    assert_eq!(parse_retry_after_ms(Some("9999999999999999999")), 0, ">18 digits");
}

#[test]
fn error_from_maps_two_layer_error() {
    let h = hs(&[
        ("grpc-status", "8"),
        ("dubbox-error-code", "DUBBOX_RATE_LIMITED"),
        ("dubbox-error-retryable", "true"),
        ("dubbox-error-retry-after-ms", "20"),
        ("grpc-message", "Back off"),
        ("dubbox-error-details-limit_qps", "50"),
        ("dubbox-error-details-retry_after_ms", "20"),
    ]);
    assert_eq!(grpc_status_from(&h), 8);
    let e = error_from(&h, 8);
    assert_eq!(e.code, "DUBBOX_RATE_LIMITED");
    assert_eq!(e.grpc, "resource_exhausted");
    assert_eq!(e.http_status, 429);
    assert!(e.retryable);
    assert_eq!(e.retry_after_ms, 20);
    assert_eq!(e.fix_hint, "Back off");
    assert_eq!(e.details.get("limit_qps").map(|s| s.as_str()), Some("50"));

    // 同 gRPC 码 8，但 MESSAGE_TOO_LARGE → HTTP 413（spec §4.2）
    let h = hs(&[
        ("grpc-status", "8"),
        ("dubbox-error-code", "DUBBOX_MESSAGE_TOO_LARGE"),
        ("dubbox-error-retryable", "TRUE"),
        ("grpc-message", "too big"),
    ]);
    let e = error_from(&h, 8);
    assert_eq!(e.http_status, 413);
    assert!(!e.retryable, "retryable 仅严格小写 true 才为真（spec §4.4）");
}

#[test]
fn error_from_defaults_when_headers_missing() {
    let h = hs(&[("grpc-status", "13")]);
    let e = error_from(&h, 13);
    assert_eq!(e.code, "DUBBOX_INTERNAL");
    assert_eq!(e.grpc, "internal");
    assert_eq!(e.http_status, 500);
    assert_eq!(e.fix_hint, "error");
    assert_eq!(e.retry_after_ms, 0);
    assert!(!e.retryable);
}

const TEST_KEY_HEX: &str = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f";
const GOLDEN_TOKEN: &str = "v1;id=tok-budget-3;calls=3;bytes=1048576;cost=500000;depth=3;exp=4102444800;kid=k1;sig=89ef6d6191d6fff4676e60b11181547f21c4be555dcb89f52d3537ee4fb4cb3b";

fn test_key() -> Vec<u8> {
    let hex = TEST_KEY_HEX;
    (0..hex.len()).step_by(2).map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap()).collect()
}

fn keys() -> HashMap<String, Vec<u8>> {
    let mut m = HashMap::new();
    m.insert("k1".to_string(), test_key());
    m
}

#[test]
fn budget_sign_matches_golden_vector() {
    let payload = budget::canonical("tok-budget-3", 3, 1048576, 500000, 3, 4102444800, "k1");
    let sig = budget::sign(&payload, &test_key());
    assert_eq!(
        format!("{payload};sig={sig}"),
        GOLDEN_TOKEN,
        "SDK 签发口径必须与 spec/conformance/golden/budget-vectors.json 逐字节一致"
    );
}

#[test]
fn budget_parse_valid() {
    let b = budget::parse(GOLDEN_TOKEN, &keys(), 1_798_000_000).expect("valid");
    assert_eq!(b.id, "tok-budget-3");
    assert_eq!(b.kid, "k1");
    assert_eq!(b.calls, 3);
    assert_eq!(b.bytes, 1048576);
    assert_eq!(b.cost, 500000);
    assert_eq!(b.depth, 3);
    assert_eq!(b.exp, 4102444800);
}

#[test]
fn budget_parse_negatives() {
    let ks = keys();
    // 篡改载荷 → bad_signature
    let tampered = GOLDEN_TOKEN.replace("calls=3", "calls=4");
    let e = budget::parse(&tampered, &ks, 1_798_000_000).unwrap_err();
    assert_eq!(e.code, "DUBBOX_BUDGET_INVALID");
    assert_eq!(e.details.get("cause").map(|s| s.as_str()), Some("bad_signature"));
    assert_eq!(e.details.get("token_id").map(|s| s.as_str()), Some("tok-budget-3"));

    // 过期（now > exp + 30）
    let e = budget::parse(GOLDEN_TOKEN, &ks, 4102444800 + 31).unwrap_err();
    assert_eq!(e.details.get("cause").map(|s| s.as_str()), Some("expired"));
    // 偏差窗口内仍有效
    assert!(budget::parse(GOLDEN_TOKEN, &ks, 4102444800 + 30).is_ok());

    // 未知 kid
    let e = budget::parse(GOLDEN_TOKEN, &HashMap::new(), 1_798_000_000).unwrap_err();
    assert_eq!(e.details.get("cause").map(|s| s.as_str()), Some("unknown_kid"));
    // 服务端未配置任何密钥 → fail-closed unknown_kid
    assert_eq!(e.grpc_code, 3);
    assert_eq!(e.http_status, 400);

    // 畸形：字段顺序错误 / 数字非法 / 非小写 hex
    for bad in [
        "v1;calls=3;id=tok;bytes=1;cost=1;depth=1;exp=1;kid=k1;sig=00",
        "v1;id=tok;calls=x;bytes=1;cost=1;depth=1;exp=1;kid=k1;sig=0000000000000000000000000000000000000000000000000000000000000000",
        "v1;id=tok;calls=1;bytes=1;cost=1;depth=1;exp=1;kid=k1;sig=89EF6D6191D6FFF4676E60B11181547F21C4BE555DCB89F52D3537EE4FB4CB3B",
        "",
    ] {
        let e = budget::parse(bad, &ks, 1_798_000_000).unwrap_err();
        assert_eq!(e.details.get("cause").map(|s| s.as_str()), Some("malformed"), "token={bad}");
    }
}

#[test]
fn header_value_validation_matches_rfc9113() {
    assert!(validate_header_value("ok-value 123").is_ok());
    assert!(validate_header_value("tab\tok").is_ok());
    assert!(validate_header_value("a\nb").is_err());
    assert!(validate_header_value("a\rb").is_err());
    assert!(validate_header_value("a\0b").is_err());
    assert!(validate_header_value("非ASCII").is_err());

    let mut h = HashMap::new();
    h.insert("dubbox-version".to_string(), "1".to_string());
    assert!(validate_headers(&h).is_ok());
    h.insert("DUBBOX-Version".to_string(), "1".to_string());
    assert!(validate_headers(&h).is_err(), "头名必须小写");
    let mut h = HashMap::new();
    h.insert("x-fz-ctrl".to_string(), "a\nb".to_string());
    assert!(validate_headers(&h).is_err());
}
