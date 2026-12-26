/**
 * 预算令牌（spec 0.8 §5）TypeScript SDK 侧实现（主题 19 对等补齐）：
 *   v1;id=…;calls=…;bytes=…;cost=…;depth=…;exp=<unix秒>;kid=<key-id>;sig=<64hex>
 * sig = HMAC-SHA256(密钥[kid], sig= 之前的整个 ASCII 串) 小写 hex。
 * 数据面只验签不签发；与 Java `Budget` / Go `ParseBudget` / Rust `budget::parse` 同口径
 * （逐字节通过 `spec/conformance/golden/budget-vectors.json`）。
 */
import { createHmac } from 'node:crypto'
import { DubboxError } from './index.ts'

export const BUDGET_EXP_SKEW_SECONDS = 30

export interface Budget {
  id: string
  calls: number
  bytes: number
  cost: number
  depth: number
  exp: number
  kid: string
  sig: string
}

export function budgetCanonical(
  id: string, calls: number, bytes: number, cost: number,
  depth: number, exp: number, kid: string,
): string {
  return `v1;id=${id};calls=${calls};bytes=${bytes};cost=${cost};depth=${depth};exp=${exp};kid=${kid}`
}

export function budgetSign(payload: string, key: Uint8Array): string {
  return createHmac('sha256', key).update(payload, 'ascii').digest('hex')
}

function invalid(cause: string, tokenId?: string): DubboxError {
  const details: Record<string, string> = { cause }
  if (tokenId) details.token_id = tokenId
  return new DubboxError({
    code: 'DUBBOX_BUDGET_INVALID',
    grpc: 'invalid_argument',
    grpcCode: 3,
    httpStatus: 400,
    retryable: false,
    retryAfterMs: 0,
    fixHint: 'Request a fresh dubbox-budget token from the control plane; do not edit or reuse expired tokens.',
    details,
  })
}

function tokenIdOf(token: string): string | undefined {
  for (const p of token.split(';')) {
    if (p.startsWith('id=') && p.length > 3) return p.slice(3, 3 + 128)
  }
  return undefined
}

function digits(s: string): number | null {
  if (s.length === 0 || s.length > 18 || !/^[0-9]+$/.test(s)) return null
  const n = Number(s)
  return Number.isSafeInteger(n) ? n : null
}

/** 数据面验签（spec §5 规则 2）；失败抛 DubboxError(DUBBOX_BUDGET_INVALID, details.cause)。 */
export function parseBudget(
  token: string, keys: Record<string, Uint8Array>, nowEpochSec: number,
): Budget {
  const best = tokenIdOf(token)
  if (token.length === 0) throw invalid('malformed')
  const parts = token.split(';')
  if (parts.length !== 9 || parts[0] !== 'v1') throw invalid('malformed', best)
  const names = ['id', 'calls', 'bytes', 'cost', 'depth', 'exp', 'kid', 'sig']
  const v: string[] = []
  for (let i = 0; i < 8; i++) {
    const part = parts[i + 1]
    const eq = part.indexOf('=')
    if (eq <= 0 || part.slice(0, eq) !== names[i]) throw invalid('malformed', best)
    v.push(part.slice(eq + 1))
  }
  const [id, callsS, bytesS, costS, depthS, expS, kid, sig] = v
  if (id.length === 0 || id.length > 128) throw invalid('malformed')
  if (!/^[A-Za-z0-9._-]{1,32}$/.test(kid)) throw invalid('malformed', id)
  if (!/^[0-9a-f]{64}$/.test(sig)) throw invalid('malformed', id)
  const calls = digits(callsS), bytes = digits(bytesS), cost = digits(costS)
  const depth = digits(depthS), exp = digits(expS)
  if (calls === null || bytes === null || cost === null || depth === null || exp === null) {
    throw invalid('malformed', id)
  }
  const key = keys[kid]
  if (key === undefined) throw invalid('unknown_kid', id)
  const payload = token.slice(0, token.length - 5 - 64)
  const want = budgetSign(payload, key)
  if (want !== sig) throw invalid('bad_signature', id)
  if (nowEpochSec > exp + BUDGET_EXP_SKEW_SECONDS) throw invalid('expired', id)
  return { id, calls, bytes, cost, depth: depth, exp, kid, sig }
}
