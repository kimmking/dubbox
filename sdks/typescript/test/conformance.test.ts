/**
 * Dubbox/1 跨语言 conformance（TypeScript 侧，P2「三语言 conformance 全绿」）：
 * 读取共享夹具 spec/conformance/cases.json，对 Java 内核 ConformanceServer（mTLS）逐字段断言。
 * 断言口径：
 *  - 线上 H2 :status 在 trailers-only 错误下恒为 200（gRPC 惯例），夹具的 http_status 由 SDK 映射表核验；
 *  - grpc-message 即 fix_hint（服务端 buildErrorHeaders 直接写 fixHint）；
 *  - details 断言「夹具字段必须存在且相等」，允许服务端多带字段（如 policy_denied 的 fix_hint）；
 *  - details.method 服务端用无前导 / 的规范形（spec §2），夹具用 path 形，比较时归一化。
 */
import { test, before, after } from 'node:test'
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import net from 'node:net'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { DubboxClient, GRPC_NAME, GRPC_HTTP, errorFrom } from '../src/index.ts'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const SDK_ROOT = path.resolve(HERE, '..')
const REPO = path.resolve(SDK_ROOT, '..', '..')
const CERTS = path.join(REPO, 'dubbox-transport-http', 'certs')
const CP = ['dubbox-transport-http', 'dubbox-core', 'dubbox-codec-proto']
  .map((m) => path.join(REPO, m, 'target', 'classes')).join(':')

const CASES = JSON.parse(fs.readFileSync(path.join(REPO, 'spec/conformance/cases.json'), 'utf8'))
const HASH = 'f68924144f6a6112383e0e3287dfb9452a591fde4f20353684e325eebef359cc'

// golden 消息：68 字节（field1 seq=1 + field2 64 字节 payload），echo 逐字节回显
const MSG = Buffer.concat([
  Buffer.from([0x08, 0x01, 0x12, 0x40]),
  Buffer.alloc(64, 0x78),
])

let proc: ReturnType<typeof spawn> | undefined
let client: DubboxClient

// DUBBOX_CONFORMANCE_TARGET=https://host:port 指向外部 ConformanceServer 时不再本地拉起
// （跨主机集成验证用；证书目录可用 DUBBOX_CONFORMANCE_CERTS 指定，默认仓库 certs/）
const TARGET = process.env.DUBBOX_CONFORMANCE_TARGET

const caseById = (id: string) => {
  const c = (CASES.cases as any[]).find((x) => x.id === id)
  assert.ok(c, `case ${id} not in fixture`)
  return c
}

const normDetail = (k: string, v: string) => (k === 'method' && v.startsWith('/') ? v.slice(1) : v)

/** 夹具 expected_error ↔ SDK errorFrom() 解析结果逐字段断言（覆盖线上头 + SDK 映射两层）。 */
function assertWireError(exp: any, r: { wireStatus: number; headers: Record<string, string>; grpcCode: number }) {
  const err = errorFrom(r)
  assert.equal(r.wireStatus, 200, 'trailers-only 错误的 H2 :status 恒为 200')
  assert.equal(err.code, exp.code)
  assert.equal(r.headers['dubbox-error-code'], exp.code)
  assert.equal(r.grpcCode, exp.grpc_code)
  if (exp.grpc) assert.equal(err.grpc, exp.grpc)
  if (exp.http_status) assert.equal(err.httpStatus, exp.http_status)
  assert.equal(err.retryable, exp.retryable)
  assert.equal(String(exp.retryable), r.headers['dubbox-error-retryable'])
  assert.equal(err.retryAfterMs, exp.retry_after_ms)
  assert.equal(err.fixHint, exp.fix_hint, 'grpc-message 即 fix_hint')
  for (const [k, v] of Object.entries(exp.details ?? {})) {
    assert.ok(k in err.details, `missing detail ${k}`)
    assert.equal(normDetail(k, err.details[k]), normDetail(k, String(v)))
  }
}

