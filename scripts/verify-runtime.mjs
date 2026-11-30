import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { readFile, writeFile } from 'node:fs/promises'

const base = 'http://127.0.0.1:8096/api'
const record = new URL('../.run/runtime-verification.json', import.meta.url)
async function request(path, token, method = 'GET', body, expected = 200) {
  const response = await fetch(base + path, {
    method, headers: { 'Content-Type': 'application/json', ...(token ? { Authorization: `Bearer ${token}` } : {}) },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }), signal: AbortSignal.timeout(20000),
  })
  const value = await response.json()
  assert.equal(response.status, expected, `${path}: ${value.code ?? response.status}`)
  return { value, traceId: response.headers.get('x-trace-id') }
}
async function login(username, organizationCode) {
  return (await request('/auth/login', null, 'POST', { username, organizationCode, password: 'Travel@2026' })).value.token
}
const employee = await login('employee_b', 'partner')
const admin = await login('admin_b', 'partner')
const foreignAdmin = await login('admin', 'demo')
await request('/runtime', employee, 'GET', undefined, 403)
await request('/runtime', null, 'GET', undefined, 401)

if (process.argv.includes('--verify-existing')) {
  const saved = JSON.parse(await readFile(record, 'utf8'))
  const overview = (await request('/runtime', admin)).value
  assert.ok(overview.current.revision >= saved.finalRevision)
  const task = (await request(`/agent-runs/${saved.runId}`, employee)).value
  assert.equal(task.status, 'CANCELLED')
  assert.ok(overview.admissions.some(row => row.runId === saved.runId && row.traceId === saved.traceId))
  console.log('Runtime restart PASS: configuration history, task admission and trace retained.')
  process.exit(0)
}

const before = (await request('/runtime', admin)).value.current
let published
let runId
try {
  published = (await request('/runtime', admin, 'PUT', {
    expectedRevision: before.revision, config: before.config, reason: '第11阶段验收：发布相同配置验证版本与回滚',
  })).value
  await request('/runtime', admin, 'PUT', {
    expectedRevision: before.revision, config: before.config, reason: '过期写入应拒绝',
  }, 409)
  const start = new Date(Date.now() + 8 * 86400000).toISOString().slice(0, 10)
  const end = new Date(Date.now() + 9 * 86400000).toISOString().slice(0, 10)
  const trip = (await request('/trips', employee, 'POST', {
    origin: '杭州', destination: '上海', startDate: start, endDate: end,
    purpose: '第11阶段运行治理验收', budgetCents: 200000, preferences: '',
  }, 201)).value
  const input = { requestId: randomUUID(), version: trip.version }
  const created = await request(`/trips/${trip.id}/agent-runs`, employee, 'POST', input, 201)
  runId = created.value.id
  const replay = (await request(`/trips/${trip.id}/agent-runs`, employee, 'POST', input, 201)).value
  assert.equal(replay.id, runId)
  await request(`/agent-runs/${runId}/cancel`, employee, 'POST', {})
  const conversation = (await request('/conversations', employee, 'POST', {}, 201)).value
  await request(`/conversations/${conversation.id}/messages`, employee, 'POST', {
    version: 0, requestId: randomUUID(), content: `从杭州去上海，${start}至${end}，参加客户会议，预算2000元`,
  })
  const overview = (await request('/runtime', admin)).value
  const admission = overview.admissions.filter(row => row.runId === runId)
  assert.equal(admission.length, 1)
  assert.equal(admission[0].traceId, created.traceId)
  assert.equal(admission[0].configRevision, published.revision)
  const call = overview.calls.find(row => row.resourceId === conversation.id)
  assert.ok(call)
  assert.equal(call.chargedCents, 0)
  assert.equal(call.promptTokens, 0)
  assert.equal(call.status, 'SUCCEEDED')
  const other = (await request('/runtime', foreignAdmin)).value
  assert.ok(other.admissions.every(row => row.runId !== runId))
  assert.ok(other.calls.every(row => row.resourceId !== conversation.id))
  const restored = (await request('/runtime/rollback', admin, 'POST', {
    expectedRevision: published.revision, targetRevision: before.revision, reason: '验收结束，恢复原始运行配置',
  })).value
  assert.deepEqual(restored.config, before.config)
  assert.equal(restored.revision, published.revision + 1)
  await writeFile(record, JSON.stringify({ runId, tripId: trip.id, conversationId: conversation.id, traceId: created.traceId, finalRevision: restored.revision }, null, 2))
  published = undefined
  console.log('Runtime PASS: real HTTP publication, stale-version rejection, rollback, scoped audit, replay and DEMO accounting.')
} finally {
  if (published) {
    if (runId) await request(`/agent-runs/${runId}/cancel`, employee, 'POST', {})
    const current = (await request('/runtime', admin)).value.current
    if (current.revision === published.revision) {
      await request('/runtime/rollback', admin, 'POST', { expectedRevision: current.revision, targetRevision: before.revision, reason: '验收失败清理：恢复原配置' })
    }
  }
}
