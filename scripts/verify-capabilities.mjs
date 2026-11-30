import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { readFile, writeFile } from "node:fs/promises";

// 仅连接本项目服务，使用 partner 演示组织；不保存令牌，配置在 finally 恢复。
const base = "http://127.0.0.1:8096/api";
const recordFile = new URL(
  "../.run/capability-verification.json",
  import.meta.url,
);
async function request(path, token, body, expected = 200, method) {
  const response = await fetch(base + path, {
    method: method || (body === undefined ? "GET" : "POST"),
    headers: {
      "Content-Type": "application/json",
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    signal: AbortSignal.timeout(25000),
  });
  const result = await response.json();
  assert.equal(response.status, expected, `${path}: ${JSON.stringify(result)}`);
  return result;
}
const login = async (name, org = "partner") =>
  (
    await request("/auth/login", null, {
      username: name + (org === "partner" ? "_b" : ""),
      organizationCode: org,
      password: "Travel@2026",
    })
  ).token;
const date = (days) =>
  new Intl.DateTimeFormat("sv-SE", { timeZone: "Asia/Shanghai" }).format(
    new Date(Date.now() + days * 86400000),
  );
async function until(path, token, desired) {
  for (let attempt = 0; attempt < 150; attempt++) {
    const result = await request(path, token);
    const value = result.task || result;
    if (value.status === desired) return value;
    assert.ok(
      !["FAILED", "CANCELLED", "MANUAL_REQUIRED", "COMPENSATED"].includes(
        value.status,
      ),
      JSON.stringify(value),
    );
    await new Promise((resolve) => setTimeout(resolve, 200));
  }
  throw new Error(`${path} did not reach ${desired}`);
}
async function main() {
  const employee = await login("employee"),
    admin = await login("admin");
  const overview = () => request("/capabilities", employee);
  if (process.argv.includes("--offline")) {
    const result = await request(
      "/capabilities/mcp/weather/probe",
      employee,
      {},
      503,
    );
    assert.equal(result.code, "MCP_UNAVAILABLE");
    const calls = (await overview()).calls;
    assert.ok(calls.some((call) => call.errorCode === "MCP_UNAVAILABLE"));
    assert.equal((await request("/health")).status, "UP");
    console.log(
      "PASS unavailable MCP fails explicitly, audits failure, application remains healthy",
    );
    return;
  }
  if (process.argv.includes("--verify-existing")) {
    const record = JSON.parse(await readFile(recordFile, "utf8"));
    const trip = await request(`/trips/${record.tripId}`, employee);
    assert.equal(trip.status, "COMPLETED");
    assert.equal(trip.version, record.tripVersion);
    const task = (await request(`/trips/${trip.id}/fulfillment`, employee))
      .task;
    assert.deepEqual(
      task.items.map((item) => [item.key, item.orderNo, item.status]),
      record.items,
    );
    const current = await overview();
    assert.deepEqual(current.settings, record.settings);
    for (const log of record.calls)
      assert.deepEqual(
        current.calls.find((item) => item.id === log.id),
        log,
      );
    for (const namespace of ["weather", "policy"])
      await request(`/capabilities/mcp/${namespace}/probe`, employee, {});
    console.log(
      "PASS restart persistence: settings, audit logs, flight orders and completed reimbursement",
    );
    return;
  }
  const outsider = await login("employee", "demo"),
    manager = await login("manager"),
    finance = await login("finance");
  const initial = await overview();
  assert.deepEqual(initial.skills.map((skill) => skill.id).sort(), [
    "flight",
    "hotel",
    "map",
    "rail",
  ]);
  const changed = new Set();
  async function toggle(id, enabled) {
    const setting = (await overview()).settings.find((item) => item.id === id);
    changed.add(id);
    return request(
      `/capabilities/${id}`,
      admin,
      { enabled, revision: setting.revision },
      200,
      "PUT",
    );
  }
  let policy;
  try {
    for (const setting of initial.settings)
      if (!setting.enabled) await toggle(setting.id, true);
    for (const namespace of ["weather", "policy"]) {
      const tool = await request(
        `/capabilities/mcp/${namespace}/probe`,
        employee,
        {},
      );
      assert.equal(tool.name, namespace === "weather" ? "forecast" : "search");
    }
    const loaded = await request("/skills/flight/context", employee);
    assert.equal(loaded.manifest.id, "flight");
    assert.ok(loaded.instructions.includes("经济舱"));
    let trip = await request(
      "/trips",
      employee,
      {
        origin: "杭州",
        destination: "上海",
        startDate: date(95),
        endDate: date(97),
        purpose: "第八阶段 Skill MCP 机票闭环验收",
        budgetCents: 500000,
        preferences: "",
      },
      201,
    );
    const call = (skill, tool, question, token = employee, expected = 200) =>
      request(
        `/trips/${trip.id}/skills/${skill}/call`,
        token,
        { version: trip.version, tool, ...(question ? { question } : {}) },
        expected,
      );
    const route = await call("map", "map.route");
    assert.ok(
      route.straightLineKilometers > 150 && route.straightLineKilometers < 200,
    );
    const weather = await call("map", "weather.forecast");
    assert.equal(weather.mode, "DEMO");
    assert.equal(weather.city, "上海");
    await call("map", "weather.forecast", null, outsider, 404);
    await call("map", "policy.search", null, employee, 422);
    assert.equal(
      (await request(`/trips/${trip.id}`, employee)).version,
      trip.version,
    );
    const marker = `MCPCHECK${Date.now()}`;
    const form = new FormData();
    form.append(
      "metadata",
      new Blob(
        [
          JSON.stringify({
            title: `MCP检索验收 ${marker}`,
            departmentId: null,
            effectiveFrom: date(-1),
            effectiveTo: date(365),
            revision: 0,
            rules: {},
          }),
        ],
        { type: "application/json" },
      ),
    );
    form.append(
      "file",
      new Blob([`${marker} 酒店报销需要提交本人申请对应的住宿凭证。`], {
        type: "text/plain",
      }),
      "mcp-policy.md",
    );
    const upload = await fetch(base + "/knowledge/documents", {
      method: "POST",
      headers: { Authorization: `Bearer ${admin}` },
      body: form,
      signal: AbortSignal.timeout(25000),
    });
    const detail = await upload.json();
    assert.equal(upload.status, 200, JSON.stringify(detail));
    policy = await request(
      `/knowledge/documents/${detail.document.id}/publish`,
      admin,
      { revision: detail.document.revision, version: 1 },
    );
    const answer = await call("hotel", "policy.search", marker);
    assert.equal(answer.status, "FOUND");
    assert.ok(
      answer.citations.some(
        (citation) =>
          citation.documentId === policy.id && citation.quote.includes(marker),
      ),
    );
    await request(`/knowledge/documents/${policy.id}/withdraw`, admin, {
      version: policy.revision,
    });
    const policyId = policy.id;
    policy = null;
    const withdrawn = await call("hotel", "policy.search", marker);
    assert.ok(
      !withdrawn.citations.some((citation) => citation.documentId === policyId),
    );
    const disabled = await toggle("mcp.weather", false);
    assert.equal(
      (await call("map", "weather.forecast", null, employee, 409)).code,
      "CAPABILITY_DISABLED",
    );
    await request(
      "/capabilities/mcp.weather",
      employee,
      { enabled: true, revision: disabled.revision },
      403,
      "PUT",
    );
    await request(
      "/capabilities/mcp.weather",
      admin,
      { enabled: true, revision: disabled.revision - 1 },
      409,
      "PUT",
    );
    await toggle("mcp.weather", true);
    await call("map", "weather.forecast");
    assert.ok(
      (await overview()).calls.some(
        (log) => log.errorCode === "CAPABILITY_DISABLED",
      ),
    );
    assert.ok(
      !(await request("/capabilities", outsider)).calls.some(
        (log) => log.tripId === trip.id,
      ),
    );
    console.log(
      "PASS real MCP discovery, weather, policy citations/withdrawal, scopes, disabled tools and audit",
    );
    const run = await request(
      `/trips/${trip.id}/agent-runs`,
      employee,
      {
        version: trip.version,
        requestId: randomUUID(),
        transportSkill: "flight",
      },
      201,
    );
    const ready = await until(
      `/agent-runs/${run.id}`,
      employee,
      "WAITING_USER",
    );
    assert.equal(ready.completedSteps, 5);
    assert.ok(
      ready.plans.every((plan) =>
        plan.offers
          .filter((offer) => offer.kind === "TRANSPORT")
          .every((offer) => offer.name.includes("经济舱")),
      ),
    );
    await request(`/agent-runs/${run.id}/confirm`, employee, {});
    trip = await request(`/trips/${trip.id}`, employee);
    const plan = trip.plans.find((plan) => plan.compliant);
    assert.ok(plan, "Expected a policy-compliant flight plan");
    trip = await request(`/trips/${trip.id}/select`, employee, {
      version: trip.version,
      planId: plan.id,
    });
    trip = await request(`/trips/${trip.id}/submit`, employee, {
      version: trip.version,
    });
    const waiting = await request(`/trips/${trip.id}/fulfillment`, employee, {
      version: trip.version,
      mode: "NORMAL",
    });
    assert.equal(waiting.status, "WAITING_APPROVAL");
    // 授权预订会新增申请审计版本；经理操作必须读取最新版本。
    trip = await request(`/trips/${trip.id}`, employee);
    await request(`/trips/${trip.id}/approval`, manager, {
      version: trip.version,
      approved: true,
      note: "核对机票和住宿，审批通过",
    });
    const booked = await until(
      `/trips/${trip.id}/fulfillment`,
      employee,
      "SUCCEEDED",
    );
    assert.equal(booked.items.length, 3);
    const receiptNo = `PHASE8-${randomUUID()}`;
    const receipt = new FormData();
    receipt.append("receiptNo", receiptNo);
    receipt.append(
      "file",
      new Blob(
        [await readFile(new URL("fixtures/receipt-demo.png", import.meta.url))],
        { type: "image/png" },
      ),
      "flight-receipt.png",
    );
    const uploaded = await fetch(base + `/trips/${trip.id}/attachments`, {
      method: "POST",
      headers: { Authorization: `Bearer ${employee}` },
      body: receipt,
      signal: AbortSignal.timeout(25000),
    });
    assert.equal(uploaded.status, 200);
    trip = await request(`/trips/${trip.id}`, employee);
    trip = await request(`/trips/${trip.id}/expense`, employee, {
      version: trip.version,
      items: [
        {
          category: "TRANSPORT",
          date: trip.request.startDate,
          receiptNo,
          amountCents: plan.offers.find((offer) => offer.kind === "TRANSPORT")
            .totalCents,
          description: "模拟机票去程凭证",
        },
      ],
    });
    trip = await request(`/trips/${trip.id}/expense/review`, finance, {
      version: trip.version,
      approved: true,
      note: "模拟机票凭证核验并归档",
    });
    assert.equal(trip.status, "COMPLETED");
    for (const id of changed)
      await toggle(
        id,
        initial.settings.find((setting) => setting.id === id).enabled,
      );
    changed.clear();
    const final = await overview();
    await writeFile(
      recordFile,
      JSON.stringify(
        {
          tripId: trip.id,
          tripVersion: trip.version,
          items: booked.items.map((item) => [
            item.key,
            item.orderNo,
            item.status,
          ]),
          calls: final.calls.filter((call) => call.tripId === trip.id),
          settings: final.settings,
        },
        null,
        2,
      ),
    );
    console.log(
      "PASS flight Skill -> controlled task -> human approval -> three supplier orders -> receipt -> finance completion",
    );
  } finally {
    if (policy)
      await request(`/knowledge/documents/${policy.id}/withdraw`, admin, {
        version: policy.revision,
      });
    for (const id of changed)
      await toggle(
        id,
        initial.settings.find((setting) => setting.id === id).enabled,
      );
  }
}
main().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
