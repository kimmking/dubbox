/**
 * TS SDK 单元测试（不依赖 Java 服务端；跨进程行为由 conformance.test.ts 覆盖）：
 * 错误映射（含 §4.2 语义码 413 覆盖）、信封构建、gRPC↔HTTP 表完整性。
 */
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { DubboxClient, DubboxError, GRPC_HTTP, GRPC_NAME, errorFrom } from '../src/index.ts'

const rateLimited = {
  wireStatus: 200,
  grpcCode: 8,
  body: Buffer.alloc(0),
  headers: {
    ':status': '200',
    'grpc-status': '8',
    'dubbox-error-code': 'DUBBOX_RATE_LIMITED',
    'dubbox-error-retryable': 'true',
    'dubbox-error-retry-after-ms': '20',
    'grpc-message': 'Back off for retry_after_ms, then retry; reduce the call rate for this method/principal.',
    'dubbox-error-details-limit_qps': '50',
    'dubbox-error-details-retry_after_ms': '20',
  },
}

test('errorFrom: rate limited → 429 + retryable + details', () => {
  const e = errorFrom(rateLimited as never)
  assert.equal(e.code, 'DUBBOX_RATE_LIMITED')
  assert.equal(e.grpc, 'resource_exhausted')
  assert.equal(e.grpcCode, 8)
  assert.equal(e.httpStatus, 429)
  assert.equal(e.retryable, true)
  assert.equal(e.retryAfterMs, 20)
  assert.equal(e.details.limit_qps, '50')
  assert.match(e.message, /^DUBBOX_RATE_LIMITED: /)  // toString 会带 name 前缀，口径与 Go err.Error() 一致
  assert.ok(e instanceof DubboxError)
})

test('errorFrom: message too large 语义覆盖 → 413（与 Java httpStatusFor 同口径）', () => {
  const e = errorFrom({
    ...rateLimited,
    headers: {
      ...rateLimited.headers,
      'dubbox-error-code': 'DUBBOX_MESSAGE_TOO_LARGE',
      'dubbox-error-retryable': 'false',
      'dubbox-error-retry-after-ms': '0',
      'grpc-message': 'Split the payload or raise policy max_message_bytes via the control plane.',
      'dubbox-error-details-limit_bytes': '4194304',
      'dubbox-error-details-actual_bytes': '5242880',
    },
  } as never)
  assert.equal(e.httpStatus, 413)
  assert.equal(e.retryable, false)
  assert.equal(e.details.limit_bytes, '4194304')
  assert.equal(e.details.actual_bytes, '5242880')
})

test('errorFrom: 未知码回落 internal 500', () => {
  const e = errorFrom({ wireStatus: 200, grpcCode: 99, body: Buffer.alloc(0), headers: {} } as never)
  assert.equal(e.code, 'DUBBOX_INTERNAL')
  assert.equal(e.grpc, 'unknown')
  assert.equal(e.httpStatus, 500)
})

test('映射表覆盖 0–16 全部码且抽查 §4.1 关键值', () => {
  for (let c = 0; c <= 16; c++) {
    assert.ok(GRPC_NAME[c], `GRPC_NAME missing ${c}`)
    assert.ok(GRPC_HTTP[c], `GRPC_HTTP missing ${c}`)
  }
  for (const [c, want] of [[0, 200], [3, 400], [4, 504], [5, 404], [7, 403], [8, 429], [13, 500], [14, 503], [16, 401]]) {
    assert.equal(GRPC_HTTP[c], want)
  }
})

test('信封构建：读方法不带幂等键，写方法带', async () => {
  // 用本地 http2 明文服务器（loopback 显式构造，与 Java 明文构造器同口径）校验发出的头
  const http2 = await import('node:http2')
  const seen: Record<string, string> = {}
  const srv = http2.createServer()
  srv.on('stream', (s, hs) => {
    Object.assign(seen, hs)
    s.respond({ ':status': 200, 'content-type': 'application/dubbox+proto' })
    s.end(hs['dubbox-idempotency-key'] === 'ord-8f3c2a' ? 'ok-write' : 'ok')
  })
  await new Promise<void>((r) => srv.listen(0, '127.0.0.1', r))
  const port = (srv.address() as { port: number }).port
  const c = new DubboxClient({ address: `http://127.0.0.1:${port}` })
  const body = await c.call('svc.v1.Echo/Echo', Buffer.alloc(0), {
    schemaHash: 'f6'.repeat(32), deadlineMs: 1799999999000,
  })
  assert.equal(body.toString(), 'ok')
  assert.equal(seen['dubbox-version'], '1')
  assert.equal(seen['dubbox-deadline'], '1799999999000')
  assert.equal(seen['dubbox-schema-hash'], 'f6'.repeat(32))
  assert.equal(seen['dubbox-idempotency-key'], undefined)
  const body2 = await c.call('svc.v1.Echo/Create', Buffer.alloc(0), {
    schemaHash: 'f6'.repeat(32), deadlineMs: 1799999999000, idempotencyKey: 'ord-8f3c2a',
  })
  assert.equal(body2.toString(), 'ok-write')
  assert.equal(seen['dubbox-idempotency-key'], 'ord-8f3c2a')
  assert.equal(seen['content-type'], 'application/dubbox+proto')
  c.close()
  await new Promise<void>((r) => srv.close(() => r()))
})

