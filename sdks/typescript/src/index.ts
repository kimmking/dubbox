/**
 * Dubbox TypeScript SDK（P2，零依赖）：
 * HTTP/2 + mTLS 上的 Dubbox/1 调用信封（spec/dubbox-1.md 0.3）。
 * 仅用 Node 内建模块（node:http2）；错误模型两层：DUBBOX_* 语义 reason + gRPC 基础码。
 */
import http2 from 'node:http2'
import type { ClientHttp2Session, ClientHttp2Stream, IncomingHttpHeaders } from 'node:http2'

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


/** spec §4.4 容错读取：grpc-status 去前后空白后必须是 1–3 位十进制数字且 ≤16，否则 → 2（unknown）。 */
export function parseGrpcStatus(raw: string): number {
  const s = raw.trim()
  if (s.length === 0 || s.length > 3 || !/^[0-9]+$/.test(s)) return 2
  const v = Number(s)
  return v <= 16 ? v : 2
}

/** 从已小写合并的响应头取 gRPC 状态码：缺失 = 0（成功，trailers-only 语义），非法 = 2（unknown）。 */
export function grpcStatusFrom(h: Record<string, string>): number {
  const raw = h['grpc-status']
  return raw === undefined ? 0 : parseGrpcStatus(raw)
}

/** 非负十进制整数（允许前后空白，≤18 位），否则 0（spec §4.4 容错读取）。 */
export function parseRetryAfterMs(raw: string | undefined): number {
  if (raw === undefined) return 0
  const s = raw.trim()
  if (s.length === 0 || s.length > 18 || !/^[0-9]+$/.test(s)) return 0
  const v = Number(s)
  return Number.isSafeInteger(v) ? v : 0
}

/** 从 trailers-only 错误响应头构造 DubboxError（非 0 grpc-status 才是错误）。 */
export function errorFrom(r: UnaryResult): DubboxError {
  const h = r.headers
  const details: Record<string, string> = {}
  for (const [k, v] of Object.entries(h)) {
    if (k.startsWith('dubbox-error-details-')) details[k.slice('dubbox-error-details-'.length)] = v
  }
  const code = h['dubbox-error-code'] || 'DUBBOX_INTERNAL' // 缺失或空串都回落到 DUBBOX_INTERNAL（spec §4.4）
  return new DubboxError({
    code,
    grpc: GRPC_NAME[r.grpcCode] ?? 'unknown',
    grpcCode: r.grpcCode,
    // spec §4.2：同一 gRPC 码 8 下按 reason 区分 —— 消息过大 413，限流/预算 429（与 Java 客户端 httpStatusFor 同口径）
    httpStatus: code === 'DUBBOX_MESSAGE_TOO_LARGE'
      ? 413
      : (GRPC_HTTP[r.grpcCode] ?? 500),
    retryable: h['dubbox-error-retryable'] === 'true',
    retryAfterMs: parseRetryAfterMs(h['dubbox-error-retry-after-ms']),
    fixHint: h['grpc-message'] || 'error',
    details,
  })
}

/**
 * 全双工 / 客户端流式调用句柄（P3-3）：send 逐条写出请求消息（加 5 字节 gRPC 帧前缀），
 * end 半关闭请求流（END_STREAM），cancel 发 RST_STREAM(CANCEL)，recv 逐条读取响应消息。
 * 单读者语义：recv 可按序 await；流正常结束返回 null，非 0 grpc-status 抛 DubboxError。
 */
export class ClientStream {
  private req: ClientHttp2Stream
  private headers: Record<string, string> = {}
  private headerReady = false
  private headerWaiters: Array<(h: Record<string, string>) => void> = []
  private buf: Buffer = Buffer.alloc(0)
  private queue: Buffer[] = []
  private msgWaiters: Array<{ resolve: (m: Buffer | null) => void; reject: (e: Error) => void }> = []
  private done = false
  private cancelled = false
  private error: DubboxError | null = null
  private grpcCode = 0

  constructor(req: ClientHttp2Stream) {
    this.req = req
    req.on('response', (h) => {
      this.headers = flatten(h)
      this.headerReady = true
      for (const w of this.headerWaiters.splice(0)) w(this.headers)
    })
    req.on('trailers', (h) => { this.headers = { ...this.headers, ...flatten(h) } })
    req.on('data', (c: Buffer) => this.onData(c))
    req.on('end', () => this.finish())
    req.on('error', (e: Error) => this.fail(e))
    req.on('close', () => this.finish())
  }

