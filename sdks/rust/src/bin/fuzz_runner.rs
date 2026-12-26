//! 信封差分 fuzz 的 Rust 侧 runner（由 `scripts/fuzz.sh` 调用；口径同 Go `TestFuzzRunner` / TS `test/fuzz.test.ts`）：
//!   DUBBOX_CONFORMANCE_TARGET=https://127.0.0.1:PORT \
//!   DUBBOX_CONFORMANCE_CERTS=certs \
//!   DUBBOX_FUZZ_CASES=/tmp/fuzz-cases.json \
//!   DUBBOX_FUZZ_OUT=/tmp/rust.jsonl \
//!   dubbox-fuzz-runner
//!
//! 读取 fuzz.py 生成的用例集（`{"cases":[{"id","path","headers","body_hex"}]}`），逐条发原始 unary，
//! 输出规范化 JSONL：成功 → `{"id","ok":true,"body_sha256":..}`；
//! 语义错误 → `{"id","ok":false,"error_code":..,"grpc_code":..}`；
//! 传输错误 → `{"id","ok":false,"error_code":"TRANSPORT_ERROR","grpc_code":-1}`。
//! 只依赖 std（手写最小 JSON 解析，避免给 SDK 引入 serde 运行时依赖）。

use std::collections::HashMap;
use std::io::Write;

use dubbox::{CallOptions, Client, ClientOptions};

fn main() {
    let cases_path = must_env("DUBBOX_FUZZ_CASES");
    let out_path = must_env("DUBBOX_FUZZ_OUT");
    let target = must_env("DUBBOX_CONFORMANCE_TARGET");
    let certs = std::env::var("DUBBOX_CONFORMANCE_CERTS").unwrap_or_else(|_| "dubbox-transport-http/certs".to_string());

    let raw = std::fs::read_to_string(&cases_path).unwrap_or_else(|e| fail(&format!("read {cases_path}: {e}")));
    let cases = parse_cases(&raw).unwrap_or_else(|e| fail(&format!("parse cases: {e}")));
    let client_opts = ClientOptions {
        address: target.clone(),
        ca_file: Some(format!("{certs}/ca.pem")),
        cert_file: Some(format!("{certs}/client.pem")),
        key_file: Some(format!("{certs}/client.key")),
        timeout_ms: 15_000,
    };
    let rt = tokio::runtime::Builder::new_multi_thread().enable_all().build()
        .unwrap_or_else(|e| fail(&format!("runtime: {e}")));
    let mut out_file = std::fs::File::create(&out_path).unwrap_or_else(|e| fail(&format!("create {out_path}: {e}")));
    let mut out_w = std::io::BufWriter::new(&mut out_file);
    eprintln!("cases={} target={target}", cases.len());
    rt.block_on(async {
        let client = Client::new(client_opts).unwrap_or_else(|e| fail(&format!("client: {e}")));
        for c in &cases {
            let body = hex_decode(&c.body_hex).unwrap_or_else(|| fail(&format!("bad hex in {}", c.id)));
            // 用例头原样发送：直接走 unary（不自动补信封），与 Go TestFuzzRunner 同路径
            let r = client.unary(&c.path, &c.headers, &body).await;
            let line = match r {
                Err(_) => format!("{{\"id\":\"{}\",\"ok\":false,\"error_code\":\"TRANSPORT_ERROR\",\"grpc_code\":-1}}", esc(&c.id)),
                Ok(r) if r.grpc_code == 0 => format!(
                    "{{\"id\":\"{}\",\"ok\":true,\"body_sha256\":\"{}\"}}",
                    esc(&c.id), sha256_hex(&r.body)),
                Ok(r) => {
                    let code = r.headers.get("dubbox-error-code").cloned().unwrap_or_else(|| "DUBBOX_INTERNAL".to_string());
                    format!("{{\"id\":\"{}\",\"ok\":false,\"error_code\":\"{}\",\"grpc_code\":{}}}",
                        esc(&c.id), esc(&code), r.grpc_code)
                }
            };
            use std::io::Write as _;
            let _ = writeln!(out_w, "{line}");
            let _ = out_w.flush();
            if std::env::var("DUBBOX_FUZZ_TRACE").is_ok() { eprintln!("done {}", c.id); }
        }
    });
    let _ = out_w.flush();
    let _ = CallOptions::default();
    let _ = HashMap::<String, String>::new();
}