test('HTTP/2 头值合法性：拒绝 CR/LF/NUL 与非 ASCII（与 Go/Java 同口径）', async () => {
  const http2 = await import('node:http2')
  const srv = http2.createServer()
  srv.on('stream', (s) => { s.respond({ ':status': 200 }); s.end('ok') })
  await new Promise<void>((r) => srv.listen(0, '127.0.0.1', r))
  const port = (srv.address() as { port: number }).port
  const c = new DubboxClient({ address: `http://127.0.0.1:${port}` })
  const ok = await c.unary('/svc/M', { 'dubbox-intent': 'checkout%2Dfz' }, Buffer.alloc(0))
  assert.equal(ok.grpcCode, 0)
  for (const bad of ['a\nb', 'a\rb', 'a\0b', '中文意图-fz']) {
    assert.throws(() => c.unary('/svc/M', { 'x-fz-ctrl': bad }, Buffer.alloc(0)), /invalid HTTP\/2 header value/)
    assert.throws(() => c.newStream('/svc/M', { 'x-fz-ctrl': bad }), /invalid HTTP\/2 header value/)
  }
  c.close()
  await new Promise<void>((r) => srv.close(() => r()))
})

// ---- 主题 9：spec §4.4「错误载荷容错读取」（三语言同口径，见 spec/conformance/wire_fuzz.py） ----
import { parseGrpcStatus, grpcStatusFrom, parseRetryAfterMs } from '../src/index.ts'

test('parseGrpcStatus: 合法 / 非法 / 越界', () => {
  assert.equal(parseGrpcStatus('8'), 8)
  assert.equal(parseGrpcStatus('16'), 16)
  assert.equal(parseGrpcStatus(' 0 '), 0)
  assert.equal(parseGrpcStatus('08'), 8)
  assert.equal(parseGrpcStatus('abc'), 2)
  assert.equal(parseGrpcStatus(''), 2)
  assert.equal(parseGrpcStatus('17'), 2)
  assert.equal(parseGrpcStatus('008'), 8, '3 位以内允许前导 0')
  assert.equal(parseGrpcStatus('0008'), 2, '4 位 → unknown')
  assert.equal(parseGrpcStatus('1e1'), 2)
  assert.equal(grpcStatusFrom({}), 0, 'grpc-status 缺失 = 成功')
  assert.equal(grpcStatusFrom({ 'grpc-status': 'abc' }), 2)
})

test('parseRetryAfterMs: 非负十进制（允许空白），否则 0', () => {
  assert.equal(parseRetryAfterMs('1200'), 1200)
  assert.equal(parseRetryAfterMs(' 100 '), 100)
  assert.equal(parseRetryAfterMs('007'), 7)
  assert.equal(parseRetryAfterMs('abc'), 0)
  assert.equal(parseRetryAfterMs('-5'), 0)
  assert.equal(parseRetryAfterMs('999999999999999999999999'), 0)
  assert.equal(parseRetryAfterMs(undefined), 0)
})

test('errorFrom: 缺省值与严格 retryable / 空串回落', () => {
  const e = errorFrom({ wireStatus: 200, grpcCode: 13, body: Buffer.alloc(0), headers: {} } as never)
  assert.equal(e.code, 'DUBBOX_INTERNAL')
  assert.equal(e.grpc, 'internal')
  assert.equal(e.httpStatus, 500)
  assert.equal(e.retryable, false)
  assert.equal(e.retryAfterMs, 0)
  assert.equal(e.fixHint, 'error')
  const e2 = errorFrom({
    wireStatus: 200, grpcCode: 2, body: Buffer.alloc(0),
    headers: { 'dubbox-error-code': '', 'dubbox-error-retryable': 'TRUE', 'dubbox-error-retry-after-ms': 'nope', 'grpc-message': '' },
  } as never)
  assert.equal(e2.code, 'DUBBOX_INTERNAL')
  assert.equal(e2.retryable, false)
  assert.equal(e2.retryAfterMs, 0)
  assert.equal(e2.fixHint, 'error')
})