/** 按夹具 id 发原始 unary（headers 逐字来自夹具）；reject 夹具无 path，按 method_kind 落到 Echo/Create。 */
function sendCase(id: string, o: { path?: string; body?: Buffer } = {}) {
  const c = caseById(id)
  const p = o.path ?? c.request.path
    ?? (c.request.headers['x-dubbox-method-kind'] === 'write'
      ? '/dubbox.conformance.v1.Echo/Create'
      : '/dubbox.conformance.v1.Echo/Echo')
  return client.unary(p, c.request.headers, o.body ?? MSG)
}

before(async () => {
  const certs = process.env.DUBBOX_CONFORMANCE_CERTS ?? CERTS
  if (TARGET) {
    client = new DubboxClient({
      address: TARGET,
      ca: fs.readFileSync(path.join(certs, 'ca.pem')),
      cert: fs.readFileSync(path.join(certs, 'client.pem')),
      key: fs.readFileSync(path.join(certs, 'client.key')),
    })
    return
  }
  const port = await new Promise<number>((resolve) => {
    const srv = net.createServer()
    srv.listen(0, '127.0.0.1', () => {
      const p = (srv.address() as net.AddressInfo).port
      srv.close(() => resolve(p))
    })
  })
  const java = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', 'java') : 'java'
  proc = spawn(java, [
    '-cp', CP, 'dev.dubbox.transport.ConformanceServer',
    String(port),
    path.join(CERTS, 'server.pem'), path.join(CERTS, 'server.key'), path.join(CERTS, 'ca.pem'),
  ], { stdio: ['ignore', 'pipe', 'inherit'] })
  // 就绪判定不依赖服务端 stdout：直接 TCP 探测端口（与 Java 侧 ConformanceTest 同口径，
  // 避免 READY 打印与 bind 之间的竞态把静默失败变成 ECONNREFUSED）
  const deadline = Date.now() + 15000
  let up = false
  while (Date.now() < deadline) {
    const ok = await new Promise<boolean>((res) => {
      const s = net.connect(port, '127.0.0.1')
      s.on('connect', () => { s.destroy(); res(true) })
      s.on('error', () => res(false))
    })
    if (ok) { up = true; break }
    if (proc!.exitCode !== null || proc!.signalCode) throw new Error('ConformanceServer exited before listening')
    await new Promise((r) => setTimeout(r, 50))
  }
  if (!up) throw new Error('ConformanceServer not listening in 15s')
  client = new DubboxClient({
    address: `https://127.0.0.1:${port}`,
    ca: fs.readFileSync(path.join(CERTS, 'ca.pem')),
    cert: fs.readFileSync(path.join(CERTS, 'client.pem')),
    key: fs.readFileSync(path.join(CERTS, 'client.key')),
  })
})

after(() => {
  client?.close()
  if (proc) proc.kill()
})

test('golden: TS 编码的 unary 帧（前缀+消息）与黄金帧逐字节相等（请求与响应同形）', () => {
  const reqHex = fs.readFileSync(path.join(REPO, 'spec/conformance/golden/unary-request-frame.hex'), 'utf8').trim()
  const respHex = fs.readFileSync(path.join(REPO, 'spec/conformance/golden/unary-response-frame.hex'), 'utf8').trim()
  const frame = Buffer.concat([Buffer.from([0, 0, 0, 0, MSG.length]), MSG])
  assert.equal(frame.toString('hex'), reqHex)
  assert.equal(frame.toString('hex'), respHex)
  const goldenMsg = CASES.golden.message_hex
  assert.equal(MSG.toString('hex'), goldenMsg)
})

test('unary_get_ok: 信封齐全回显（夹具头逐字发送）', async () => {
  const r = await sendCase('unary_get_ok')
  assert.equal(r.wireStatus, 200)
  assert.equal(r.grpcCode, 0)
  assert.ok(r.headers['grpc-status'] === undefined, '成功响应不带 grpc-status')
  assert.ok(r.body.equals(MSG), 'echo 逐字节回显')
})

test('unary_create_idempotent: 同幂等键重放返回同一对象', async () => {
  const r1 = await sendCase('unary_create_idempotent')
  const r2 = await sendCase('unary_create_idempotent')
  assert.equal(r1.grpcCode, 0)
  assert.ok(r1.body.equals(MSG) && r2.body.equals(r1.body))
})

test('missing_deadline: 缺 dubbox-deadline 拒绝', async () => {
  assertWireError(caseById('missing_deadline').expected_error, await sendCase('missing_deadline'))
})