fn must_env(k: &str) -> String {
    match std::env::var(k) {
        Ok(v) if !v.is_empty() => v,
        _ => fail(&format!("missing env {k}")),
    }
}

fn fail(msg: &str) -> ! {
    eprintln!("dubbox-fuzz-runner: {msg}");
    std::process::exit(1);
}

struct Case {
    id: String,
    path: String,
    headers: HashMap<String, String>,
    body_hex: String,
}

fn parse_cases(raw: &str) -> Result<Vec<Case>, String> {
    let mut p = JsonParser { s: raw.as_bytes(), i: 0 };
    p.ws();
    p.expect(b'{')?;
    let mut cases = Vec::new();
    loop {
        p.ws();
        if p.peek() == Some(b'}') { break; }
        let key = p.string()?;
        p.ws();
        p.expect(b':')?;
        p.ws();
        if key == "cases" {
            p.expect(b'[')?;
            loop {
                p.ws();
                if p.peek() == Some(b']') { p.i += 1; break; }
                cases.push(parse_case(&mut p)?);
                p.ws();
                if p.peek() == Some(b',') { p.i += 1; }
            }
        } else {
            p.skip_value()?;
        }
        p.ws();
        if p.peek() == Some(b',') { p.i += 1; }
    }
    Ok(cases)
}

fn parse_case(p: &mut JsonParser<'_>) -> Result<Case, String> {
    p.expect(b'{')?;
    let mut id = String::new();
    let mut path = String::new();
    let mut headers = HashMap::new();
    let mut body_hex = String::new();
    loop {
        p.ws();
        if p.peek() == Some(b'}') { p.i += 1; break; }
        let key = p.string()?;
        p.ws();
        p.expect(b':')?;
        p.ws();
        match key.as_str() {
            "id" => id = p.string()?,
            "path" => path = p.string()?,
            "body_hex" => body_hex = p.string()?,
            "headers" => headers = p.string_map()?,
            _ => p.skip_value()?,
        }
        p.ws();
        if p.peek() == Some(b',') { p.i += 1; }
    }
    Ok(Case { id, path, headers, body_hex })
}

struct JsonParser<'a> { s: &'a [u8], i: usize }

