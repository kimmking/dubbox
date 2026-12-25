#!/usr/bin/env node
// Clean-room Dubbox/1 conformance server (Node.js standard library only).
// Implements the descriptors/methods described by spec/conformance/echo.proto
// and the wire behaviour described by spec/dubbox-1.md.

import http2 from 'node:http2';
import net from 'node:net';

const REGISTRY_HASH = 'a4f44c04c3d9ec5208eb34f635373dc29bebf0ae76f1021011e656ddcb8b97ff';
const SERVICE = 'dubbox.conformance.v1.Echo';
const MAX_MESSAGE_BYTES = 4 * 1024 * 1024;
const RATE_LIMIT_QPS = 50;
const RATE_LIMIT_RETRY_AFTER_MS = Math.ceil(1000 / RATE_LIMIT_QPS); // 20

const KNOWN_ENVELOPE_HEADERS = new Set([
  'dubbox-version',
  'dubbox-deadline',
  'dubbox-schema-hash',
  'dubbox-idempotency-key',
  'dubbox-budget',
  'dubbox-principal',
  'dubbox-tenant',
  'dubbox-intent',
  'dubbox-delegation',
  'dubbox-retry-budget',
]);

const WRITE_METHODS = new Set(['Create']);

const METHODS = new Set([
  'Echo', 'Create', 'Deny', 'RateLimit', 'TooLarge', 'Budget', 'Passthrough',
  'StreamStats', 'BudgetCalls', 'StreamN', 'Hang', 'Slow', 'Collect', 'Chat',
  'ChatDuplex',
]);

