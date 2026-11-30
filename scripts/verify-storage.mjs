import assert from "node:assert/strict";
import { createHash, randomUUID } from "node:crypto";
import { readFile, writeFile } from "node:fs/promises";

// 本机演示数据验收；只在.run保存资源标识和摘要，不保存令牌或对象原文。
const base = "http://127.0.0.1:8096/api";
const recordFile = new URL(
  "../.run/storage-verification.json",
  import.meta.url,
);
async function request(path, token, body, expected = 200) {
  const response = await fetch(base + path, {
    method: body === undefined ? "GET" : "POST",
    headers: {
      "Content-Type": "application/json",
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    signal: AbortSignal.timeout(20000),
  });
  const result = await response.json();
  assert.equal(
    response.status,
    expected,
    `${path}: ${result.code ?? response.status}`,
  );
  return result;
}
async function login(username, organizationCode) {
  return (
    await request("/auth/login", null, {
      username,
      organizationCode,
      password: "Travel@2026",
    })
  ).token;
}
function hash(result) {
  return createHash("sha256").update(JSON.stringify(result)).digest("hex");
}
const token = await login("employee_b", "partner");
if (process.argv.includes("--verify-unavailable")) {
  const record = JSON.parse(await readFile(recordFile, "utf8"));
  const result = await request(
    `/agent-runs/${record.runId}/results/calculate_budget`,
    token,
    undefined,
    503,
  );
  assert.equal(result.code, "TOOL_RESULT_STORAGE");
  const run = await request(`/agent-runs/${record.runId}`, token);
  assert.equal(run.status, "WAITING_USER");
  assert.deepEqual(run.steps, record.steps);
  console.log(
    "PASS: unavailable object storage returns 503 without changing completed checkpoints",
  );
} else if (process.argv.includes("--verify-existing")) {
  const record = JSON.parse(await readFile(recordFile, "utf8"));
  const run = await request(`/agent-runs/${record.runId}`, token);
  assert.equal(run.status, "WAITING_USER");
  assert.deepEqual(run.steps, record.steps);
  assert.equal(
    hash(
      await request(
        `/agent-runs/${record.runId}/results/calculate_budget`,
        token,
      ),
    ),
    record.resultHash,
  );
  assert.equal(
    (await request(`/trips/${record.tripId}`, token)).plans.length,
    0,
  );
  console.log(
    "PASS: restart retained object bytes, successful checkpoints and pending human confirmation",
  );
} else {
  const start = new Date(Date.now() + 7 * 86400000).toISOString().slice(0, 10);
  const end = new Date(Date.now() + 9 * 86400000).toISOString().slice(0, 10);
  const trip = await request(
    "/trips",
    token,
    {
      origin: "杭州",
      destination: "上海",
      startDate: start,
      endDate: end,
      purpose: "对象外置与恢复验收",
      budgetCents: 300000,
      preferences: "",
    },
    201,
  );
  let run = await request(
    `/trips/${trip.id}/agent-runs`,
    token,
    { version: trip.version, requestId: randomUUID() },
    201,
  );
  const deadline = Date.now() + 90000;
  while (run.status !== "WAITING_USER") {
    assert.ok(Date.now() < deadline, "task deadline exceeded");
    assert.ok(
      ["QUEUED", "RUNNING"].includes(run.status),
      `${run.errorCode}: ${run.errorMessage}`,
    );
    await new Promise((resolve) => setTimeout(resolve, 200));
    run = await request(`/agent-runs/${run.id}`, token);
  }
  const resultPath = `/agent-runs/${run.id}/results/calculate_budget`;
  const result = await request(resultPath, token);
  assert.deepEqual(result.plans, run.plans);
  assert.equal(run.completedSteps, 5);
  assert.ok(!JSON.stringify(run).includes("$toolResult"));
  const other = await login("employee", "demo");
  await request(resultPath, other, undefined, 404);
  await request(resultPath, null, undefined, 401);
  assert.equal((await request(`/trips/${trip.id}`, token)).plans.length, 0);
  await writeFile(
    recordFile,
    JSON.stringify(
      {
        runId: run.id,
        tripId: trip.id,
        steps: run.steps,
        resultHash: hash(result),
      },
      null,
      2,
    ),
  );
  console.log(
    "PASS: controlled tools -> private result retrieval -> cross-organization rejection -> pending human confirmation",
  );
}
