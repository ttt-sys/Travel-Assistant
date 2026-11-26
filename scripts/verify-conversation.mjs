import assert from 'node:assert/strict'
import { readFile, writeFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { randomUUID } from 'node:crypto'

const baseUrl = 'http://127.0.0.1:8096/api'
const recordPath = fileURLToPath(new URL('../.run/conversation-verification.json', import.meta.url))
async function request(path, token, body) {
  const response = await fetch(baseUrl + path, {
    method: body === undefined ? 'GET' : 'POST',
    headers: { 'Content-Type': 'application/json', ...(token ? { Authorization: 'Bearer ' + token } : {}) },
    ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
    signal: AbortSignal.timeout(15000),
  })
  const result = await response.json()
  assert.ok(response.ok, `${path} HTTP ${response.status}: ${result.message || ''}`)
  return result
}
async function login(username) {
  return (await request('/auth/login', null, { username: username + '_b', password: 'Travel@2026', organizationCode: 'partner' })).token
}
const employee = await login('employee')
if (process.argv.includes('--verify-existing')) {
  const expected = JSON.parse(await readFile(recordPath, 'utf8'))
  const actual = await request('/trips/' + expected.id, employee)
  assert.equal(actual.status, 'COMPLETED')
  assert.equal(actual.version, expected.version)
  assert.equal(actual.booking.orderNo, expected.orderNo)
  assert.equal(actual.expense.totalCents, 81600)
  assert.equal(actual.events.length, 11)
  const conversation = await request('/conversations/' + expected.conversationId, employee)
  assert.equal(conversation.version, expected.conversationVersion)
  assert.equal(conversation.tripId, actual.id)
  assert.equal(conversation.turns.length, 3)
  assert.deepEqual(conversation.draft, expected.draft)
  console.log('Restart persistence PASS: conversation, 3 turns, constraints, linked completed trip, order and 11 audit events retained.')
} else {
  const manager = await login('manager')
  const finance = await login('finance')
  const start = new Date(Date.now() + 3 * 86400000).toISOString().slice(0, 10)
  const end = new Date(Date.now() + 5 * 86400000).toISOString().slice(0, 10)
  let conversation = await request('/conversations', employee, {})
  async function message(content) {
    const input = { version: conversation.version, requestId: randomUUID(), content }
    const url = '/conversations/' + conversation.id + '/messages'
    conversation = await request(url, employee, input)
    const replay = await request(url, employee, input)
    assert.equal(replay.version, conversation.version)
    assert.equal(replay.turns.length, conversation.turns.length)
  }
  await message(`${start}至${end}，去上海出差`)
  assert.equal(conversation.ready, false)
  await message('从杭州出发，参加客户项目验收，预算2000元，会议地点在虹桥会议中心')
  assert.equal(conversation.ready, true)
  await message('更便宜一点，上午出发，预算改为1500元')
  assert.equal(conversation.draft.budgetCents, 150000)
  assert.equal(conversation.draft.departurePeriod, 'MORNING')
  assert.equal(conversation.draft.pricePreference, 'LOWEST')
  const confirmPath = '/conversations/' + conversation.id + '/confirm'
  let trip = await request(confirmPath, employee, { version: conversation.version })
  const duplicate = await request(confirmPath, employee, { version: conversation.version })
  assert.equal(duplicate.id, trip.id)
  assert.equal(trip.status, 'DRAFT')
  conversation = await request('/conversations/' + conversation.id, employee)
  async function action(suffix, token, fields = {}) {
    trip = await request('/trips/' + trip.id + suffix, token, { version: trip.version, ...fields })
  }
  await action('/plan', employee)
  assert.equal(trip.plans.length, 1)
  assert.ok(trip.plans[0].offers[0].detail.includes('09:00'))
  await action('/select', employee, { planId: trip.plans[0].id })
  await action('/submit', employee)
  await action('/approval', manager, { approved: true, note: '验收：事由和预算符合要求' })
  await action('/booking', employee, { mode: 'TIMEOUT_AFTER_SUCCESS' })
  assert.equal(trip.status, 'BOOKING_UNKNOWN')
  await action('/booking/reconcile', employee)
  assert.equal(trip.booking.amountCents, 81600)
  const receipt = 'PHASE2-' + randomUUID()
  const items = [
    { category: 'TRANSPORT', date: start, receiptNo: receipt + '-T', amountCents: 24000, description: '往返高铁' },
    { category: 'HOTEL', date: start, receiptNo: receipt + '-H', amountCents: 57600, description: '两晚住宿' },
  ]
  await action('/expense', employee, { items })
  await action('/expense/review', finance, { approved: false, note: '验收退回：请补充用途说明' })
  items[0].description = '客户交付往返高铁'
  await action('/expense', employee, { items })
  await action('/expense/review', finance, { approved: true, note: '验收通过：费用与票据一致' })
  assert.equal(trip.status, 'COMPLETED')
  assert.equal(trip.events.length, 11)
  assert.equal(trip.expense.totalCents, 81600)
  await writeFile(recordPath, JSON.stringify({ id: trip.id, version: trip.version, orderNo: trip.booking.orderNo, conversationId: conversation.id, conversationVersion: conversation.version, draft: conversation.draft }, null, 2))
  console.log('Live workflow PASS: conversation -> clarification -> modification -> confirmation -> plans -> approval -> unknown booking -> reconciliation -> expense rejection -> resubmission -> completion.')
  console.log('Trip: ' + trip.id + '; amount: 81600 cents; audit events: 11.')
}