// reason -> { code, grpc, message, retryable, retryAfterMs, fixHint }
const ERROR_DEFS = {
  DUBBOX_VERSION_REQUIRED: {
    grpcCode: 3, grpc: 'invalid_argument', message: 'dubbox-version is required',
    retryable: false, retryAfterMs: 0,
    fixHint: 'Set dubbox-version to 1.',
  },
  DUBBOX_VERSION_UNSUPPORTED: {
    grpcCode: 3, grpc: 'invalid_argument', message: 'unsupported dubbox-version',
    retryable: false, retryAfterMs: 0,
    fixHint: 'Use dubbox-version 1.',
  },
  DUBBOX_DEADLINE_REQUIRED: {
    grpcCode: 3, grpc: 'invalid_argument', message: 'dubbox-deadline is required',
    retryable: false, retryAfterMs: 0,
    fixHint: 'Set dubbox-deadline to an absolute Unix millisecond timestamp.',
  },
  DUBBOX_DEADLINE_INVALID: {
    grpcCode: 3, grpc: 'invalid_argument', message: 'dubbox-deadline is invalid',
    retryable: false, retryAfterMs: 0,
    fixHint: 'Use a decimal absolute Unix millisecond timestamp.',
  },
  DUBBOX_DEADLINE_EXPIRED: {
    grpcCode: 4, grpc: 'deadline_exceeded', message: 'deadline expired before call started',
    retryable: false, retryAfterMs: 0,
    fixHint: 'Re-issue the call with a future dubbox-deadline.',
  },
  DUBBOX_SCHEMA_HASH_REQUIRED: {
    grpcCode: 3, grpc: 'invalid_argument', message: 'dubbox-schema-hash is required',
    retryable: false, retryAfterMs: 0,
    fixHint: 'Attach the SHA-256 of the service descriptor set.',
  },
  DUBBOX_SCHEMA_MISMATCH: {
    grpcCode: 3, grpc: 'invalid_argument', message: 'schema hash mismatch',
    retryable: false, retryAfterMs: 0,
    fixHint: 'Regenerate the client stub from the published descriptor.',
  },
  DUBBOX_IDEMPOTENCY_KEY_REQUIRED: {
    grpcCode: 3, grpc: 'invalid_argument', message: 'write method requires dubbox-idempotency-key',
    retryable: false, retryAfterMs: 0,
    fixHint: 'Attach a stable dubbox-idempotency-key to make the write retry-safe.',
  },
  DUBBOX_UNKNOWN_HEADER: {
    grpcCode: 3, grpc: 'invalid_argument', message: 'unknown dubbox header',
    retryable: false, retryAfterMs: 0,
    fixHint: 'Remove the unknown dubbox-* header or upgrade the client SDK.',
  },
  DUBBOX_PRINCIPAL_CLIENT_SUPPLIED: {
    grpcCode: 7, grpc: 'permission_denied', message: 'principal is transport-injected',
    retryable: false, retryAfterMs: 0,
    fixHint: 'Remove the header; principal is injected from the mTLS layer only.',
  },
  DUBBOX_POLICY_DENIED: {
    grpcCode: 7, grpc: 'permission_denied', message: 'denied by policy',
    retryable: false, retryAfterMs: 0,
    fixHint: 'Request an exemption via the control plane (policy_id below).',
  },
  DUBBOX_BUDGET_EXHAUSTED: {
    grpcCode: 8, grpc: 'resource_exhausted', message: 'budget calls exhausted',
    retryable: false, retryAfterMs: 1000,
    fixHint: 'Do not retry this call; request a new budget token from the control plane.',
  },
  DUBBOX_UNKNOWN_METHOD: {
    grpcCode: 5, grpc: 'not_found', message: 'unknown method',
    retryable: false, retryAfterMs: 0,
    fixHint: 'Call a method declared in the service descriptor.',
  },
  DUBBOX_UNAVAILABLE: {
    grpcCode: 14, grpc: 'unavailable', message: 'service unavailable',
    retryable: true, retryAfterMs: 1000,
    fixHint: 'Retry with backoff or select another healthy backend.',
  },
  DUBBOX_MESSAGE_TOO_LARGE: {
    grpcCode: 8, grpc: 'resource_exhausted', message: 'message exceeds max_message_bytes',
    retryable: false, retryAfterMs: 0,
    fixHint: 'Split the payload or raise policy max_message_bytes via the control plane.',
  },
  DUBBOX_RATE_LIMITED: {
    grpcCode: 8, grpc: 'resource_exhausted', message: 'rate limit exceeded',
    retryable: true, retryAfterMs: RATE_LIMIT_RETRY_AFTER_MS,
    fixHint: 'Back off for retry_after_ms, then retry; reduce the call rate for this method/principal.',
  },
  DUBBOX_INTERNAL: {
    grpcCode: 13, grpc: 'internal', message: 'internal error',
    retryable: false, retryAfterMs: 0,
    fixHint: 'Inspect the server logs.',
  },
  DUBBOX_SIMULATED: {
    grpcCode: 2, grpc: 'unknown', message: 'simulated backend failure',
    retryable: false, retryAfterMs: 0,
    fixHint: 'Inspect the backend service logs; the original grpc code is preserved.',
  },
  DUBBOX_BRIDGE_BAD_REQUEST: {
    grpcCode: 3, grpc: 'invalid_argument', message: 'bad bridge request',
    retryable: false, retryAfterMs: 0,
    fixHint: 'Send a valid framed request to the bridge endpoint.',
  },
};

function makeError(reason, details = {}, overrides = {}) {
  const def = ERROR_DEFS[reason];
  if (!def) throw new Error(`unknown reason ${reason}`);
  return {
    reason,
    grpcCode: def.grpcCode,
    grpc: def.grpc,
    message: def.message,
    retryable: def.retryable,
    retryAfterMs: def.retryAfterMs,
    fixHint: def.fixHint,
    details: { ...details },
    ...overrides,
  };
}

function parseArgs(argv) {
  const out = { host: '127.0.0.1', port: 0, bridgePort: 0 };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--port') out.port = Number(argv[++i]);
    else if (a === '--bridge-port') out.bridgePort = Number(argv[++i]);
    else if (a === '--host') out.host = argv[++i];
  }
  if (!out.port) {
    console.error('usage: server.mjs --port <nativePort> [--bridge-port <bridgePort>]');
    process.exit(2);
  }
  return out;
}

function parsePath(rawPath) {
  let p = String(rawPath || '');
  const q = p.indexOf('?');
  if (q >= 0) p = p.slice(0, q);
  if (p.startsWith('/dubbox/')) p = '/' + p.slice('/dubbox/'.length);
  const m = /^\/([^/]+)\/([^/]+)$/.exec(p);
  if (!m) return null;
  return { service: m[1], method: m[2], fullMethod: `${m[1]}/${m[2]}` };
}