test('expired_deadline: 过期 deadline 拒绝', async () => {
  assertWireError(caseById('expired_deadline').expected_error, await sendCase('expired_deadline'))
})

test('unknown_dubbox_header: 未知 dubbox-* 头拒绝（不静默忽略）', async () => {
  assertWireError(caseById('unknown_dubbox_header').expected_error, await sendCase('unknown_dubbox_header'))
})

test('client_supplied_principal: 客户端自设 principal 拒绝', async () => {
  assertWireError(caseById('client_supplied_principal').expected_error, await sendCase('client_supplied_principal'))
})

test('schema_hash_mismatch: descriptor 哈希不一致拒绝并回 expected/actual', async () => {
  assertWireError(caseById('schema_hash_mismatch').expected_error, await sendCase('schema_hash_mismatch'))
})

test('write_missing_idempotency_key: 写方法缺幂等键拒绝', async () => {
  assertWireError(caseById('write_missing_idempotency_key').expected_error, await sendCase('write_missing_idempotency_key'))
})

test('message_too_large: 5 MiB > 策略 4 MiB 上限（413 语义，流级流控可承载大请求体）', async () => {
  const big = Buffer.alloc(5242880, 0x61)
  const r = await sendCase('message_too_large', { path: '/dubbox.conformance.v1.Echo/TooLarge', body: big })
  assertWireError(caseById('message_too_large').expected_error, r)
})

test('rate_limited_per_principal: 突发打满 50 qps 令牌桶后稳定 429（retryable=true）', async () => {
  const c = caseById('rate_limited_per_principal')
  let last: any
  for (let i = 0; i < 300; i++) {
    last = await sendCase('rate_limited_per_principal', { path: '/dubbox.conformance.v1.Echo/RateLimit' })
    if (last.grpcCode !== 0) break
  }
  assert.ok(last && last.grpcCode !== 0, '300 次突发内必须触发限流')
  assertWireError(c.expected_error, last)
})

test('error_policy_denied: 控制面策略拒绝（policy_id 回传）', async () => {
  assertWireError(caseById('error_policy_denied').expected_error,
    await sendCase('error_policy_denied', { path: '/dubbox.conformance.v1.Echo/Deny' }))
})

test('error_budget_exhausted: 预算耗尽（scope/limit/policy_id 逐字段对齐）', async () => {
  assertWireError(caseById('error_budget_exhausted').expected_error,
    await sendCase('error_budget_exhausted', { path: '/dubbox.conformance.v1.Echo/Budget' }))
})

test('error_grpc_code_passthrough: 后端 grpc 码透传（unknown=2）', async () => {
  assertWireError(caseById('error_grpc_code_passthrough').expected_error,
    await sendCase('error_grpc_code_passthrough', { path: '/dubbox.conformance.v1.Echo/Passthrough' }))
})

test('unknown_method: 未注册方法拒绝（not_found=5，与 Java 侧对齐的附加用例）', async () => {
  const r = await client.unary('/dubbox.conformance.v1.Echo/Nope', {
    'dubbox-version': '1', 'dubbox-deadline': '1799999999000', 'dubbox-schema-hash': HASH,
  }, MSG)
  assert.equal(r.headers['dubbox-error-code'], 'DUBBOX_UNKNOWN_METHOD')
  assert.equal(r.grpcCode, 5)
})

// —— 夹具中暂不可执行用例（如实声明，不静默丢弃）——
test('server_stream_ok', { skip: '内核当前为 unary（P0 范围），流式在后续内核阶段接入' }, () => {})
test('bidi_chat_ok', { skip: '内核当前为 unary（P0 范围），流式在后续内核阶段接入' }, () => {})
test('budget_calls_exhausted', { skip: 'repeat 语义（第 1-3 次成功第 4 次起稳定拒绝）尚未在内核预算执行点实现；本轮单次拒绝口径已由 error_budget_exhausted 覆盖' }, () => {})
test('legacy_no_envelope', { skip: 'bridge 端点是独立能力声明（E3 迁移实验已验证）；Java 内核无 bridge 端点，原生端点必须拒绝空信封' }, () => {})
