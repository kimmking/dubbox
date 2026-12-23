/**
 * Dubbox TypeScript SDK（P2，零依赖）：
 * HTTP/2 + mTLS 上的 Dubbox/1 调用信封（spec/dubbox-1.md 0.3）。
 * 仅用 Node 内建模块（node:http2）；错误模型两层：DUBBOX_* 语义 reason + gRPC 基础码。
 */
import http2 from 'node:http2'
import type { ClientHttp2Session, IncomingHttpHeaders } from 'node:http2'

/** gRPC 状态码 → 语义名（spec §4.1）。 */
export const GRPC_NAME: Record<number, string> = {
  0: 'ok', 1: 'cancelled', 2: 'unknown', 3: 'invalid_argument', 4: 'deadline_exceeded',
  5: 'not_found', 6: 'already_exists', 7: 'permission_denied', 8: 'resource_exhausted',
  9: 'failed_precondition', 10: 'aborted', 11: 'out_of_range', 12: 'unimplemented',
  13: 'internal', 14: 'unavailable', 15: 'data_loss', 16: 'unauthenticated',
}

/** gRPC 状态码 → HTTP 状态（spec §4.1，Google 标准映射）。 */
export const GRPC_HTTP: Record<number, number> = {
  0: 200, 1: 499, 2: 500, 3: 400, 4: 504, 5: 404, 6: 409, 7: 403, 8: 429,
  9: 400, 10: 409, 11: 400, 12: 501, 13: 500, 14: 503, 15: 500, 16: 401,
}

/** 两层错误（spec §4）：JSON 形态时各字段与 google.rpc.ErrorInfo 对齐。 */
export class DubboxError extends Error {
  code: string
  grpc: string
  grpcCode: number
  httpStatus: number
  retryable: boolean
  retryAfterMs: number
  fixHint: string
  details: Record<string, string>

  constructor(init: {
    code: string; grpc: string; grpcCode: number; httpStatus: number
    retryable: boolean; retryAfterMs: number; fixHint: string; details: Record<string, string>
  }) {
    super(`${init.code}: ${init.fixHint}`)
    this.name = 'DubboxError'
    this.code = init.code
    this.grpc = init.grpc
    this.grpcCode = init.grpcCode
    this.httpStatus = init.httpStatus
    this.retryable = init.retryable
    this.retryAfterMs = init.retryAfterMs
    this.fixHint = init.fixHint
    this.details = init.details
  }
}

/** 一次 unary 调用的原始结果（conformance 用）：头已小写合并，grpc-status 缺失即成功。 */
export interface UnaryResult {
  wireStatus: number
  headers: Record<string, string>
  body: Buffer
  grpcCode: number
}

export interface CallOptions {
  schemaHash: string
  deadlineMs: number
  idempotencyKey?: string
}

/** 一次流式调用的原始结果：messages 为服务端按序返回的消息体（已去 gRPC 帧前缀）。 */
export interface StreamResult {
  wireStatus: number
  headers: Record<string, string>
  messages: Buffer[]
  grpcCode: number
}

export interface DubboxClientOptions {
  address: string
  ca?: Buffer
  cert?: Buffer
  key?: Buffer
}

function flatten(h: IncomingHttpHeaders): Record<string, string> {
  const out: Record<string, string> = {}
  for (const [k, v] of Object.entries(h)) {
    if (v === undefined) continue
    out[k.toLowerCase()] = Array.isArray(v) ? v.join(', ') : String(v)
  }
  return out
}

/** 从 trailers-only 错误响应头构造 DubboxError（非 0 grpc-status 才是错误）。 */
export function errorFrom(r: UnaryResult): DubboxError {
  const h = r.headers
  const details: Record<string, string> = {}
  for (const [k, v] of Object.entries(h)) {
    if (k.startsWith('dubbox-error-details-')) details[k.slice('dubbox-error-details-'.length)] = v
  }
  return new DubboxError({
    code: h['dubbox-error-code'] ?? 'DUBBOX_INTERNAL',
    grpc: GRPC_NAME[r.grpcCode] ?? 'unknown',
    grpcCode: r.grpcCode,
    // spec §4.2：同一 gRPC 码 8 下按 reason 区分 —— 消息过大 413，限流/预算 429（与 Java 客户端 httpStatusFor 同口径）
    httpStatus: h['dubbox-error-code'] === 'DUBBOX_MESSAGE_TOO_LARGE'
      ? 413
      : (GRPC_HTTP[r.grpcCode] ?? 500),
    retryable: h['dubbox-error-retryable'] === 'true',
    retryAfterMs: Number(h['dubbox-error-retry-after-ms'] ?? 0),
    fixHint: h['grpc-message'] ?? 'error',
    details,
  })
}