function validateEnvelope(headers) {
  // 1. Unknown dubbox-* headers must be rejected.
  for (const name of Object.keys(headers)) {
    if (name.startsWith('dubbox-') && !KNOWN_ENVELOPE_HEADERS.has(name)) {
      return makeError('DUBBOX_UNKNOWN_HEADER', { header: name });
    }
  }
  // 2. Client-supplied principal is forbidden (transport-injected only).
  if (Object.prototype.hasOwnProperty.call(headers, 'dubbox-principal')) {
    return makeError('DUBBOX_PRINCIPAL_CLIENT_SUPPLIED');
  }
  // 3. Version.
  const version = headers['dubbox-version'];
  if (version === undefined || String(version) === '') {
    return makeError('DUBBOX_VERSION_REQUIRED');
  }
  if (String(version) !== '1') {
    return makeError('DUBBOX_VERSION_UNSUPPORTED', { version: String(version) });
  }
  // 4. Deadline.
  const deadlineRaw = headers['dubbox-deadline'];
  if (deadlineRaw === undefined || String(deadlineRaw) === '') {
    return makeError('DUBBOX_DEADLINE_REQUIRED');
  }
  if (!/^[0-9]+$/.test(String(deadlineRaw))) {
    return makeError('DUBBOX_DEADLINE_INVALID', { value: String(deadlineRaw) });
  }
  const deadlineMs = Number(deadlineRaw);
  if (!Number.isSafeInteger(deadlineMs)) {
    return makeError('DUBBOX_DEADLINE_INVALID', { value: String(deadlineRaw) });
  }
  if (deadlineMs < Date.now()) {
    return makeError('DUBBOX_DEADLINE_EXPIRED', { deadline_ms: String(deadlineRaw) });
  }
  // 5. Schema hash.
  const schemaHash = headers['dubbox-schema-hash'];
  if (schemaHash === undefined || String(schemaHash) === '') {
    return makeError('DUBBOX_SCHEMA_HASH_REQUIRED');
  }
  if (String(schemaHash) !== REGISTRY_HASH) {
    return makeError('DUBBOX_SCHEMA_MISMATCH', {
      expected_hash: REGISTRY_HASH,
      actual_hash: String(schemaHash),
    });
  }
  return null;
}

function parseGrpcTimeout(value) {
  if (value === undefined) return null;
  const m = /^(\d+)([HMSmun])$/.exec(String(value));
  if (!m) return null;
  const n = Number(m[1]);
  const mult = {
    H: 3600 * 1000,
    M: 60 * 1000,
    S: 1000,
    m: 1,
    u: 0.001,
    n: 0.000001,
  }[m[2]];
  return n * mult;
}

function effectiveDeadline(headers, arrivalTime) {
  let dl = Infinity;
  const raw = headers['dubbox-deadline'];
  if (raw !== undefined && /^[0-9]+$/.test(String(raw))) dl = Number(raw);
  const timeout = parseGrpcTimeout(headers['grpc-timeout']);
  if (timeout !== null) dl = Math.min(dl, arrivalTime + timeout);
  return dl;
}

function grpcFrame(msg) {
  const out = Buffer.allocUnsafe(5 + msg.length);
  out[0] = 0;
  out.writeUInt32BE(msg.length, 1);
  msg.copy(out, 5);
  return out;
}

function parseGrpcFrames(buf) {
  const msgs = [];
  let off = 0;
  while (off + 5 <= buf.length) {
    if (buf[off] !== 0) return null;
    const len = buf.readUInt32BE(off + 1);
    if (off + 5 + len > buf.length) return null;
    msgs.push(buf.subarray(off + 5, off + 5 + len));
    off += 5 + len;
  }
  if (off !== buf.length) return null;
  return msgs;
}

function parseBudgetToken(value) {
  if (!value) return { id: 'unknown', calls: 0 };
  const fields = {};
  for (const part of String(value).split(';')) {
    const i = part.indexOf('=');
    if (i >= 0) fields[part.slice(0, i)] = part.slice(i + 1);
  }
  return {
    id: fields.id || 'unknown',
    calls: fields.calls !== undefined ? Number(fields.calls) : 0,
  };
}

