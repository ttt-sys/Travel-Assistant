import assert from "node:assert/strict";
import { readFile, writeFile } from "node:fs/promises";
const base = "http://127.0.0.1:8096/api";
let token;
async function request(path, method = "GET", body, status = 200) {
  const response = await fetch(base + path, {
    method,
    headers: {
      "Content-Type": "application/json",
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    ...(body ? { body: JSON.stringify(body) } : {}),
    signal: AbortSignal.timeout(15000),
  });
  const result = await response.json();
  assert.equal(response.status, status, `${path}: ${JSON.stringify(result)}`);
  return result;
}
token = (
  await request("/auth/login", "POST", {
    username: "employee_b",
    password: "Travel@2026",
    organizationCode: "partner",
  })
).token;
const recordFile = new URL("../.run/memory-verification.json", import.meta.url);
if (process.argv.includes("--verify-existing")) {
  const record = JSON.parse(await readFile(recordFile, "utf8"));
  const conversation = await request(`/conversations/${record.conversationId}`);
  assert.equal(conversation.version, record.version);
  assert.deepEqual(conversation.draft, record.draft);
  assert.equal((await request("/memory")).departurePeriod, null);
  assert.ok(
    (await request("/memory/hooks")).some((row) => row.id === record.hookId),
  );
  console.log(
    "PASS: restart retained cleared memory, draft facts and hook metadata",
  );
} else {
  let preference = await request("/memory");
  preference = await request("/memory", "PUT", {
    version: preference.version,
    confirmed: true,
    departurePeriod: "MORNING",
    pricePreference: "LOWEST",
    hotelLimitCents: 30000,
  });
  let conversation = await request("/conversations", "POST", {}, 201);
  conversation = await request(
    `/conversations/${conversation.id}/messages`,
    "POST",
    {
      version: conversation.version,
      requestId: crypto.randomUUID(),
      content: "明天从杭州到上海，出差三天，参加客户项目验收，预算2000元",
    },
  );
  const dates = [conversation.draft.startDate, conversation.draft.endDate];
  conversation = await request(`/memory/apply/${conversation.id}`, "POST", {
    version: conversation.version,
  });
  assert.equal(conversation.draft.departurePeriod, "MORNING");
  for (let turn = 0; turn < 13; turn++) {
    conversation = await request(
      `/conversations/${conversation.id}/messages`,
      "POST",
      {
        version: conversation.version,
        requestId: crypto.randomUUID(),
        content:
          "保留当前已确认字段。" +
          "这是用于长对话上下文验证的普通背景。".repeat(50),
      },
    );
  }
  assert.deepEqual(
    [conversation.draft.startDate, conversation.draft.endDate],
    dates,
  );
  assert.equal(conversation.draft.budgetCents, 200000);
  assert.equal(conversation.tripId, null);
  const hooks = await request("/memory/hooks");
  const compressed = hooks.find(
    (row) => row.resourceId === conversation.id && row.omittedTurns > 0,
  );
  assert.ok(compressed);
  assert.ok(compressed.contextChars <= 6000);
  assert.equal(compressed.promptTokens, 0);
  await request("/memory", "PUT", {
    version: preference.version,
    confirmed: true,
    departurePeriod: null,
    pricePreference: null,
    hotelLimitCents: null,
  });
  await request(
    `/memory/apply/${conversation.id}`,
    "POST",
    { version: conversation.version },
    409,
  );
  await writeFile(
    recordFile,
    JSON.stringify(
      {
        conversationId: conversation.id,
        version: conversation.version,
        draft: conversation.draft,
        hookId: compressed.id,
      },
      null,
      2,
    ),
  );
  console.log(
    "PASS: explicit memory -> apply -> 13 long turns -> bounded context and unchanged dates/budget -> clear -> reuse rejected",
  );
}
