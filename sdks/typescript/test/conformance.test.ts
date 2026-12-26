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
const HASH = '8a43d88a1947d5f1f8eb0ff58397337e8402c566eb69ed7992fb702fed7b24fc'

// golden 消息：68 字节（field1 seq=1 + field2 64 字节 payload），echo 逐字节回显
const MSG = Buffer.concat([
  Buffer.from([0x08, 0x01, 0x12, 0x40]),
  Buffer.alloc(64, 0x78),
])

let proc: ReturnType<typeof spawn> | undefined
let client: DubboxClient
let bridgeClient: DubboxClient | undefined // 迁移桥端点（独立端口，无信封可通）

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
  const p = o.path ?? c.request.path ?? c.request.endpoint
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
  const freePort = () => new Promise<number>((resolve) => {
    const srv = net.createServer()
    srv.listen(0, '127.0.0.1', () => {
      const p = (srv.address() as net.AddressInfo).port
      srv.close(() => resolve(p))
    })
  })
  const port = await freePort()
  const bridgePort = await freePort()
  const java = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', 'java') : 'java'
  proc = spawn(java, [
    '-cp', CP, 'dev.dubbox.transport.ConformanceServer',
    String(port),
    path.join(CERTS, 'server.pem'), path.join(CERTS, 'server.key'), path.join(CERTS, 'ca.pem'),
    String(bridgePort),
  ], { stdio: ['ignore', 'pipe', 'inherit'] })
  // 就绪判定不依赖服务端 stdout：直接 TCP 探测端口（与 Java 侧 ConformanceTest 同口径，
  // 避免 READY 打印与 bind 之间的竞态把静默失败变成 ECONNREFUSED）
  const waitPort = async (p: number) => {
    const deadline = Date.now() + 15000
    while (Date.now() < deadline) {
      const ok = await new Promise<boolean>((res) => {
        const s = net.connect(p, '127.0.0.1')
        s.on('connect', () => { s.destroy(); res(true) })
        s.on('error', () => res(false))
      })
      if (ok) return true
      if (proc!.exitCode !== null || proc!.signalCode) throw new Error('ConformanceServer exited before listening')
      await new Promise((r) => setTimeout(r, 50))
    }
    return false
  }
  if (!(await waitPort(port))) throw new Error('ConformanceServer not listening in 15s')
  if (!(await waitPort(bridgePort))) throw new Error('ConformanceServer bridge port not listening in 15s')
  const tls = {
    ca: fs.readFileSync(path.join(CERTS, 'ca.pem')),
    cert: fs.readFileSync(path.join(CERTS, 'client.pem')),
    key: fs.readFileSync(path.join(CERTS, 'client.key')),
  }
  client = new DubboxClient({ address: `https://127.0.0.1:${port}`, ...tls })
  bridgeClient = new DubboxClient({ address: `https://127.0.0.1:${bridgePort}`, ...tls })
})