  private onData(chunk: Buffer) {
    this.buf = this.buf.length ? Buffer.concat([this.buf, chunk]) : chunk
    while (this.buf.length >= 5) {
      const n = this.buf.readUInt32BE(1)
      if (n < 0 || this.buf.length < 5 + n) break
      const msg = Buffer.from(this.buf.subarray(5, 5 + n))
      this.buf = this.buf.subarray(5 + n)
      const w = this.msgWaiters.shift()
      if (w) w.resolve(msg)
      else this.queue.push(msg)
    }
  }

  private finish() {
    if (this.done) return
    this.done = true
    this.grpcCode = grpcStatusFrom(this.headers)
    if (this.grpcCode !== 0) {
      this.error = errorFrom({
        wireStatus: Number(this.headers[':status'] ?? 0),
        headers: this.headers,
        body: Buffer.alloc(0),
        grpcCode: this.grpcCode,
      })
    }
    while (this.msgWaiters.length) {
      const w = this.msgWaiters.shift()!
      if (this.error) w.reject(this.error)
      else w.resolve(null)
    }
  }

  private fail(e: Error) {
    if (this.done) return
    this.done = true
    while (this.msgWaiters.length) this.msgWaiters.shift()!.reject(e)
  }

  /** 等待服务端响应头（流建立；含 trailers-only 错误头）。 */
  response(): Promise<Record<string, string>> {
    if (this.headerReady) return Promise.resolve(this.headers)
    return new Promise((resolve) => this.headerWaiters.push(resolve))
  }

  /** 发送一条消息（5 字节 gRPC 帧前缀：1B 压缩标志 0 + 4B 大端长度）。 */
  send(msg: Uint8Array): void {
    if (this.done || this.cancelled) throw new Error('dubbox: stream closed')
    const body = Buffer.from(msg)
    const hdr = Buffer.alloc(5)
    hdr.writeUInt32BE(body.length, 1)
    this.req.write(Buffer.concat([hdr, body]))
  }

  /** 半关闭请求流（END_STREAM）；之后仍可 recv 读取响应。 */
  end(): void {
    if (!this.done && !this.cancelled) this.req.end()
  }

  /** 取消流：发 RST_STREAM(CANCEL)，服务端触发 onCancel 释放资源。幂等。 */
  cancel(): void {
    if (this.cancelled || this.done) return
    this.cancelled = true
    this.req.close(http2.constants.NGHTTP2_CANCEL)
  }

  /** 读取下一条响应消息；流正常结束返回 null；非 0 grpc-status 抛 DubboxError。 */
  recv(): Promise<Buffer | null> {
    if (this.queue.length) return Promise.resolve(this.queue.shift()!)
    if (this.done) return this.error ? Promise.reject(this.error) : Promise.resolve(null)
    return new Promise((resolve, reject) => this.msgWaiters.push({ resolve, reject }))
  }

  /** 流结束后的 gRPC 状态码（未结束前为 0）。 */
  get statusCode(): number {
    return this.grpcCode
  }

  /** 响应/尾部头（小写键合并）。 */
  get responseHeaders(): Record<string, string> {
    return this.headers
  }
}

/** RFC 9113 §8.2.1：与 Go、Java 同口径拒绝非法头值（非 ASCII 与控制字符；非 ASCII 文本须先百分比编码）。 */
function checkHeaders(headers: Record<string, string>): void {
  for (const v of Object.values(headers)) {
    if (typeof v === 'string' && /[^\x09\x20-\x7e]/.test(v)) {
      throw new Error('invalid HTTP/2 header value (non-ASCII or control char)')
    }
  }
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
    checkHeaders(headers)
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
        const grpcCode = grpcStatusFrom(hs)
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
    checkHeaders(headers)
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
        const grpcCode = grpcStatusFrom(hs)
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

  /** 建立全双工 / 客户端流（P3-3）：返回句柄，可边 send 边 recv，cancel 发 RST_STREAM(CANCEL)。 */
  newStream(method: string, headers: Record<string, string>): ClientStream {
    checkHeaders(headers)
    const req = this.session.request({
      ':method': 'POST',
      ':path': method.startsWith('/') ? method : '/' + method,
      'content-type': 'application/dubbox+proto',
      ...headers,
    })
    return new ClientStream(req)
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
