import assert from 'node:assert/strict'
import { readFile, writeFile } from 'node:fs/promises'
const base = 'http://127.0.0.1:8096/api'
const recordFile = new URL('../.run/coordination-verification.json', import.meta.url)
async function request(path, token, body, expected = 200) {
  const response = await fetch(base + path, { method: body === undefined ? 'GET' : 'POST',
    headers: { 'Content-Type': 'application/json', ...(token ? { Authorization: `Bearer ${token}` } : {}) },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }), signal: AbortSignal.timeout(20000) })
  const result = await response.json()
  assert.equal(response.status, expected, `${path}: ${JSON.stringify(result)}`)
  return result
}
const date = days => new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' }).format(new Date(Date.now() + days * 86400000))
const login = async name => (await request('/auth/login', null, { username: name + '_b', password: 'Travel@2026', organizationCode: 'partner' })).token
const employee = await login('employee'), manager = await login('manager'), finance = await login('finance')
async function waitRun(run, token = employee) {
  for (let attempt = 0; attempt < 180 && ['QUEUED', 'RUNNING'].includes(run.status); attempt++) {
    await new Promise(resolve => setTimeout(resolve, 300))
    run = await request(`/coordination-runs/${run.id}`, token)
  }
  assert.ok(['SUCCEEDED', 'WAITING_USER'].includes(run.status), JSON.stringify(run))
  return run
}
const start = (trip, message, token = employee, extras = {}) => request(`/trips/${trip.id}/coordination-runs`, token,
  { version: trip.version, requestId: crypto.randomUUID(), message, ...extras })