after(() => {
  client?.close()
  bridgeClient?.close()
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
  // GA-03（0.6）：顶层头与 details.retry_after_ms 同值且落在 1..ceil(1000/limit_qps)=1..20
  const header = last.headers['dubbox-error-retry-after-ms']
  const detail = last.headers['dubbox-error-details-retry_after_ms']
  assert.ok(header && detail && header === detail, `retry_after_ms header=${header} details=${detail} want equal`)
  const n = Number(header)
  assert.ok(Number.isInteger(n) && n >= 1 && n <= 20, `retry_after_ms=${header} want 1..20 (GA-03)`)
  const exp = {
    ...c.expected_error,
    retry_after_ms: n,
    details: { ...c.expected_error.details, retry_after_ms: String(n) },
  }
  assertWireError(exp, last)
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

// —— 流式 / 预算重复 / 迁移桥（P2 流式支持，4 个原 Skip 用例转绿）——

test('server_stream_ok: server-stream 至少 3 条消息帧（信封齐全）', async () => {
  const c = caseById('server_stream_ok')
  const r = await client.stream(c.request.path, c.request.headers, [MSG])
  assert.equal(r.wireStatus, 200)
  assert.equal(r.grpcCode, 0)
  assert.ok(r.messages.length >= (c.expect.min_messages ?? 3), `messages=${r.messages.length}`)
  for (const m of r.messages) assert.ok(m.equals(MSG), 'stream 逐字节回显')
})

test('bidi_chat_ok: 客户端 3 条消息帧 → 服务端逐条回显', async () => {
  const c = caseById('bidi_chat_ok')
  const a = MSG
  const b = Buffer.from([1, 2, 3, 4])
  const d = Buffer.from([9, 8, 7])
  const r = await client.stream(c.request.path, c.request.headers, [a, b, d])
  assert.equal(r.wireStatus, 200)
  assert.equal(r.grpcCode, 0)
  assert.equal(r.messages.length, 3)
  assert.ok(r.messages[0].equals(a) && r.messages[1].equals(b) && r.messages[2].equals(d))
})

test('budget_calls_exhausted: calls=3 令牌前 3 次成功，第 4 次起稳定拒绝（E4 repeat 口径）', async () => {
  const c = caseById('budget_calls_exhausted')
  const succ = c.expected_error.repeat?.successes_before ?? 3
  for (let n = 1; n <= succ; n++) {
    const r = await sendCase('budget_calls_exhausted', { path: '/dubbox.conformance.v1.Echo/BudgetCalls' })
    assert.equal(r.grpcCode, 0, `call ${n} should succeed`)
    assert.ok(r.body.equals(MSG))
  }
  for (let n = succ + 1; n <= succ + 5; n++) {
    assertWireError(c.expected_error,
      await sendCase('budget_calls_exhausted', { path: '/dubbox.conformance.v1.Echo/BudgetCalls' }))
  }
})

test('legacy_no_envelope: 桥端点无信封可通；原生端点必须拒绝空信封', async () => {
  const c = caseById('legacy_no_envelope')
  if (!bridgeClient) {
    // 外部目标模式：可用 DUBBOX_CONFORMANCE_BRIDGE_TARGET 指定桥端点
    const bt = process.env.DUBBOX_CONFORMANCE_BRIDGE_TARGET
    if (!bt) return
    const bcerts = process.env.DUBBOX_CONFORMANCE_CERTS ?? CERTS
    bridgeClient = new DubboxClient({
      address: bt,
      ca: fs.readFileSync(path.join(bcerts, 'ca.pem')),
      cert: fs.readFileSync(path.join(bcerts, 'client.pem')),
      key: fs.readFileSync(path.join(bcerts, 'client.key')),
    })
  }
  const r = await bridgeClient.unary(c.request.path, c.request.headers, MSG)
  assert.equal(r.wireStatus, 200)
  assert.equal(r.grpcCode, 0)
  assert.ok(r.body.equals(MSG))
  const native = await client.unary(c.request.path, c.request.headers, MSG)
  assert.ok(native.grpcCode !== 0 && native.headers['dubbox-error-code'], '原生端点必须拒绝无信封调用')
})

// —— P3-3 全双工 / 客户端流 / 取消 / deadline（cases.json 4 个新用例）——

async function streamStats(): Promise<{ active: number; cancelled: number }> {
  const r = await client.unary('/dubbox.conformance.v1.Echo/StreamStats', {
    'dubbox-version': '1',
    'dubbox-deadline': String(Date.now() + 5000),
    'dubbox-schema-hash': HASH,
  }, Buffer.alloc(0))
  const m = /^active=(\d+);cancelled=(\d+)$/.exec(r.body.toString('ascii'))
  assert.ok(m, `stats body: ${r.body.toString()}`)
  return { active: Number(m![1]), cancelled: Number(m![2]) }
}

async function waitActiveZero(timeoutMs: number) {
  const deadline = Date.now() + timeoutMs
  while ((await streamStats()).active !== 0) {
    assert.ok(Date.now() < deadline, `active streams not released within ${timeoutMs}ms`)
    await new Promise((r) => setTimeout(r, 5))
  }
}

test('client_stream_ok: 客户端多条消息 + 半关闭 → 服务端单条聚合响应', async () => {
  const c = caseById('client_stream_ok')
  const s = client.newStream(c.request.path, c.request.headers)
  const msgs = [MSG, Buffer.from([1, 2, 3]), Buffer.from([4, 5])]
  for (const m of msgs) s.send(m)
  s.end()
  const got = await s.recv()
  assert.ok(got, '应收到聚合响应消息')
  const total = msgs.reduce((n, m) => n + m.length, 0)
  assert.equal(got!.toString('ascii'), `count=3;bytes=${total}`)
  assert.equal(await s.recv(), null, '聚合响应后流应正常结束')
  assert.equal(s.statusCode, 0)
  assert.equal(s.responseHeaders['grpc-status'], '0')
  await waitActiveZero(1000)
})

test('full_duplex_ok: 客户端未半关闭即收到逐条回显（消息级增量交错）', async () => {
  const c = caseById('full_duplex_ok')
  const s = client.newStream(c.request.path, c.request.headers)
  const hs = await s.response()
  assert.equal(hs[':status'], '200')
  const a = MSG
  const b = Buffer.from([1, 2, 3])
  s.send(a)
  const got1 = await s.recv() // 未 end：服务端应立即回显第一条
  assert.ok(got1 && got1.equals(a), '第一条消息应在半关闭前回显')
  s.send(b)
  const got2 = await s.recv()
  assert.ok(got2 && got2.equals(b), '第二条消息应增量回显')
  s.end()
  assert.equal(await s.recv(), null)
  assert.equal(s.statusCode, 0)
  await waitActiveZero(1000)
})

test('cancel_stream_ok: RST_STREAM(CANCEL) 后服务端释放流资源且不再写 trailers', async () => {
  const c = caseById('cancel_stream_ok')
  const before = await streamStats()
  const s = client.newStream(c.request.path, c.request.headers)
  await s.response()
  const deadline = Date.now() + 2000
  while ((await streamStats()).active === 0) {
    assert.ok(Date.now() < deadline, 'stream never became active')
    await new Promise((r) => setTimeout(r, 5))
  }
  const releaseMs = c.expect.release_ms ?? 100
  const t0 = Date.now()
  s.cancel()
  for (;;) {
    const st = await streamStats()
    if (st.active === 0 && st.cancelled > before.cancelled) break
    assert.ok(Date.now() - t0 < 2000, `stream not released after cancel: ${JSON.stringify(st)}`)
    await new Promise((r) => setTimeout(r, 5))
  }
  const elapsed = Date.now() - t0
  assert.ok(elapsed <= releaseMs, `cancel release took ${elapsed}ms > ${releaseMs}ms`)
})

test('deadline_stream_ok: grpc-timeout 到期返回 DEADLINE_EXCEEDED(4) 并释放流资源', async () => {
  const c = caseById('deadline_stream_ok')
  const timeoutMs = c.expect.timeout_ms ?? 200
  const headers = { ...c.request.headers, 'grpc-timeout': `${timeoutMs}m` }
  const t0 = Date.now()
  const r = await client.stream(c.request.path, headers, [MSG])
  const elapsed = Date.now() - t0
  assert.equal(r.grpcCode, 4, 'deadline_exceeded = 4')
  assert.equal(r.headers['dubbox-error-code'], 'DUBBOX_DEADLINE_EXPIRED')
  assert.ok(elapsed < 1500, `deadline not enforced in time: ${elapsed}ms`)
  await waitActiveZero(500)
})

test('wire_ctrl_char_rejected: 控制字符头值客户端一致拒绝（fuzz 高价值种子 fz-0867）', () => {
  const c = caseById('wire_ctrl_char_rejected')
  assert.throws(() => client.unary(c.request.path, c.request.headers, MSG), /invalid HTTP\/2 header value/)
})

// —— spec 0.6（GA-16/22/23）新增夹具 ——

test('priority risk: version 缺失先于 deadline 缺失；客户端自设 principal 先于未知 dubbox-* 头（GA-22）', async () => {
  for (const id of ['priority_missing_version_and_deadline', 'priority_principal_over_unknown_header']) {
    assertWireError(caseById(id).expected_error, await sendCase(id))
  }
})

test('budget_invalid_signature / budget_expired: 验签失败与过期均 fail-closed → DUBBOX_BUDGET_INVALID（GA-16）', async () => {
  for (const id of ['budget_invalid_signature', 'budget_expired']) {
    assertWireError(caseById(id).expected_error, await sendCase(id))
  }
})

test('idempotent_replay_ok: 首次无 replay 头，同键同 payload 重放带 dubbox-idempotent-replay: true（GA-23）', async () => {
  const r1 = await sendCase('idempotent_replay_ok')
  assert.equal(r1.grpcCode, 0)
  assert.ok(r1.body.equals(MSG))
  assert.equal(r1.headers['dubbox-idempotent-replay'], undefined, '首次成功不得带 replay 头')
  const r2 = await sendCase('idempotent_replay_ok')
  assert.equal(r2.grpcCode, 0)
  assert.ok(r2.body.equals(r1.body))
  assert.equal(r2.headers['dubbox-idempotent-replay'], 'true', '重放必须带 replay 头')
  const conflict = await sendCase('idempotent_replay_ok', { body: Buffer.from([0x08, 0x02, 0x12, 0x00]) })
  assert.equal(conflict.grpcCode, 6)
  assert.equal(conflict.headers['dubbox-error-code'], 'DUBBOX_IDEMPOTENCY_CONFLICT')
  assert.equal(conflict.headers['dubbox-error-details-key'], 'idem-replay-1')
})

test('idempotency_conflict: 同键不同 payload → DUBBOX_IDEMPOTENCY_CONFLICT(6/409)（GA-23）', async () => {
  const c = caseById('idempotency_conflict')
  const first = await sendCase('idempotency_conflict') // golden 首次成功
  assert.equal(first.grpcCode, 0)
  assertWireError(c.expected_error,
    await sendCase('idempotency_conflict', { body: Buffer.from([0x08, 0x02, 0x12, 0x00]) }))
})
