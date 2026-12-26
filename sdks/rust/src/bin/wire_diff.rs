//! wire 差分 fuzz 的 Rust 侧执行器（由 `spec/conformance/wire_fuzz.py` 调用）：
//!   dubbox-wire-diff <cases.tsv>
//! 输入 TSV：每行 `id<TAB>header=value<TAB>...`（头名小写，模拟响应头已小写合并）。
//! 输出 TSV：`id<TAB>ok=1` 或 `id<TAB>code=..<TAB>grpc=..<TAB>grpc_code=..<TAB>http_status=..<TAB>retryable=..<TAB>retry_after_ms=..<TAB>fix_hint=..<TAB>detail:<k>=<v>...`
//! 走与生产路径相同的 `grpc_status_from` / `error_from`（spec §4.4 容错读取）。

use std::collections::BTreeMap;
use std::io::{BufRead, Write};

fn main() {
    let path = match std::env::args().nth(1) {
        Some(p) => p,
        None => {
            eprintln!("usage: dubbox-wire-diff <cases.tsv>");
            std::process::exit(2);
        }
    };
    let f = match std::fs::File::open(&path) {
        Ok(f) => f,
        Err(e) => {
            eprintln!("open {path}: {e}");
            std::process::exit(1);
        }
    };
    let reader = std::io::BufReader::new(f);
    let stdout = std::io::stdout();
    let mut out = std::io::BufWriter::new(stdout.lock());
    for line in reader.lines() {
        let line = match line {
            Ok(l) => l,
            Err(_) => break,
        };
        if line.is_empty() {
            continue;
        }
        let parts: Vec<&str> = line.split('\t').collect();
        let id = parts[0];
        let mut h: BTreeMap<String, String> = BTreeMap::new();
        for p in &parts[1..] {
            if let Some(eq) = p.find('=') {
                if eq > 0 {
                    h.insert(p[..eq].to_string(), p[eq + 1..].to_string());
                }
            }
        }
        let code = dubbox::grpc_status_from(&h);
        let mut rec = format!("{id}\t");
        if code == 0 {
            rec.push_str("ok=1");
        } else {
            let e = dubbox::error_from(&h, code);
            rec.push_str(&format!(
                "code={}\tgrpc={}\tgrpc_code={}\thttp_status={}\tretryable={}\tretry_after_ms={}\tfix_hint={}",
                e.code, e.grpc, e.grpc_code, e.http_status, e.retryable, e.retry_after_ms, e.fix_hint
            ));
            for (k, v) in &e.details {
                rec.push_str(&format!("\tdetail:{k}={v}"));
            }
        }
        let _ = writeln!(out, "{rec}");
    }
    let _ = out.flush();
}
