import assert from "node:assert/strict";
import { readFile, writeFile } from "node:fs/promises";
const base = "http://127.0.0.1:8096/api";
const recordFile = new URL(
  "../.run/knowledge-verification.json",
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
  assert.equal(response.status, expected, `${path}: ${JSON.stringify(result)}`);
  return result;
}
const date = (days) =>
  new Intl.DateTimeFormat("sv-SE", { timeZone: "Asia/Shanghai" }).format(
    new Date(Date.now() + days * 86400000),
  );
const login = async (name, org = "partner") =>
  (
    await request("/auth/login", null, {
      username: name + (org === "partner" ? "_b" : ""),
      password: "Travel@2026",
      organizationCode: org,
    })
  ).token;
const employee = await login("employee");
const admin = await login("admin");
const manager = await login("manager");
const finance = await login("finance");
const outsider = await login("employee", "demo");
const text = await readFile(
  new URL("fixtures/travel-policy-demo.md", import.meta.url),
  "utf8",
);
async function upload(document, content, hotelLimit) {
  const form = new FormData();
  form.append(
    "metadata",
    new Blob(
      [
        JSON.stringify({
          title: document?.title || `差旅演示制度 ${Date.now()}`,
          departmentId: null,
          effectiveFrom: date(-1),
          effectiveTo: date(365),
          revision: document?.revision || 0,
          rules: {
            hotelLimitCents: hotelLimit,
            maxTripBudgetCents: 500000,
            railClass: "SECOND_CLASS",
          },
        }),
      ],
      { type: "application/json" },
    ),
  );
  form.append(
    "file",
    new Blob([content], { type: "text/plain" }),
    "travel-policy-demo.md",
  );
  const response = await fetch(
    base +
      "/knowledge/documents" +
      (document ? `/${document.id}/versions` : ""),
    {
      method: "POST",
      headers: { Authorization: `Bearer ${admin}` },
      body: form,
      signal: AbortSignal.timeout(20000),
    },
  );
  const result = await response.json();
  assert.equal(response.status, 200, JSON.stringify(result));
  return result;
}
if (process.argv.includes("--verify-existing")) {
  const record = JSON.parse(await readFile(recordFile, "utf8"));
  const detail = await request(
    `/knowledge/documents/${record.documentId}`,
    admin,
  );
  assert.equal(detail.document.publishedVersion, 1);
  assert.equal(detail.document.latestVersion, 2);
  const answer = await request(
    `/knowledge/questions/${record.answerId}`,
    employee,
  );
  assert.equal(answer.status, "ANSWERED");
  assert.deepEqual(answer.citations, record.citations);
  const trip = await request(`/trips/${record.tripId}`, employee);
  assert.equal(trip.status, "COMPLETED");
  assert.equal(trip.version, record.tripVersion);
  const check = await request(`/knowledge/trips/${trip.id}/check`, employee);
  assert.equal(check.locked, true);
  assert.ok(
    check.evaluations[0].evaluation.sources.some(
      (source) =>
        source.documentId === record.documentId && source.version === 1,
    ),
  );
  const file = await fetch(
    `${base}/knowledge/documents/${record.documentId}/versions/1/file`,
    { headers: { Authorization: `Bearer ${employee}` } },
  );
  assert.equal(file.status, 200);
  assert.equal(await file.text(), text);
  console.log(
    "PASS: restart preserved document versions, citations, original bytes, frozen rules and completed workflow",
  );
} else {
  let detail = await upload(null, text, 30000);
  let doc = detail.document;
  await request(`/knowledge/documents/${doc.id}`, employee, undefined, 404);
  doc = await request(`/knowledge/documents/${doc.id}/publish`, admin, {
    revision: doc.revision,
    version: 1,
  });
  const answer = await request("/knowledge/questions", employee, {
    question: "酒店每晚限额是多少",
    asOf: date(0),
  });
  assert.equal(answer.status, "ANSWERED");
  assert.ok(answer.answer.includes("300元"));
  await request(
    `/knowledge/documents/${doc.id}/versions/1/file`,
    outsider,
    undefined,
    404,
  );
  await request(
    `/knowledge/documents/${doc.id}/withdraw`,
    employee,
    { version: doc.revision },
    403,
  );
  assert.equal(
    (
      await request("/knowledge/questions", employee, {
        question: "股票涨跌预测",
        asOf: date(0),
      })
    ).status,
    "NO_EVIDENCE",
  );
  let trip = await request(
    "/trips",
    employee,
    {
      origin: "杭州",
      destination: "南京",
      startDate: date(60),
      endDate: date(62),
      purpose: "第五阶段制度检索完整流程验收",
      budgetCents: 200000,
      preferences: "",
    },
    201,
  );
  trip = await request(`/trips/${trip.id}/plan`, employee, {
    version: trip.version,
  });
  assert.equal(trip.plans[0].compliant, true);
  assert.equal(trip.plans[1].compliant, false);
  trip = await request(`/trips/${trip.id}/select`, employee, {
    version: trip.version,
    planId: trip.plans[0].id,
  });
  detail = await upload(doc, text.replace("300元", "250元"), 25000);
  doc = await request(`/knowledge/documents/${doc.id}/publish`, admin, {
    revision: detail.document.revision,
    version: 2,
  });
  const updated = await request("/knowledge/questions", employee, {
    question: "酒店每晚限额是多少",
    asOf: date(0),
  });
  assert.ok(updated.answer.includes("250元"));
  assert.ok(updated.citations.every((c) => c.version === 2));
  assert.equal(
    (await request(`/knowledge/questions/${answer.id}`, employee)).status,
    "STALE",
  );
  await request(
    `/trips/${trip.id}/submit`,
    employee,
    { version: trip.version },
    422,
  );
  doc = await request(`/knowledge/documents/${doc.id}/withdraw`, admin, {
    version: doc.revision,
  });
  await request(
    `/knowledge/documents/${doc.id}/versions/2/file`,
    employee,
    undefined,
    404,
  );
  assert.equal(
    (await request(`/knowledge/questions/${updated.id}`, employee)).status,
    "STALE",
  );
  doc = await request(`/knowledge/documents/${doc.id}/publish`, admin, {
    revision: doc.revision,
    version: 1,
  });
  trip = await request(`/trips/${trip.id}/submit`, employee, {
    version: trip.version,
  });
  const check = await request(`/knowledge/trips/${trip.id}/check`, employee);
  assert.ok(
    check.evaluations[0].evaluation.sources.some(
      (source) => source.documentId === doc.id && source.version === 1,
    ),
  );
  await request(`/trips/${trip.id}/fulfillment`, employee, {
    version: trip.version,
    mode: "NORMAL",
  });
  trip = await request(`/trips/${trip.id}`, employee);
  trip = await request(`/trips/${trip.id}/approval`, manager, {
    version: trip.version,
    approved: true,
    note: "制度与预算校验通过",
  });
  for (let i = 0; i < 150 && trip.status !== "BOOKED"; i++) {
    await new Promise((resolve) => setTimeout(resolve, 300));
    trip = await request(`/trips/${trip.id}`, employee);
  }
  assert.equal(trip.status, "BOOKED");
  const receiptNo = `POLICY-${Date.now()}`;
  const form = new FormData();
  form.append("receiptNo", receiptNo);
  form.append(
    "file",
    new Blob(
      [await readFile(new URL("fixtures/receipt-demo.png", import.meta.url))],
      { type: "image/png" },
    ),
    "receipt-demo.png",
  );
  const uploadReceipt = await fetch(`${base}/trips/${trip.id}/attachments`, {
    method: "POST",
    headers: { Authorization: `Bearer ${employee}` },
    body: form,
  });
  assert.equal(uploadReceipt.status, 200);
  trip = await request(`/trips/${trip.id}`, employee);
  trip = await request(`/trips/${trip.id}/expense`, employee, {
    version: trip.version,
    items: [
      {
        category: "MEAL",
        date: trip.request.startDate,
        receiptNo,
        amountCents: 12000,
        description: "制度知识库流程验收餐费",
      },
    ],
  });
  trip = await request(`/trips/${trip.id}/expense/review`, finance, {
    version: trip.version,
    approved: true,
    note: "凭证与审批制度一致",
  });
  assert.equal(trip.status, "COMPLETED");
  const currentAnswer = await request("/knowledge/questions", employee, {
    question: "酒店每晚限额是多少",
    asOf: date(0),
  });
  await writeFile(
    recordFile,
    JSON.stringify(
      {
        documentId: doc.id,
        answerId: currentAnswer.id,
        citations: currentAnswer.citations,
        tripId: trip.id,
        tripVersion: trip.version,
      },
      null,
      2,
    ),
  );
  console.log(
    "PASS: upload/index/publish/RAG/revise/withdraw/republish/permission/stale selection/approval/booking/receipt/expense COMPLETED",
  );
}
