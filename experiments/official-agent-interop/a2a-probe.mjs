// 官方 @a2a-js/sdk（A2A v1.0 SDK + v0.3 兼容层）客户端 → dubbox-agent 的 A2aServer。
// 用法：A2A_BASE=http://127.0.0.1:19448 node a2a-probe.mjs
// 关键点：客户端按 Agent Card 的 preferredTransport 选 Transport；卡片声明 JSONRPC 时走 v0.3 JSON-RPC 兼容传输。
import { ClientFactory, DefaultAgentCardResolver, JsonRpcTransportFactory } from "@a2a-js/sdk/client";

const base = process.env.A2A_BASE || "http://127.0.0.1:19448";
const out = { probe: "official-a2a-js-sdk", base, sdk: "@a2a-js/sdk 1.3.0 (A2A v1.0.0 + v0.3 compat)", checks: {}, errors: [] };
const check = (name, ok, detail) => {
  out.checks[name] = { pass: !!ok, detail };
  if (!ok) out.errors.push(`${name}: ${JSON.stringify(detail)}`);
};
const dataPart = (v) => ({ content: { $case: "data", value: v } });

try {
  const cardResolver = new DefaultAgentCardResolver({ legacyCompat: { enabled: true } });
  const rawCard = await cardResolver.resolve(base);
  const iface = rawCard.supportedInterfaces?.[0] || {};
  check("agent card discoverable via /.well-known/agent-card.json (v0.3 legacy card translated)",
    rawCard.name === "shop.v1.OrderService" && iface.protocolBinding === "JSONRPC" && iface.protocolVersion === "0.3.0"
      && (rawCard.skills || []).length === 3,
    { name: rawCard.name, protocolBinding: iface.protocolBinding, protocolVersion: iface.protocolVersion,
      skillIds: (rawCard.skills || []).map((s) => s.id) });

  // 不做任何卡片改写：完全依赖服务端声明的传输绑定，验证官方选择链。
  const factory = new ClientFactory({
    transports: [new JsonRpcTransportFactory({ legacyCompat: { enabled: true } })],
    cardResolver,
  });
  const client = await factory.createFromUrl(base);
  check("transport auto-selected from agent card (JSONRPC)", client.protocolVersion === "0.3", { protocolVersion: client.protocolVersion });

  const card = await client.getAgentCard();
  check("getAgentCard returns same card", card.name === "shop.v1.OrderService", { name: card.name });

  const send = await client.sendMessage({
    message: { messageId: "m-1", role: "ROLE_USER",
      parts: [dataPart({ skill: "shop_v1_OrderService_GetOrder", arguments: { orderId: "ord-1" } })] },
  });
  const artifact = send.artifacts?.[0]?.parts?.[0]?.content?.value || "";
  // v1.0 SDK 的 Task 不带 v0.3 的 `kind` 判别字段（proto oneof 已被翻译掉），以 id + status.state + artifact 判定。
  check("message/send GetOrder -> completed task with PAID artifact",
    typeof send.id === "string" && send.id.startsWith("task-") && send.status?.state === 3
      && artifact.includes('"status":"PAID"'),
    { id: send.id, state: send.status?.state, artifact });

  const failTask = await client.sendMessage({
    message: { messageId: "m-2", role: "ROLE_USER",
      parts: [dataPart({ skill: "shop_v1_OrderService_Fail", arguments: {} })] },
  });
  const failText = failTask.status?.message?.parts?.[0]?.content?.value || "";
  let failBody = null;
  try { failBody = JSON.parse(failText); } catch { /* 保留原文 */ }
  check("message/send Fail -> failed task carrying Dubbox error body",
    failTask.status?.state === 4 && failBody && failBody.code === "DUBBOX_BUDGET_EXHAUSTED" && failBody.http_status === 429,
    { state: failTask.status?.state, errorBody: failBody });

  const got = await client.getTask({ id: send.id });
  check("tasks/get returns completed task by id", got.id === send.id && got.status?.state === 3,
    { id: got.id, state: got.status?.state });

  // 对终态任务 tasks/cancel 应被服务端拒绝（JSON-RPC -32002），SDK 抛带 "cannot be canceled" 的错误。
  let cancelRejected = false;
  let cancelDetail = null;
  try {
    await client.cancelTask({ id: send.id });
  } catch (e) {
    cancelRejected = true;
    cancelDetail = String(e?.message || e);
  }
  check("tasks/cancel on terminal task rejected as expected", cancelRejected, { error: cancelDetail });
} catch (e) {
  out.errors.push(String(e?.stack || e));
}

console.log(JSON.stringify(out, null, 2));
process.exit(out.errors.length ? 1 : 0);