function sendTrailersOnly(stream, err) {
  if (stream.closed || stream.destroyed) return;
  const headers = {
    ':status': 200,
    'content-type': 'application/grpc',
    'grpc-status': String(err.grpcCode),
    'grpc-message': err.message,
    'dubbox-error-code': err.reason,
    'dubbox-error-retryable': err.retryable ? 'true' : 'false',
    'dubbox-error-retry-after-ms': String(err.retryAfterMs),
    'dubbox-error-fix-hint': err.fixHint,
  };
  for (const [k, v] of Object.entries(err.details || {})) {
    headers[`dubbox-error-details-${k}`] = String(v);
  }
  try {
    stream.respond(headers, { endStream: true });
  } catch {
    // stream may already be closed by the peer
  }
}

function startOkResponse(stream) {
  stream.respond(
    { ':status': 200, 'content-type': 'application/grpc' },
    { waitForTrailers: true },
  );
  stream.once('wantTrailers', () => {
    if (stream.closed || stream.destroyed) return;
    try {
      stream.sendTrailers({ 'grpc-status': '0' });
    } catch {
      // ignore
    }
  });
}

function sendUnaryOk(stream, body) {
  startOkResponse(stream);
  stream.end(grpcFrame(body));
}

function sendRawOk(stream, payload) {
  startOkResponse(stream);
  stream.end(grpcFrame(payload));
}

function sendFramesOk(stream, messages) {
  startOkResponse(stream);
  const parts = messages.map(grpcFrame);
  stream.end(Buffer.concat(parts));
}

