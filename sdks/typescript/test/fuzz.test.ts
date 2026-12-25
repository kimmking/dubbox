/**
 * P5 三语言差分 fuzz runner（TypeScript 侧）：设置 DUBBOX_FUZZ_CASES / DUBBOX_FUZZ_OUT 后，
 * 对 fuzz.py 生成的随机用例逐条发原始 unary 并输出规范化结果 JSONL。
 * 未设置环境变量时 Skip，不影响默认 conformance 测试。
 */
import { test, before, after } from 'node:test'
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import net from 'node:net'
import fs from 'node:fs'
import path from 'node:path'
import crypto from 'node:crypto'
import { fileURLToPath } from 'node:url'
import { DubboxClient } from '../src/index.ts'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const REPO = path.resolve(HERE, '..', '..', '..')
const CERTS = path.join(REPO, 'dubbox-transport-http', 'certs')
const CP = ['dubbox-transport-http', 'dubbox-core', 'dubbox-codec-proto']
  .map((m) => path.join(REPO, m, 'target', 'classes')).join(':')
const IN = process.env.DUBBOX_FUZZ_CASES
const OUT = process.env.DUBBOX_FUZZ_OUT

let proc: ReturnType<typeof spawn> | undefined
let client: DubboxClient

const freePort = () => new Promise<number>((resolve) => {
  const srv = net.createServer()
  srv.listen(0, '127.0.0.1', () => {
    const p = (srv.address() as net.AddressInfo).port
    srv.close(() => resolve(p))
  })
})

before(async () => {
  if (!IN || !OUT) return
  const certs = process.env.DUBBOX_CONFORMANCE_CERTS ?? CERTS
  const tls = {
    ca: fs.readFileSync(path.join(certs, 'ca.pem')),
    cert: fs.readFileSync(path.join(certs, 'client.pem')),
    key: fs.readFileSync(path.join(certs, 'client.key')),
  }
  if (process.env.DUBBOX_CONFORMANCE_TARGET) {
    client = new DubboxClient({ address: process.env.DUBBOX_CONFORMANCE_TARGET, ...tls })
    return
  }
  const port = await freePort()
  const bridgePort = await freePort()
  const java = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', 'java') : 'java'
  proc = spawn(java, [
    '-cp', CP, 'dev.dubbox.transport.ConformanceServer',
    String(port), path.join(CERTS, 'server.pem'), path.join(CERTS, 'server.key'), path.join(CERTS, 'ca.pem'),
    String(bridgePort),
  ], { stdio: ['ignore', 'pipe', 'inherit'] })
  const waitPort = async (p: number) => {
    const deadline = Date.now() + 15000
    while (Date.now() < deadline) {
      const ok = await new Promise<boolean>((res) => {
        const s = net.connect(p, '127.0.0.1')
        s.on('connect', () => { s.destroy(); res(true) })
        s.on('error', () => res(false))
      })
      if (ok) return true
      await new Promise((r) => setTimeout(r, 50))
    }
    return false
  }
  assert.ok(await waitPort(port) && await waitPort(bridgePort), 'ConformanceServer not listening')
  client = new DubboxClient({ address: `https://127.0.0.1:${port}`, ...tls })
})

after(() => { proc?.kill() })

if (IN && OUT) {
  test('differential fuzz runner', async () => {
    const fixture = JSON.parse(fs.readFileSync(IN, 'utf8'))
    const lines: string[] = []
    for (const c of fixture.cases) {
      const body = Buffer.from(c.body_hex, 'hex')
      let line: string
      try {
        const r = await client.unary(c.path, c.headers, body)
        if (r.grpcCode === 0) {
          line = JSON.stringify({ id: c.id, ok: true, body_sha256: crypto.createHash('sha256').update(r.body).digest('hex') })
        } else {
          line = JSON.stringify({
            id: c.id, ok: false,
            error_code: r.headers['dubbox-error-code'] ?? 'DUBBOX_INTERNAL',
            grpc_code: r.grpcCode,
          })
        }
      } catch {
        line = JSON.stringify({ id: c.id, ok: false, error_code: 'TRANSPORT_ERROR', grpc_code: -1 })
      }
      lines.push(line)
    }
    fs.writeFileSync(OUT, lines.join('\n') + '\n')
    client.close()
  })
} else {
  test('differential fuzz runner (skipped without env)', { skip: true }, () => {})
}
