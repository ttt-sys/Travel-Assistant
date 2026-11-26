import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { readFile, writeFile } from 'node:fs/promises'
const base = 'http://127.0.0.1:8096/api'
const recordFile = new URL('../.run/fulfillment-verification.json', import.meta.url)
async function request(path, token, body, expected = 200, method) {
  const response = await fetch(base + path, {
    method: method || (body === undefined ? 'GET' : 'POST'),
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: 'Bearer ' + token } : {}),
    },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    signal: AbortSignal.timeout(20000),
  })
  const result = await response.json()
  assert.equal(response.status, expected, `${path}: ${JSON.stringify(result)}`)
  return result
}
const login = async (name) =>
  (
    await request('/auth/login', null, {
      username: name + '_b',
      organizationCode: 'partner',
      password: 'Travel@2026',
    })
  ).token
const wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms))
const date = (days) =>
  new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Shanghai',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
  }).format(new Date(Date.now() + days * 86400000))
async function task(id, token) {
  return (await request(`/trips/${id}/fulfillment`, token)).task
}
async function until(id, token, predicate) {
  for (let i = 0; i < 600; i++) {
    const result = await task(id, token)
    if (predicate(result)) return result
    await wait(100)
  }
  throw new Error('Fulfillment timeout: ' + JSON.stringify(await task(id, token)))
}
async function create(token, mode, offset = 30, agent = false) {
  let trip
  if (agent) {
    let conversation = await request('/conversations', token, {}, 201)
    conversation = await request(`/conversations/${conversation.id}/messages`, token, {
      version: conversation.version,
      requestId: randomUUID(),
      content: `${date(offset)}至${date(offset + 2)}，从杭州到上海出差，参加客户项目验收，预算2000元，上午出发`,
    })
    assert.equal(conversation.ready, true)
    trip = await request(`/conversations/${conversation.id}/confirm`, token, {
      version: conversation.version,
    })
    const run = await request(
      `/trips/${trip.id}/agent-runs`,
      token,
      { version: trip.version, requestId: randomUUID() },
      201,
    )
    for (let i = 0; i < 100; i++) {
      const status = await request(`/agent-runs/${run.id}`, token)
      if (status.status === 'WAITING_USER') break
      assert.notEqual(status.status, 'FAILED')
      await wait(200)
    }
    await request(`/agent-runs/${run.id}/confirm`, token, {})
    trip = await request(`/trips/${trip.id}`, token)
  } else {
    trip = await request(
      '/trips',
      token,
      {
        origin: '杭州',
        destination: '上海',
        startDate: date(offset),
        endDate: date(offset + 2),
        purpose: `第四阶段独立供应商验证 ${mode}`,
        budgetCents: 200000,
        preferences: '',
      },
      201,
    )
    trip = await request(`/trips/${trip.id}/plan`, token, {
      version: trip.version,
    })
  }
  trip = await request(`/trips/${trip.id}/select`, token, {
    version: trip.version,
    planId: trip.plans[0].id,
  })
  trip = await request(`/trips/${trip.id}/submit`, token, {
    version: trip.version,
  })
  const run = await request(`/trips/${trip.id}/fulfillment`, token, {
    version: trip.version,
    mode,
  })
  assert.equal(run.status, 'WAITING_APPROVAL')
  assert.equal(
    (
      await request(`/trips/${trip.id}/fulfillment`, token, {
        version: 0,
        mode,
      })
    ).id,
    run.id,
  )
  await wait(1200)
  assert.equal((await task(trip.id, token)).status, 'WAITING_APPROVAL')
  await request(`/trips/${trip.id}/booking`, token, { version: trip.version, mode: 'NORMAL' }, 409)
  return await request(`/trips/${trip.id}`, token)
}
async function approve(trip, manager) {
  await request(`/trips/${trip.id}/approval`, manager, {
    version: trip.version,
    approved: true,
    note: '核对预算与行程，同意审批',
  })
}
async function supplierQuery(item, organizationId = 'org-partner') {
  const response = await fetch('http://127.0.0.1:8097/orders/query', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ organizationId, key: item.key }),
  })
  assert.equal(response.status, 200)
  return response.json()
}
async function main() {
  const employee = await login('employee'),
    manager = await login('manager'),
    finance = await login('finance')
  if (process.argv.includes('--verify-existing')) {
    const record = JSON.parse(await readFile(recordFile))
    for (const saved of record.cases) {
      const run = await task(saved.tripId, employee)
      assert.equal(run.status, saved.status)
      assert.deepEqual(
        run.items.map((i) => [i.key, i.orderNo, i.status]),
        saved.items,
      )
      for (const item of run.items.filter((i) => i.orderNo)) {
        const order = await supplierQuery(item)
        assert.equal(order.orderNo, item.orderNo)
      }
    }
    const download = await fetch(
      base + `/trips/${record.completedTripId}/attachments/${record.attachmentId}`,
      { headers: { Authorization: 'Bearer ' + finance } },
    )
    assert.equal(download.status, 200)
    assert.equal(Buffer.from(await download.arrayBuffer()).toString('base64'), record.receiptBase64)
    assert.equal((await request(`/trips/${record.completedTripId}`, employee)).status, 'COMPLETED')
    console.log(
      'PASS restart persistence: per-item orders, tasks, completed expense and private attachment',
    )
    return
  }
  if (process.argv.includes('--resume')) {
    const record = JSON.parse(
      await readFile(new URL('../.run/fulfillment-interrupted.json', import.meta.url)),
    )
    const run = await until(record.tripId, employee, (x) => x.status === 'SUCCEEDED')
    for (const item of record.items)
      assert.equal(run.items.find((x) => x.key === item.key).orderNo, item.orderNo)
    assert.equal(run.items.length, 3)
    for (const item of run.items) assert.equal((await supplierQuery(item)).orderNo, item.orderNo)
    console.log(
      'PASS real interruption: resumed remaining items and retained original supplier orders',
    )
    return
  }
  if (process.argv.includes('--interrupt')) {
    const trip = await create(employee, 'RESPONSE_LOST', 50)
    await approve(trip, manager)
    const run = await until(
      trip.id,
      employee,
      (x) => x.status === 'BOOKING' && x.items.some((i) => i.status === 'CONFIRMED'),
    )
    await writeFile(
      new URL('../.run/fulfillment-interrupted.json', import.meta.url),
      JSON.stringify(
        {
          tripId: trip.id,
          items: run.items.filter((i) => i.status === 'CONFIRMED'),
        },
        null,
        2,
      ),
    )
    console.log('CHECKPOINT persisted: stop and restart backend plus supplier now')
    return
  }
  const record = { cases: [] }
  let index = 0
  for (const [mode, expected] of [
    ['NORMAL', 'SUCCEEDED'],
    ['RESPONSE_LOST', 'SUCCEEDED'],
    ['HOTEL_SOLD_OUT', 'COMPENSATED'],
    ['CANCEL_FAILURE', 'MANUAL_REQUIRED'],
    ['PRICE_CHANGED', 'PRICE_CHANGED'],
    ['QUOTE_EXPIRED', 'EXPIRED'],
  ]) {
    let trip = await create(employee, mode, 30 + index++ * 3, mode === 'NORMAL')
    await approve(trip, manager)
    let run = await until(trip.id, employee, (value) => value.status === expected)
    if (mode === 'CANCEL_FAILURE') {
      await request(`/trips/${trip.id}/fulfillment/retry`, employee, {}, 403)
      await request(`/trips/${trip.id}/fulfillment/retry`, manager, {})
      run = await until(trip.id, employee, (value) => value.status === 'COMPENSATED')
    }
    if (run.status === 'COMPENSATED') {
      for (const item of run.items.filter((i) => i.orderNo))
        assert.equal((await supplierQuery(item)).status, 'CANCELLED')
      assert.notEqual((await request(`/trips/${trip.id}`, employee)).status, 'BOOKED')
    }
    if (mode === 'NORMAL') {
      const receiptNo = 'PHASE4-' + randomUUID()
      const bytes = Buffer.from(
        'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aH9sAAAAASUVORK5CYII=',
        'base64',
      )
      const form = new FormData()
      form.append('receiptNo', receiptNo)
      form.append('file', new Blob([bytes], { type: 'image/png' }), '演示凭证.png')
      const upload = await fetch(base + `/trips/${trip.id}/attachments`, {
        method: 'POST',
        headers: { Authorization: 'Bearer ' + employee },
        body: form,
      })
      assert.equal(upload.status, 200)
      const attachment = await upload.json()
      const outsider = (
        await request('/auth/login', null, {
          username: 'employee',
          organizationCode: 'demo',
          password: 'Travel@2026',
        })
      ).token
      await request(`/trips/${trip.id}/attachments/${attachment.id}`, outsider, undefined, 404)
      trip = await request(`/trips/${trip.id}`, employee)
      trip = await request(`/trips/${trip.id}/expense`, employee, {
        version: trip.version,
        items: [
          {
            category: 'TRANSPORT',
            date: trip.request.startDate,
            receiptNo,
            amountCents: 12000,
            description: '模拟去程交通费，关联上传凭证',
          },
        ],
      })
      await request(
        `/trips/${trip.id}/attachments/${attachment.id}`,
        employee,
        undefined,
        409,
        'DELETE',
      )
      trip = await request(`/trips/${trip.id}/expense/review`, finance, {
        version: trip.version,
        approved: true,
        note: '凭证与费用一致，审核归档',
      })
      assert.equal(trip.status, 'COMPLETED')
      Object.assign(record, {
        completedTripId: trip.id,
        attachmentId: attachment.id,
        receiptBase64: bytes.toString('base64'),
      })
    }
    record.cases.push({
      mode,
      tripId: trip.id,
      status: run.status,
      items: run.items.map((i) => [i.key, i.orderNo, i.status]),
    })
    console.log(`PASS ${mode}: ${run.status}`)
  }
  await writeFile(recordFile, JSON.stringify(record, null, 2))
  console.log(
    'PASS full flow: conversation, controlled planning, approval wait, independent supplier, per-item compensation, private receipt and finance review',
  )
}
main().catch((error) => {
  console.error(error)
  process.exitCode = 1
})
