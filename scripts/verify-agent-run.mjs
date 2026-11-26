import assert from 'node:assert/strict'
import { readFile, writeFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { randomUUID } from 'node:crypto'

// 只连接本项目本地演示服务；运行会新增测试申请，记录文件不保存身份令牌。
const baseUrl = 'http://127.0.0.1:8096/api'
const recordPath = fileURLToPath(new URL('../.run/agent-verification.json', import.meta.url))
async function request(path, token, body) {
  const response = await fetch(baseUrl + path, {
    method: body === undefined ? 'GET' : 'POST',
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: 'Bearer ' + token } : {}),
    },
    ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
    signal: AbortSignal.timeout(25000),
  })
  const result = await response.json()
  assert.ok(response.ok, `${path} HTTP ${response.status}: ${result.message || ''}`)
  return result
}
async function login(name) {
  return (
    await request('/auth/login', null, {
      username: name + '_b',
      password: 'Travel@2026',
      organizationCode: 'partner',
    })
  ).token
}
async function readEvents(id, token, after = 0) {
  const response = await fetch(`${baseUrl}/agent-runs/${id}/events?after=${after}`, {
    headers: { Authorization: 'Bearer ' + token },
    signal: AbortSignal.timeout(25000),
  })
  assert.ok(response.ok)
  return (await response.text())
    .split('\n\n')
    .filter((frame) => frame.includes('event: run'))
    .map((frame) =>
      JSON.parse(
        frame
          .split('\n')
          .find((line) => line.startsWith('data:'))
          .slice(5),
      ),
    )
}
async function waitFor(id, predicate, token) {
  for (let count = 0; count < 1000; count++) {
    const run = await request('/agent-runs/' + id, token)
    if (predicate(run)) return run
    assert.notEqual(run.status, 'FAILED', `${run.errorCode}: ${run.errorMessage}`)
    await new Promise((resolve) => setTimeout(resolve, 50))
  }
  assert.fail('Task did not reach expected state within 50 seconds')
}
async function main() {
  const employee = await login('employee')
  let record
  if (process.argv.includes('--verify-existing')) {
    record = JSON.parse(await readFile(recordPath, 'utf8'))
    const run = await request('/agent-runs/' + record.runId, employee)
    const trip = await request('/trips/' + record.tripId, employee)
    assert.equal(run.status, 'SUCCEEDED')
    assert.equal(trip.status, 'COMPLETED')
    assert.equal(trip.version, record.tripVersion)
    assert.equal(trip.booking.orderNo, record.orderNo)
    assert.equal(trip.events.length, record.auditCount)
    assert.deepEqual(run.steps, record.steps)
    assert.deepEqual(await request('/agent-runs/' + run.id + '/confirm', employee, {}), run)
    assert.deepEqual(await request('/trips/' + trip.id, employee), trip)
    console.log(
      'Persistence PASS: task checkpoints, completed trip, order, audit and idempotent confirmation retained.',
    )
    return
  }
  if (process.argv.includes('--resume')) {
    record = JSON.parse(await readFile(recordPath, 'utf8'))
  } else {
    const formatDate = (days) =>
      new Intl.DateTimeFormat('en-CA', {
        timeZone: 'Asia/Shanghai',
        year: 'numeric',
        month: '2-digit',
        day: '2-digit',
      }).format(new Date(Date.now() + days * 86400000))
    const startDate = formatDate(4)
    const endDate = formatDate(6)
    let conversation = await request('/conversations', employee, {})
    conversation = await request(`/conversations/${conversation.id}/messages`, employee, {
      version: conversation.version,
      requestId: randomUUID(),
      content: `${startDate}至${endDate}，从杭州到上海出差，参加客户项目验收，预算2000元，上午出发`,
    })
    assert.equal(conversation.ready, true)
    const trip = await request(`/conversations/${conversation.id}/confirm`, employee, {
      version: conversation.version,
    })
    const input = { version: trip.version, requestId: randomUUID() }
    const run = await request(`/trips/${trip.id}/agent-runs`, employee, input)
    const replay = await request(`/trips/${trip.id}/agent-runs`, employee, input)
    assert.equal(replay.id, run.id)
    record = { runId: run.id, tripId: trip.id, conversationId: conversation.id, input, startDate }
    if (process.argv.includes('--interrupt')) {
      const checkpoint = await waitFor(run.id, (value) => value.completedSteps >= 1, employee)
      assert.equal(checkpoint.status, 'RUNNING')
      record.interruptedSteps = checkpoint.steps.filter((step) => step.status === 'SUCCEEDED')
      await writeFile(recordPath, JSON.stringify(record, null, 2))
      // 由调用它的 PowerShell 紧接着执行项目 stop/start；避免 Windows 环境子进程管道限制。
      console.log(
        `Checkpoint ready after ${record.interruptedSteps.length} committed step(s); stop/start immediately, then run --resume.`,
      )
      return
    }
  }
  const run = await waitFor(record.runId, (value) => value.status === 'WAITING_USER', employee)
  assert.equal(run.completedSteps, 5)
  assert.equal(run.plans.length, 9)
  assert.equal(run.mode, 'DEMO')
  for (const step of record.interruptedSteps || []) {
    assert.deepEqual(
      run.steps.find((actual) => actual.sequence === step.sequence),
      step,
    )
    assert.equal(
      run.steps.filter(
        (actual) => actual.toolName === step.toolName && actual.status === 'SUCCEEDED',
      ).length,
      1,
    )
  }
  const events = await readEvents(run.id, employee)
  assert.deepEqual(
    events.map((event) => event.sequence),
    Array.from({ length: run.lastEventSequence }, (_, index) => index + 1),
  )
  assert.deepEqual(await readEvents(run.id, employee, 3), events.slice(3))
  let trip = await request('/trips/' + record.tripId, employee)
  assert.equal(trip.plans.length, 0)
  assert.equal(
    (await request('/agent-runs/' + run.id + '/confirm', employee, {})).status,
    'SUCCEEDED',
  )
  trip = await request('/trips/' + trip.id, employee)
  await request('/agent-runs/' + run.id + '/confirm', employee, {})
  assert.deepEqual(await request('/trips/' + trip.id, employee), trip)
  const manager = await login('manager')
  const finance = await login('finance')
  async function action(suffix, token, fields = {}) {
    trip = await request('/trips/' + trip.id + suffix, token, { version: trip.version, ...fields })
  }
  const chosen = trip.plans.find((plan) => plan.compliant)
  assert.ok(chosen)
  await action('/select', employee, { planId: chosen.id })
  await action('/submit', employee)
  await action('/approval', manager, { approved: true, note: '第3阶段验收：候选和预算符合要求' })
  await action('/booking', employee, { mode: 'TIMEOUT_AFTER_SUCCESS' })
  assert.equal(trip.status, 'BOOKING_UNKNOWN')
  await action('/booking/reconcile', employee)
  assert.equal(trip.booking.amountCents, chosen.totalCents)
  const items = chosen.offers.map((offer, index) => ({
    category: offer.kind === 'HOTEL' ? 'HOTEL' : 'TRANSPORT',
    date: record.startDate,
    receiptNo: 'P3-' + randomUUID(),
    amountCents: offer.totalCents,
    description: `差旅验收费用${index + 1}`,
  }))
  await action('/expense', employee, { items })
  await action('/expense/review', finance, { approved: true, note: '第3阶段验收：金额和票据一致' })
  assert.equal(trip.status, 'COMPLETED')
  assert.equal(trip.expense.totalCents, chosen.totalCents)
  record = {
    ...record,
    tripVersion: trip.version,
    orderNo: trip.booking.orderNo,
    auditCount: trip.events.length,
    steps: run.steps,
    eventCount: events.length,
  }
  await writeFile(recordPath, JSON.stringify(record, null, 2))
  console.log(
    'Workflow PASS: dialogue -> durable tools -> replay/recovery -> human confirmation -> approval -> uncertain booking reconciliation -> expense -> completed.',
  )
  console.log(
    `5 tools, 9 candidates, ${events.length} replayable events before confirmation; trip ${trip.id}.`,
  )
}

await main()