const confirm = run => request(`/coordination-runs/${run.id}/confirm`, employee, { revision: run.revision })
if (process.argv.includes('--verify-existing')) {
  const record = JSON.parse(await readFile(recordFile, 'utf8'))
  const trip = await request(`/trips/${record.tripId}`, employee)
  assert.equal(trip.status, 'COMPLETED'); assert.equal(trip.version, record.tripVersion)
  const run = await request(`/coordination-runs/${record.runId}`, employee)
  assert.equal(run.status, 'SUCCEEDED'); assert.deepEqual(run.planChanges, record.planChanges)
  assert.deepEqual(run.nodes.map(node => ({ id: node.id, parentId: node.parentId, plannerRunId: node.plannerRunId, status: node.status })), record.nodes)
  const changed = await request(`/coordination-runs/${record.changeRunId}`, employee)
  assert.equal(changed.status, 'WAITING_USER'); assert.equal(changed.workTripId, record.changeTripId)
  const child = await request(`/agent-runs/${record.plannerRunId}`, employee)
  assert.equal(child.completedSteps, 5)
  console.log('PASS: restart retained parent/child identities, plan revisions, frozen approval, expense archive and pending human confirmation')
} else {
  let trip = await request('/trips', employee, { origin: '杭州', destination: '南京', startDate: date(30), endDate: date(32), purpose: '第六阶段协作完整流程验收', budgetCents: 200000, preferences: '' }, 201)
  const direct = await start(trip, '查状态')
  assert.equal(direct.route.tier, 'L1'); assert.equal(direct.nodes.length, 1)
  assert.equal((await request(`/trips/${trip.id}/agent-runs`, employee)).length, 0)
  let run = await waitRun(await start(trip, '规划方案并核对差标'))
  assert.equal(run.route.tier, 'L3'); assert.equal(run.status, 'WAITING_USER')
  const childId = run.nodes.find(node => node.agent === 'PLANNER').plannerRunId
  const before = await request(`/agent-runs/${childId}`, employee)
  run = await request(`/coordination-runs/${run.id}/replan`, employee, { revision: run.revision, excludedOfferIds: ['hotel-2'], reason: '演示库存反馈：会展酒店无房，保留已完成查询并替换未保存候选' })
  run = await waitRun(run)
  assert.equal(run.plans.length, 6)
  assert.deepEqual((await request(`/agent-runs/${childId}`, employee)).steps, before.steps)
  run = await confirm(run)
  trip = await request(`/trips/${trip.id}`, employee)
  const compliant = trip.plans.find(plan => plan.compliant)
  assert.ok(compliant, '需要至少一条符合当前制度的候选')
  trip = await request(`/trips/${trip.id}/select`, employee, { version: trip.version, planId: compliant.id })
  trip = await request(`/trips/${trip.id}/submit`, employee, { version: trip.version })
  const review = await waitRun(await start(trip, '核对审批材料', manager), manager)
  assert.equal(review.nodes[1].agent, 'APPROVAL_ASSISTANT')
  assert.equal((await request(`/trips/${trip.id}`, employee)).status, 'SUBMITTED')
  await request(`/coordination-runs/${review.id}/confirm`, manager, { revision: review.revision }, 403)
  await request(`/trips/${trip.id}/fulfillment`, employee, { version: trip.version, mode: 'NORMAL' })
  trip = await request(`/trips/${trip.id}`, employee)
  trip = await request(`/trips/${trip.id}/approval`, manager, { version: trip.version, approved: true, note: '已核对助手建议，由经理正式批准' })
  for (let attempt = 0; attempt < 180 && trip.status !== 'BOOKED'; attempt++) {
    await new Promise(resolve => setTimeout(resolve, 300)); trip = await request(`/trips/${trip.id}`, employee)
  }
  assert.equal(trip.status, 'BOOKED')
  const receiptNo = `COORDINATION-${Date.now()}`
  const form = new FormData(); form.append('receiptNo', receiptNo)
  form.append('file', new Blob([await readFile(new URL('fixtures/receipt-demo.png', import.meta.url))], { type: 'image/png' }), 'receipt-demo.png')
  const upload = await fetch(`${base}/trips/${trip.id}/attachments`, { method: 'POST', headers: { Authorization: `Bearer ${employee}` }, body: form, signal: AbortSignal.timeout(20000) })
  assert.equal(upload.status, 200)
  trip = await request(`/trips/${trip.id}`, employee)
  const missing = await waitRun(await start(trip, '整理报销凭证'))
  assert.ok(missing.nodes[1].output.findings.some(finding => finding.code === 'EXPENSE_ITEMS_REQUIRED'))
  assert.ok(missing.nodes[1].output.receiptNumbers.includes(receiptNo))
  trip = await request(`/trips/${trip.id}/expense`, employee, { version: trip.version, items: [{ category: 'MEAL', date: trip.request.startDate, receiptNo, amountCents: 12000, description: '协作流程验收餐费' }] })
  const expense = await waitRun(await start(trip, '核对报销凭证', finance), finance)
  assert.equal(expense.nodes[1].output.totalCents, 12000)
  assert.equal((await request(`/trips/${trip.id}`, employee)).status, 'EXPENSE_SUBMITTED')
  trip = await request(`/trips/${trip.id}/expense/review`, finance, { version: trip.version, approved: true, note: '已人工核对凭证，演示不打款' })
  assert.equal(trip.status, 'COMPLETED')
  let changed = await start(trip, '改成上午出发便宜一点', employee, { parentRunId: run.id })
  assert.equal(changed.status, 'WAITING_CONFIRMATION')
  changed = await waitRun(await confirm(changed))
  assert.notEqual(changed.workTripId, trip.id)
  assert.equal((await request(`/trips/${trip.id}`, employee)).version, trip.version)
  await writeFile(recordFile, JSON.stringify({ tripId: trip.id, tripVersion: trip.version, runId: run.id, plannerRunId: childId,
    changeRunId: changed.id, changeTripId: changed.workTripId, planChanges: run.planChanges,
    nodes: run.nodes.map(node => ({ id: node.id, parentId: node.parentId, plannerRunId: node.plannerRunId, status: node.status })) }, null, 2))
  console.log('PASS: routing -> planner -> local replan -> policy review -> confirmation -> manager approval -> split booking -> receipts -> expense advisor -> finance archive; changed trip awaits fresh confirmation')
}
