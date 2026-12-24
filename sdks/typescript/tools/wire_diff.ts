/**
 * 主题 9 差分 fuzz 的 TS 侧执行器（由 spec/conformance/wire_fuzz.py 调用）：
 *   node tools/wire_diff.ts <cases.tsv>
 * 输入 TSV：每行 id<TAB>header=value<TAB>...（头名小写，模拟「响应头已小写合并」的 wire 形态）。
 * 输出 TSV：id<TAB>ok=1 或 id<TAB>code=..<TAB>grpc=..<TAB>grpc_code=..<TAB>http_status=..<TAB>retryable=..
 * <TAB>retry_after_ms=..<TAB>fix_hint=..<TAB>detail:<k>=<v>...
 * 走的就是 grpcStatusFrom（unary/stream/ClientStream 的同一函数）与 errorFrom 生产路径。
 */
import fs from 'node:fs'
import { errorFrom, grpcStatusFrom } from '../src/index.ts'

const file = process.argv[2]
if (!file) {
  console.error('usage: node tools/wire_diff.ts <cases.tsv>')
  process.exit(2)
}
const out: string[] = []
for (const line of fs.readFileSync(file, 'utf8').split('\n')) {
  if (line.length === 0) continue
  const parts = line.split('\t')
  const h: Record<string, string> = {}
  for (const p of parts.slice(1)) {
    const eq = p.indexOf('=')
    if (eq > 0) h[p.slice(0, eq)] = p.slice(eq + 1)
  }
  const code = grpcStatusFrom(h)
  let rec = parts[0] + '\t'
  if (code === 0) {
    rec += 'ok=1'
  } else {
    const e = errorFrom({ wireStatus: 200, headers: h, body: Buffer.alloc(0), grpcCode: code })
    rec += `code=${e.code}\tgrpc=${e.grpc}\tgrpc_code=${e.grpcCode}\thttp_status=${e.httpStatus}\tretryable=${e.retryable}\tretry_after_ms=${e.retryAfterMs}\tfix_hint=${e.fixHint}`
    for (const k of Object.keys(e.details).sort()) rec += `\tdetail:${k}=${e.details[k]}`
  }
  out.push(rec)
}
process.stdout.write(out.join('\n') + '\n')
