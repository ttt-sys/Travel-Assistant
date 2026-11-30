import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { readFile, writeFile } from 'node:fs/promises'

const base = 'http://127.0.0.1:8096/api'
const record = new URL('../.run/release-verification.json', import.meta.url)
async function request(path, token, method = 'GET', body, expected = 200) {
  const response = await fetch(base + path, {
    method,
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    signal: AbortSignal.timeout(20000),
  })
  const value = await response.json()
  assert.equal(response.status, expected, `${path}: ${value.code ?? response.status}`)
  return value
}
async function login(username, organizationCode = 'partner') {
  return (
    await request('/auth/login', null, 'POST', {
      username,
      organizationCode,
      password: 'Travel@2026',
    })
  ).token
}
const employee = await login('employee_b'),
  admin = await login('admin_b')
const foreignAdmin = await login('admin', 'demo')
await request('/runtime/releases', employee, 'GET', undefined, 403)
await request('/runtime/metrics', null, 'GET', undefined, 401)
if (process.argv.includes('--verify-existing')) {
  const saved = JSON.parse(await readFile(record, 'utf8'))
  const state = await request('/runtime/releases', admin)
  assert.ok(state.revision >= saved.finalRevision)
  assert.deepEqual(await request(`/runtime/releases/${saved.published}`, admin), saved.snapshot)
  const bindings = state.bindings.filter((row) => row.runId === saved.runId)
  assert.equal(bindings.length, 1)
  assert.deepEqual(
    await request(`/runtime/manifests/${bindings[0].contentHash}`, admin),
    saved.snapshot,
  )
  const trip = await request(`/trips/${saved.tripId}`, employee)
  assert.equal(trip.status, 'COMPLETED')
  const run = await request(`/agent-runs/${saved.runId}`, employee)
  for (const step of run.steps)
    await request(`/agent-runs/${saved.runId}/results/${step.toolName}`, employee)
  const response = await fetch(`${base}/trips/${saved.tripId}/attachments/${saved.attachmentId}`, {
    headers: { Authorization: `Bearer ${employee}` },
    signal: AbortSignal.timeout(20000),
  })
  assert.equal(response.status, 200)
  assert.equal(Buffer.from(await response.arrayBuffer()).toString('base64'), saved.pdf)
  console.log(
    'Release restart PASS: immutable bundle, task binding, completed trip and private PDF retained.',
  )
  process.exit(0)
}
const before = await request('/runtime/releases', admin)
const baseline = await request('/runtime/releases', admin, 'POST', {
  expectedRevision: before.revision,
  fingerprint: before.fingerprint,
  assets: before.working.assets,
  reason: '第11阶段验收基线',
})
let runId, saved
try {
  let current = await request('/runtime/releases', admin)
  const assets = structuredClone(current.working.assets)
  assets.skills.rail += `\n验收标记 ${randomUUID()}`
  const published = await request('/runtime/releases', admin, 'POST', {
    expectedRevision: current.revision,
    fingerprint: current.fingerprint,
    assets,
    reason: '验证统一发布与任务绑定',
  })
  await request(
    '/runtime/releases',
    admin,
    'POST',
    {
      expectedRevision: current.revision,
      fingerprint: current.fingerprint,
      assets,
      reason: '过期修改',
    },
    409,
  )
  const snapshot = await request(`/runtime/releases/${published.revision}`, admin)
  await request(`/runtime/manifests/${published.contentHash}`, foreignAdmin, 'GET', undefined, 404)
  const start = new Date(Date.now() + 11 * 86400000).toISOString().slice(0, 10)
  const end = new Date(Date.now() + 12 * 86400000).toISOString().slice(0, 10)
  let conversation = await request('/conversations', employee, 'POST', {}, 201)
  conversation = await request(`/conversations/${conversation.id}/messages`, employee, 'POST', {
    version: 0,
    requestId: randomUUID(),
    content: `${start}至${end}从杭州到上海，参加项目验收，预算2000元`,
  })
  assert.equal(conversation.ready, true)
  let trip = await request(`/conversations/${conversation.id}/confirm`, employee, 'POST', {
    version: conversation.version,
  })
  const run = await request(
    `/trips/${trip.id}/agent-runs`,
    employee,
    'POST',
    { version: trip.version, requestId: randomUUID() },
    201,
  )
  runId = run.id
  let done
  for (let i = 0; i < 100; i++) {
    done = await request(`/agent-runs/${runId}`, employee)
    if (done.status === 'WAITING_USER') break
    assert.notEqual(done.status, 'FAILED')
    await new Promise((resolve) => setTimeout(resolve, 200))
  }
  assert.equal(done.status, 'WAITING_USER')
  for (const step of done.steps) {
    const result = await request(`/agent-runs/${runId}/results/${step.toolName}`, employee)
    assert.equal(typeof result, 'object')
  }
  await request(`/agent-runs/${runId}/confirm`, employee, 'POST', {})
  trip = await request(`/trips/${trip.id}`, employee)
  async function action(suffix, actor, fields = {}) {
    trip = await request(`/trips/${trip.id}${suffix}`, actor, 'POST', {
      version: trip.version,
      ...fields,
    })
  }
  await action('/select', employee, { planId: trip.plans[0].id })
  await action('/submit', employee)
  await action('/approval', await login('manager_b'), { approved: true, note: '发布包流程验收' })
  await action('/booking', employee, { mode: 'NORMAL' })
  assert.equal(trip.status, 'BOOKED')
  // Minimal valid PDF with cross-reference offsets: a readable test receipt, never an invoice claim.
  const stream = 'BT /F1 18 Tf 40 760 Td (Travel Copilot - TEST RECEIPT) Tj ET'
  const secondStream = 'BT /F1 18 Tf 40 760 Td (TEST RECEIPT - PAGE TWO) Tj ET'
  const objects = [
    '<< /Type /Catalog /Pages 2 0 R >>',
    '<< /Type /Pages /Kids [3 0 R 6 0 R] /Count 2 >>',
    '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>',
    '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>',
    `<< /Length ${stream.length} >>\nstream\n${stream}\nendstream`,
    '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 4 0 R >> >> /Contents 7 0 R >>',
    `<< /Length ${secondStream.length} >>\nstream\n${secondStream}\nendstream`,
  ]
  let pdf = '%PDF-1.4\n',
    offsets = [0]
  for (const [i, object] of objects.entries()) {
    offsets.push(Buffer.byteLength(pdf))
    pdf += `${i + 1} 0 obj\n${object}\nendobj\n`
  }
  const xref = Buffer.byteLength(pdf)
  pdf += `xref\n0 ${objects.length + 1}\n0000000000 65535 f \n${offsets
    .slice(1)
    .map((offset) => `${String(offset).padStart(10, '0')} 00000 n \n`)
    .join('')}trailer\n<< /Size ${objects.length + 1} /Root 1 0 R >>\nstartxref\n${xref}\n%%EOF\n`
  const receiptNo = `RELEASE-${randomUUID()}`,
    form = new FormData()
  form.append('receiptNo', receiptNo)
  form.append('file', new Blob([pdf], { type: 'application/pdf' }), 'release-test-receipt.pdf')
  const uploaded = await fetch(`${base}/trips/${trip.id}/attachments`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${employee}` },
    body: form,
    signal: AbortSignal.timeout(20000),
  })
  assert.equal(uploaded.status, 200)
  const attachment = await uploaded.json()
  assert.equal(attachment.contentType, 'application/pdf')
  trip = await request(`/trips/${trip.id}`, employee)
  await action('/expense', employee, {
    items: [
      {
        category: 'TRANSPORT',
        date: start,
        receiptNo,
        amountCents: trip.booking.amountCents,
        description: '流程验收测试票据，非真实发票',
      },
    ],
  })
  await action('/expense/review', await login('finance_b'), {
    approved: true,
    note: '模拟费用归档',
  })
  current = await request('/runtime/releases', admin)
  const binding = current.bindings.find((item) => item.runId === runId)
  assert.equal(binding.releaseRevision, published.revision)
  assert.equal(binding.drifted, false)
  assert.deepEqual(await request(`/runtime/manifests/${binding.contentHash}`, admin), snapshot)
  const metrics = await request('/runtime/metrics', admin)
  assert.ok(metrics.tasks.find((item) => item.kind === 'PLANNING').queueWait.samples > 0)
  assert.ok(metrics.calls.some((item) => item.status === 'SUCCEEDED' && item.count > 0))
  saved = {
    tripId: trip.id,
    runId,
    attachmentId: attachment.id,
    pdf: Buffer.from(pdf).toString('base64'),
    published: published.revision,
    snapshot,
  }
} finally {
  const current = await request('/runtime/releases', admin)
  const restored = await request('/runtime/releases/rollback', admin, 'POST', {
    expectedRevision: current.revision,
    targetRevision: baseline.revision,
    fingerprint: current.fingerprint,
    reason: '验收结束恢复原始内容',
  })
  assert.deepEqual((await request('/runtime/releases', admin)).working, before.working)
  if (saved) {
    saved.finalRevision = restored.revision
    await writeFile(record, JSON.stringify(saved, null, 2))
  } else if (runId) await request(`/agent-runs/${runId}/cancel`, employee, 'POST', {})
}
console.log(
  `Release PASS: publish/conflict/rollback, scoped binding and metrics, conversation -> planning -> approval -> simulated booking -> PDF receipt -> completed expense. Trip: ${saved.tripId}`,
)