impl<'a> JsonParser<'a> {
    fn peek(&self) -> Option<u8> { self.s.get(self.i).copied() }
    fn ws(&mut self) { while matches!(self.peek(), Some(b' ' | b'\n' | b'\r' | b'\t')) { self.i += 1; } }
    fn expect(&mut self, b: u8) -> Result<(), String> {
        if self.peek() == Some(b) { self.i += 1; Ok(()) } else { Err(format!("expected '{}' at {}", b as char, self.i)) }
    }
    fn string(&mut self) -> Result<String, String> {
        self.expect(b'"')?;
        let mut out = String::new();
        while let Some(c) = self.peek() {
            self.i += 1;
            match c {
                b'"' => return Ok(out),
                b'\\' => {
                    let e = self.peek().ok_or("dangling escape")?;
                    self.i += 1;
                    match e {
                        b'"' => out.push('"'), b'\\' => out.push('\\'), b'/' => out.push('/'),
                        b'n' => out.push('\n'), b'r' => out.push('\r'), b't' => out.push('\t'),
                        b'b' => out.push('\u{8}'), b'f' => out.push('\u{c}'),
                        b'u' => {
                            if self.i + 4 > self.s.len() { return Err("bad \\u".into()); }
                            let h = std::str::from_utf8(&self.s[self.i..self.i + 4]).map_err(|e| e.to_string())?;
                            let cp = u32::from_str_radix(h, 16).map_err(|e| e.to_string())?;
                            self.i += 4;
                            out.push(char::from_u32(cp).unwrap_or('\u{fffd}'));
                        }
                        _ => return Err(format!("bad escape \\{}", e as char)),
                    }
                }
                _ => {
                    // 支持 UTF-8 多字节：按首字节推出长度，仅局部解码（避免对剩余全长做 UTF-8 校验）
                    self.i -= 1;
                    if c < 0x80 {
                        out.push(c as char);
                        self.i += 1;
                    } else {
                        let start = self.i;
                        let len = if c >> 5 == 0b0001_1110 { 2 } else if c >> 4 == 0b0000_1110 { 3 } else { 4 };
                        let end = (start + len).min(self.s.len());
                        let ch = std::str::from_utf8(&self.s[start..end]).map_err(|e| e.to_string())?;
                        out.push_str(ch);
                        self.i = end;
                    }
                }
            }
        }
        Err("unterminated string".into())
    }
    fn string_map(&mut self) -> Result<HashMap<String, String>, String> {
        self.expect(b'{')?;
        let mut m = HashMap::new();
        loop {
            self.ws();
            if self.peek() == Some(b'}') { self.i += 1; break; }
            let k = self.string()?;
            self.ws();
            self.expect(b':')?;
            self.ws();
            let v = self.string()?;
            m.insert(k, v);
            self.ws();
            if self.peek() == Some(b',') { self.i += 1; }
        }
        Ok(m)
    }
    fn skip_value(&mut self) -> Result<(), String> {
        self.ws();
        match self.peek() {
            Some(b'"') => { self.string()?; Ok(()) }
            Some(b'{') => {
                self.i += 1;
                loop {
                    self.ws();
                    if self.peek() == Some(b'}') { self.i += 1; return Ok(()); }
                    self.string()?;
                    self.ws(); self.expect(b':')?; self.ws();
                    self.skip_value()?;
                    self.ws();
                    if self.peek() == Some(b',') { self.i += 1; }
                }
            }
            Some(b'[') => {
                self.i += 1;
                loop {
                    self.ws();
                    if self.peek() == Some(b']') { self.i += 1; return Ok(()); }
                    self.skip_value()?;
                    self.ws();
                    if self.peek() == Some(b',') { self.i += 1; }
                }
            }
            Some(b't') => { self.i += 4; Ok(()) }
            Some(b'f') => { self.i += 5; Ok(()) }
            Some(b'n') => { self.i += 4; Ok(()) }
            Some(c) if c == b'-' || c.is_ascii_digit() => {
                while matches!(self.peek(), Some(c) if c.is_ascii_digit() || matches!(c, b'-' | b'+' | b'.' | b'e' | b'E')) { self.i += 1; }
                Ok(())
            }
            _ => Err(format!("unexpected byte at {}", self.i)),
        }
    }
}

fn esc(s: &str) -> String {
    s.replace('\\', "\\\\").replace('"', "\\\"").replace('\n', "\\n").replace('\r', "\\r").replace('\t', "\\t")
}

fn hex_decode(s: &str) -> Option<Vec<u8>> {
    if s.len() % 2 != 0 { return None; }
    let mut out = Vec::with_capacity(s.len() / 2);
    let b = s.as_bytes();
    let mut i = 0;
    while i < b.len() {
        let hi = (b[i] as char).to_digit(16)?;
        let lo = (b[i + 1] as char).to_digit(16)?;
        out.push((hi * 16 + lo) as u8);
        i += 2;
    }
    Some(out)
}

fn sha256_hex(data: &[u8]) -> String {
    use sha2::{Digest, Sha256};
    let d = Sha256::digest(data);
    let mut s = String::with_capacity(64);
    for b in d { s.push_str(&format!("{b:02x}")); }
    s
}
