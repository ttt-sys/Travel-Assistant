import test from "node:test";
import assert from "node:assert/strict";
import { createService } from "./server.mjs";
const token = "test-only-token-".repeat(3);
async function service(t, kind) {
  const server = createService(kind, token);
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  t.after(() => new Promise((resolve) => server.close(resolve)));
  return `http://127.0.0.1:${server.address().port}/mcp`;
}
async function rpc(url, method, params = {}, headers = {}) {
  const id = crypto.randomUUID();
  params._meta = {
    "io.modelcontextprotocol/protocolVersion": "2026-07-28",
    "io.modelcontextprotocol/clientInfo": {
      name: "contract-test",
      version: "1",
    },
    "io.modelcontextprotocol/clientCapabilities": {},
  };
  return fetch(url, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${token}`,
      "Content-Type": "application/json",
      Accept: "application/json, text/event-stream",
      "MCP-Protocol-Version": "2026-07-28",
      "Mcp-Method": method,
      ...(params.name ? { "Mcp-Name": params.name } : {}),
      ...headers,
    },
    body: JSON.stringify({ jsonrpc: "2.0", id, method, params }),
  });
}
test("weather: real SDK discovery and validated tool call", async (t) => {
  const url = await service(t, "weather");
  const discovery = await rpc(url, "server/discover");
  assert.equal(discovery.status, 200);
  assert.deepEqual((await discovery.json()).result.supportedVersions, [
    "2026-07-28",
  ]);
  assert.deepEqual(
    (await (await rpc(url, "tools/list")).json()).result.tools.map(
      (tool) => tool.name,
    ),
    ["forecast"],
  );
  const body = await (
    await rpc(url, "tools/call", {
      name: "forecast",
      arguments: { city: "上海", date: "2026-12-10" },
    })
  ).json();
  assert.equal(body.result.structuredContent.city, "上海");
  assert.equal(body.result.structuredContent.mode, "DEMO");
});
test("policy: request-local corpus, evidence IDs and no retained private text", async (t) => {
  const url = await service(t, "policy");
  const body = await (
    await rpc(url, "tools/call", {
      name: "search",
      arguments: {
        question: "酒店限额",
        chunks: [
          { id: "allowed", text: "酒店每晚限额300元" },
          { id: "irrelevant", text: "飞机经济舱" },
        ],
      },
    })
  ).json();
  assert.equal(body.result.structuredContent.matches[0].id, "allowed");
  const next = await (
    await rpc(url, "tools/call", {
      name: "search",
      arguments: { question: "酒店限额", chunks: [] },
    })
  ).json();
  assert.deepEqual(next.result.structuredContent.matches, []);
});
test("rejects anonymous, hostile Origin, mismatched headers and unknown tools", async (t) => {
  const url = await service(t, "weather");
  assert.equal(
    (await rpc(url, "tools/list", {}, { Authorization: "" })).status,
    401,
  );
  assert.equal(
    (await rpc(url, "tools/list", {}, { Origin: "https://evil.example" }))
      .status,
    403,
  );
  assert.equal(
    (await rpc(url, "tools/list", {}, { "Mcp-Method": "tools/call" })).status,
    400,
  );
  const unknown = await (
    await rpc(url, "tools/call", { name: "search", arguments: {} })
  ).json();
  assert.ok(unknown.error || unknown.result?.isError);
});
test("oversized request and extra identity arguments are rejected", async (t) => {
  const url = await service(t, "weather");
  assert.equal(
    (
      await rpc(url, "tools/call", {
        name: "forecast",
        arguments: { text: "x".repeat(270000) },
      })
    ).status,
    413,
  );
  const extra = await (
    await rpc(url, "tools/call", {
      name: "forecast",
      arguments: { city: "上海", date: "2026-12-10", organizationId: "other" },
    })
  ).json();
  assert.ok(extra.error || extra.result?.isError);
});