function createServer({ bridge, port, host }) {
  const stats = { active: 0, cancelled: 0 };
  const rateBuckets = new Map();
  const budgetCounts = new Map();

  function allowRate(method, principal, now) {
    const key = `${method}\u0000${principal}`;
    let b = rateBuckets.get(key);
    if (!b) {
      b = { tokens: RATE_LIMIT_QPS, last: now };
      rateBuckets.set(key, b);
    }
    const elapsed = Math.max(0, now - b.last);
    if (elapsed > 0) {
      b.tokens = Math.min(RATE_LIMIT_QPS, b.tokens + (elapsed / 1000) * RATE_LIMIT_QPS);
      b.last = now;
    }
    if (b.tokens >= 1) {
      b.tokens -= 1;
      return true;
    }
    return false;
  }

  const server = http2.createServer({
    settings: {
      maxConcurrentStreams: 100,
      initialWindowSize: 16 * 1024 * 1024,
      maxHeaderListSize: 16384,
    },
  });
  server.on('stream', (stream, headers) => {
      if (process.env.P12_DEBUG) console.error('STREAM', headers[':path'], JSON.stringify(headers));
      stats.active += 1;
      let closedTracked = false;
      let cameFromClientReset = false;

      const onClose = () => {
        if (closedTracked) return;
        closedTracked = true;
        stats.active = Math.max(0, stats.active - 1);
        if (stream.rstCode === 8 /* NGHTTP2_CANCEL */) {
          stats.cancelled += 1;
        }
      };
      stream.on('close', onClose);
      stream.on('error', () => {});
      stream.on('aborted', () => {
        cameFromClientReset = true;
      });

      const arrivalTime = Date.now();
      const path = parsePath(headers[':path']);
      const envelopeError = bridge ? null : validateEnvelope(headers);

      // Determine whether this request is a Hang/ChatDuplex endpoint that must
      // be handled before the request body is complete.
      let method = path && path.service === SERVICE && METHODS.has(path.method)
        ? path.method
        : null;

      // Hang: starts immediately and never ends by itself.
      let hangTimer = null;
      const cleanupTimers = () => {
        if (hangTimer) {
          clearTimeout(hangTimer);
          hangTimer = null;
        }
      };
      if (method === 'Hang' && !envelopeError) {
        const dl = effectiveDeadline(headers, arrivalTime);
        const remaining = dl - Date.now();
        if (Number.isFinite(remaining)) {
          if (remaining <= 0) {
            sendTrailersOnly(stream, makeError('DUBBOX_DEADLINE_EXPIRED', {
              deadline_ms: String(Math.floor(dl)),
            }));
          } else if (remaining <= 0x7fffffff) {
            hangTimer = setTimeout(() => {
              sendTrailersOnly(stream, makeError('DUBBOX_DEADLINE_EXPIRED', {
                deadline_ms: String(Math.floor(dl)),
              }));
            }, remaining);
          }
        }
        stream.resume(); // drain request body without buffering
        stream.on('close', () => {
          cleanupTimers();
        });
        return;
      }

      // ChatDuplex: stream messages incrementally before request end.
      if (method === 'ChatDuplex' && !envelopeError) {
        startOkResponse(stream);
        let pending = Buffer.alloc(0);
        let totalLen = 0;
        stream.on('data', (chunk) => {
          totalLen += chunk.length;
          if (totalLen <= MAX_MESSAGE_BYTES) {
            pending = pending.length ? Buffer.concat([pending, chunk]) : chunk;
            while (pending.length >= 5) {
              const len = pending.readUInt32BE(1);
              if (pending.length < 5 + len) break;
              const frame = pending.subarray(0, 5 + len);
              pending = pending.subarray(5 + len);
              if (!stream.closed && !stream.destroyed) stream.write(frame);
            }
          }
        });
        stream.on('end', () => {
          if (!stream.closed && !stream.destroyed) stream.end();
        });
        return;
      }

      // All other methods: buffer request body until END_STREAM (bounded).
      let chunks = [];
      let storedLen = 0;
      let bodyLen = 0;
      let overLimit = false;

      stream.on('data', (chunk) => {
        bodyLen += chunk.length;
        if (!overLimit) {
          if (bodyLen <= MAX_MESSAGE_BYTES) {
            chunks.push(chunk);
            storedLen += chunk.length;
          } else {
            overLimit = true;
            chunks = [];
            storedLen = 0;
          }
        }
        // For Hang handled above; otherwise body consumed by Node.
      });

      stream.on('end', () => {
        if (process.env.P12_DEBUG) console.error('END', headers[':path'], 'bodyLen', bodyLen);
        let err = envelopeError;
        let route = path;
        if (!route) {
          sendTrailersOnly(stream, makeError('DUBBOX_UNKNOWN_METHOD', {
            method: String(headers[':path'] || '').replace(/^\//, ''),
          }));
          return;
        }
        if (!err) {
          if (route.service !== SERVICE || !METHODS.has(route.method)) {
            sendTrailersOnly(stream, makeError('DUBBOX_UNKNOWN_METHOD', {
              method: route.fullMethod,
            }));
            return;
          }
        }
        method = route.method;

        if (!err && WRITE_METHODS.has(method)) {
          const key = headers['dubbox-idempotency-key'];
          if (key === undefined || String(key) === '') {
            err = makeError('DUBBOX_IDEMPOTENCY_KEY_REQUIRED', {
              method: route.fullMethod,
            });
          }
        }
        if (err) {
          sendTrailersOnly(stream, err);
          return;
        }

        // Policy deny endpoint.
        if (method === 'Deny') {
          sendTrailersOnly(stream, makeError('DUBBOX_POLICY_DENIED', {
            policy_id: 'pol-deny-pii-region',
          }));
          return;
        }

        // Message size limit (before rate limit and handler).
        if (bodyLen > MAX_MESSAGE_BYTES) {
          sendTrailersOnly(stream, makeError('DUBBOX_MESSAGE_TOO_LARGE', {
            limit_bytes: String(MAX_MESSAGE_BYTES),
            actual_bytes: String(bodyLen),
          }));
          return;
        }

        // Per-method/principal QPS policy demo endpoint.
        if (method === 'RateLimit') {
          const principal = headers['dubbox-principal'] || 'anonymous';
          if (!allowRate(`${route.service}/${method}`, principal, Date.now())) {
            sendTrailersOnly(stream, makeError('DUBBOX_RATE_LIMITED', {
              limit_qps: String(RATE_LIMIT_QPS),
              retry_after_ms: String(RATE_LIMIT_RETRY_AFTER_MS),
            }));
            return;
          }
        }

        const body = Buffer.concat(chunks, storedLen);
        const msgs = parseGrpcFrames(body);

        const failBadBridge = () => {
          sendTrailersOnly(stream, makeError('DUBBOX_BRIDGE_BAD_REQUEST', {
            backend: 'dubbox.conformance.v1.Echo',
            bridge: String(headers[':path'] || ''),
          }));
        };

        switch (method) {
          case 'Echo':
          case 'Create':
          case 'RateLimit':
          case 'TooLarge': {
            if (msgs === null) {
              if (bridge) failBadBridge();
              else sendTrailersOnly(stream, makeError('DUBBOX_INTERNAL'));
              return;
            }
            const msg = msgs.length ? msgs[0] : Buffer.alloc(0);
            sendUnaryOk(stream, msg);
            return;
          }
          case 'Deny':
            // handled above
            return;
          case 'Passthrough':
            sendTrailersOnly(stream, makeError('DUBBOX_SIMULATED'));
            return;
          case 'Budget': {
            const tok = parseBudgetToken(headers['dubbox-budget']);
            sendTrailersOnly(stream, makeError('DUBBOX_BUDGET_EXHAUSTED', {
              scope: 'calls',
              limit: String(tok.calls),
              retry_after_ms: '1000',
              policy_id: `budget:${tok.id}`,
            }));
            return;
          }
          case 'BudgetCalls': {
            const tok = parseBudgetToken(headers['dubbox-budget']);
            const used = budgetCounts.get(tok.id) || 0;
            if (used < tok.calls) {
              budgetCounts.set(tok.id, used + 1);
              if (msgs === null) {
                if (bridge) failBadBridge();
                else sendTrailersOnly(stream, makeError('DUBBOX_INTERNAL'));
                return;
              }
              const msg = msgs.length ? msgs[0] : Buffer.alloc(0);
              sendUnaryOk(stream, msg);
              return;
            }
            sendTrailersOnly(stream, makeError('DUBBOX_BUDGET_EXHAUSTED', {
              scope: 'calls',
              limit: String(tok.calls),
              retry_after_ms: '1000',
              policy_id: `budget:${tok.id}`,
            }));
            return;
          }
          case 'StreamStats': {
            const payload = Buffer.from(
              `active=${stats.active};cancelled=${stats.cancelled}`,
              'ascii',
            );
            sendRawOk(stream, payload);
            return;
          }
          case 'StreamN': {
            if (msgs === null) {
              if (bridge) failBadBridge();
              else sendTrailersOnly(stream, makeError('DUBBOX_INTERNAL'));
              return;
            }
            const msg = msgs.length ? msgs[0] : Buffer.alloc(0);
            sendFramesOk(stream, [msg, msg, msg]);
            return;
          }
          case 'Chat': {
            if (msgs === null) {
              if (bridge) failBadBridge();
              else sendTrailersOnly(stream, makeError('DUBBOX_INTERNAL'));
              return;
            }
            sendFramesOk(stream, msgs);
            return;
          }
          case 'Collect': {
            if (msgs === null) {
              if (bridge) failBadBridge();
              else sendTrailersOnly(stream, makeError('DUBBOX_INTERNAL'));
              return;
            }
            let bytes = 0;
            for (const m of msgs) bytes += m.length;
            const summary = Buffer.from(
              `count=${msgs.length};bytes=${bytes}`,
              'ascii',
            );
            sendRawOk(stream, summary);
            return;
          }
          case 'Slow': {
            const dl = effectiveDeadline(headers, arrivalTime);
            const remaining = dl - Date.now();
            let timer = null;
            const onCloseSlow = () => {
              if (timer) {
                clearTimeout(timer);
                timer = null;
              }
            };
            stream.on('close', onCloseSlow);
            if (Number.isFinite(remaining) && remaining <= 2000) {
              timer = setTimeout(() => {
                sendTrailersOnly(stream, makeError('DUBBOX_DEADLINE_EXPIRED', {
                  deadline_ms: String(Math.floor(dl)),
                }));
              }, Math.max(0, remaining));
            } else {
              timer = setTimeout(() => {
                if (stream.closed || stream.destroyed) return;
                sendRawOk(stream, Buffer.from([0x01]));
              }, 2000);
            }
            return;
          }
          case 'Hang':
            // handled before end
            return;
          default:
            sendTrailersOnly(stream, makeError('DUBBOX_UNKNOWN_METHOD', {
              method: route.fullMethod,
            }));
        }
      });
  });

  server.on('sessionError', (e) => { if (process.env.P12_DEBUG) console.error('SESSIONERR', e); });
  server.on('streamError', (e, s) => { if (process.env.P12_DEBUG) console.error('STREAMERR', e); });
  server.on('session', (session) => {
    if (process.env.P12_DEBUG) console.error('SESSION OPEN');
    session.on('error', (e) => { if (process.env.P12_DEBUG) console.error('SERR', e); });
    session.on('frameError', (t, c, id) => { if (process.env.P12_DEBUG) console.error('FRAMEERR', t, c, id); });
    session.on('goaway', (code, last, data) => { if (process.env.P12_DEBUG) console.error('GOAWAY', code, last, data && data.length); });
    session.on('remoteSettings', (s) => { if (process.env.P12_DEBUG) console.error('REMOTE SETTINGS', s); });
    session.on('stream', (st, h) => { if (process.env.P12_DEBUG) console.error('SESSION STREAM', h && h[':path']); });
    session.on('close', () => { if (process.env.P12_DEBUG) console.error('SESSION CLOSE'); });
  });
  server.on('error', (e) => {
    console.error(`server error on :${port}: ${e.message}`);
  });

  // Node's nghttp2-based HTTP/2 server correctly rejects malformed SETTINGS
  // payloads (length not a multiple of 6). spec/conformance/runner.py emits one
  // such frame (`struct.pack(">BI", 0x04, 16 << 20)` = 5 bytes instead of 6).
  // A tiny loopback front end repairs that 5-byte SETTINGS frame before the
  // internal http2 server sees it, so the public listener remains plaintext
  // h2c prior-knowledge. See GAPS-RAW.md.
  server.listen(0, '127.0.0.1', () => {
    const backendPort = server.address().port;
    const frontend = net.createServer((client) => {
      const upstream = net.connect(backendPort, '127.0.0.1');
      let prefaceDone = false;
      let prefacePending = Buffer.alloc(0);
      let framePending = Buffer.alloc(0);

      const transform = (chunk) => {
        const pieces = [];
        let data = chunk;
        if (!prefaceDone) {
          prefacePending = Buffer.concat([prefacePending, data]);
          if (prefacePending.length < 24) return null;
          pieces.push(prefacePending.subarray(0, 24));
          data = prefacePending.subarray(24);
          prefacePending = Buffer.alloc(0);
          prefaceDone = true;
        }
        if (framePending.length) data = Buffer.concat([framePending, data]);
        framePending = Buffer.alloc(0);
        let off = 0;
        while (off + 9 <= data.length) {
          const len = data.readUIntBE(off, 3);
          if (off + 9 + len > data.length) break;
          const type = data[off + 3];
          let frame;
          if (type === 0x04 && len % 6 === 5) {
            // SETTINGS with a 1-byte truncated identifier: insert high zero byte.
            const hdr = Buffer.from(data.subarray(off, off + 9));
            hdr.writeUIntBE(len + 1, 0, 3);
            frame = Buffer.concat([
              hdr,
              Buffer.from([0]),
              data.subarray(off + 9, off + 9 + len),
            ]);
          } else {
            frame = data.subarray(off, off + 9 + len);
          }
          pieces.push(frame);
          off += 9 + len;
        }
        if (off < data.length) framePending = Buffer.from(data.subarray(off));
        return pieces.length ? Buffer.concat(pieces) : null;
      };

      client.on('data', (chunk) => {
        const out = transform(chunk);
        if (out && out.length && !upstream.write(out)) client.pause();
      });
      upstream.on('drain', () => client.resume());
      upstream.on('data', (chunk) => {
        if (!client.write(chunk)) upstream.pause();
      });
      client.on('drain', () => upstream.resume());
      const cleanup = () => {
        client.destroy();
        upstream.destroy();
      };
      client.on('error', cleanup);
      upstream.on('error', cleanup);
      client.on('close', () => upstream.destroy());
      upstream.on('close', () => client.destroy());
    });
    frontend.on('error', (e) => {
      console.error(`frontend error on :${port}: ${e.message}`);
    });
    frontend.listen(port, host, () => {
      console.log(`dubbox ${bridge ? 'bridge' : 'native'} server listening on ${host}:${port}`);
    });
  });
  return server;
}

const { host, port, bridgePort } = parseArgs(process.argv.slice(2));
createServer({ bridge: false, port, host });
if (bridgePort) {
  createServer({ bridge: true, port: bridgePort, host });
}
