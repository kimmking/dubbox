// 官方 @modelcontextprotocol/sdk（TypeScript）客户端 → dubbox-agent 的 McpHttpServer（Streamable HTTP）。
// 用法：MCP_URL=http://127.0.0.1:19447/mcp node mcp-probe.mjs
// 退出码 0 = 全部检查通过；输出一行 JSON 到 stdout（结果落 results/ 由 run.sh 负责）。
import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { StreamableHTTPClientTransport } from "@modelcontextprotocol/sdk/client/streamableHttp.js";

const url = new URL(process.env.MCP_URL || "http://127.0.0.1:19447/mcp");
const transport = new StreamableHTTPClientTransport(url);
const client = new Client({ name: "official-mcp-probe", version: "1.0.0" }, { capabilities: {} });

const out = { probe: "official-mcp-ts-sdk", url: url.toString(), sdk: "@modelcontextprotocol/sdk 1.32.3", checks: {}, errors: [] };
const check = (name, ok, detail) => {
  out.checks[name] = { pass: !!ok, detail };
  if (!ok) out.errors.push(`${name}: ${JSON.stringify(detail)}`);
};

try {
  await client.connect(transport);
  check("initialize + session", !!transport.sessionId, {
    sessionId: transport.sessionId || null,
    serverInfo: client.getServerVersion?.() || null,
    serverCapabilities: client.getServerCapabilities?.() || null,
  });

  const tools = await client.listTools();
  const names = tools.tools.map((t) => t.name);
  check("tools/list 3 unary tools", tools.tools.length === 3
    && names.includes("shop_v1_OrderService_GetOrder")
    && names.includes("shop_v1_OrderService_CreateOrder")
    && names.includes("shop_v1_OrderService_Fail"), { toolCount: tools.tools.length, names });

  const r1 = await client.callTool({ name: "shop_v1_OrderService_GetOrder", arguments: { orderId: "ord-1" } });
  const t1 = r1.content?.[0]?.text || "";
  check("tools/call GetOrder -> PAID", r1.isError === false && t1.includes('"orderId":"ord-1"') && t1.includes('"status":"PAID"'),
    { isError: r1.isError, text: t1 });

  const r2 = await client.callTool({ name: "shop_v1_OrderService_CreateOrder", arguments: { orderId: "ord-9" } });
  const t2 = r2.content?.[0]?.text || "";
  check("tools/call CreateOrder (write, host-generated idempotency key) -> CREATED",
    r2.isError === false && t2.includes('"status":"CREATED"'), { isError: r2.isError, text: t2 });

  const r3 = await client.callTool({ name: "shop_v1_OrderService_Fail", arguments: {} });
  const t3 = r3.content?.[0]?.text || "";
  let err3 = null;
  try { err3 = JSON.parse(t3); } catch { /* 保留原文 */ }
  check("tools/call Fail -> machine-readable Dubbox error body in isError result",
    r3.isError === true && err3 && err3.code === "DUBBOX_BUDGET_EXHAUSTED" && err3.grpc === "resource_exhausted"
      && err3.grpc_code === 8 && err3.http_status === 429 && err3.retryable === false
      && err3.retry_after_ms === 1000 && typeof err3.fix_hint === "string" && err3.fix_hint.length > 0
      && err3.details && err3.details.scope === "calls",
    { isError: r3.isError, errorBody: err3 });

  const r4 = await client.callTool({ name: "no_such_tool", arguments: {} });
  const t4 = r4.content?.[0]?.text || "";
  let err4 = null;
  try { err4 = JSON.parse(t4); } catch { /* 保留原文 */ }
  check("tools/call unknown tool -> UNKNOWN_TOOL error result",
    r4.isError === true && err4 && err4.code === "UNKNOWN_TOOL", { isError: r4.isError, errorBody: err4 });

  await client.close();
  check("session close (DELETE /mcp)", true, { closed: true });
} catch (e) {
  out.errors.push(String(e?.stack || e));
}

console.log(JSON.stringify(out, null, 2));
process.exit(out.errors.length ? 1 : 0);