/** Dubbox 客户端：单 HTTP/2 会话多路复用；mTLS 证书通过 options 提供。 */
export class DubboxClient {
  private session: ClientHttp2Session

  constructor(opts: DubboxClientOptions) {
    this.session = http2.connect(opts.address, {
      ca: opts.ca ? [opts.ca] : undefined,
      cert: opts.cert,
      key: opts.key,
      ALPNProtocols: ['h2'],
    })
  }

  /** 原始 unary：头集原样发送（conformance 夹具逐字段断言用）。 */
  unary(method: string, headers: Record<string, string>, body: Uint8Array): Promise<UnaryResult> {
    return new Promise((resolve, reject) => {
      const req = this.session.request({
        ':method': 'POST',
        ':path': method.startsWith('/') ? method : '/' + method,
        'content-type': 'application/dubbox+proto',
        ...headers,
      })
      const chunks: Buffer[] = []
      let hs: Record<string, string> = {}
      req.on('response', (h) => { hs = flatten(h) })
      req.on('data', (c: Buffer) => chunks.push(c))
      req.on('error', reject)
      req.on('close', () => {
        // trailers-only：错误头在 response 事件；成功无 grpc-status
        const grpcCode = hs['grpc-status'] !== undefined ? Number(hs['grpc-status']) : 0
        resolve({ wireStatus: Number(hs[':status'] ?? 0), headers: hs, body: Buffer.concat(chunks), grpcCode })
      })
      req.end(body)
    })
  }

  /**
   * 流式调用（server-stream / bidi 客户端流形态）：frames 每条加 5 字节 gRPC 帧前缀顺序写出并
   * 结束请求流，读回服务端返回的全部消息帧直到流结束。trailers 的 grpc-status / dubbox-error-*
   * 合并进 headers，错误映射口径与 unary 相同（errorFrom）。
   */
  stream(method: string, headers: Record<string, string>, frames: Uint8Array[]): Promise<StreamResult> {
    return new Promise((resolve, reject) => {
      const req = this.session.request({
        ':method': 'POST',
        ':path': method.startsWith('/') ? method : '/' + method,
        'content-type': 'application/dubbox+proto',
        ...headers,
      })
      const chunks: Buffer[] = []
      let hs: Record<string, string> = {}
      req.on('response', (h) => { hs = flatten(h) })
      req.on('trailers', (h) => { hs = { ...hs, ...flatten(h) } })
      req.on('data', (c: Buffer) => chunks.push(c))
      req.on('error', reject)
      req.on('close', () => {
        const raw = Buffer.concat(chunks)
        const messages: Buffer[] = []
        for (let off = 0; off + 5 <= raw.length;) {
          const n = raw.readUInt32BE(off + 1)
          if (off + 5 + n > raw.length) break
          messages.push(raw.subarray(off + 5, off + 5 + n))
          off += 5 + n
        }
        const grpcCode = hs['grpc-status'] !== undefined ? Number(hs['grpc-status']) : 0
        resolve({ wireStatus: Number(hs[':status'] ?? 0), headers: hs, messages, grpcCode })
      })
      const parts: Buffer[] = []
      for (const m of frames) {
        const hdr = Buffer.alloc(5)
        hdr.writeUInt32BE(m.length, 1)
        parts.push(hdr, Buffer.from(m))
      }
      req.end(Buffer.concat(parts))
    })
  }

  /** 信封调用：自动补 dubbox-version/deadline/schema-hash（+写方法幂等键）；非 0 grpc-status 抛 DubboxError。 */
  async call(method: string, body: Uint8Array, o: CallOptions): Promise<Buffer> {
    const headers: Record<string, string> = {
      'dubbox-version': '1',
      'dubbox-deadline': String(o.deadlineMs),
      'dubbox-schema-hash': o.schemaHash,
    }
    if (o.idempotencyKey) headers['dubbox-idempotency-key'] = o.idempotencyKey
    const r = await this.unary(method, headers, body)
    if (r.grpcCode !== 0) throw errorFrom(r)
    return r.body
  }

  close(): void {
    this.session.close()
  }
}
