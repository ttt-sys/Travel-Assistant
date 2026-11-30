import assert from 'node:assert/strict'
import { createHash, createHmac, randomUUID } from 'node:crypto'
import { readFile, writeFile } from 'node:fs/promises'

// 只操作本机演示服务；记录任务ID，不保存登录令牌或服务密钥。
const base = 'http://127.0.0.1:8096/api'
const remote = 'http://127.0.0.1:8101'
const recordFile = new URL('../.run/a2a-verification.json', import.meta.url)
const jsonFile = async (url) => JSON.parse((await readFile(url, 'utf8')).replace(/^\uFEFF/, ''))
async function request(path, token, body, expected = 200) {
  const response = await fetch(base + path, {
    method: body === undefined ? 'GET' : 'POST',
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    signal: AbortSignal.timeout(20000),
  })
  const value = await response.json()
  assert.equal(response.status, expected, `${path}: ${JSON.stringify(value)}`)
  return value
}
const login = async (username, organizationCode = 'partner') =>
  request('/auth/login', null, { username, organizationCode, password: 'Travel@2026' })
const employee = await login('employee_b')
const settings = await jsonFile(new URL('../.run/a2a-local.json', import.meta.url))
const hash = (value) => createHash('sha256').update(value).digest('hex')
async function rpc(method, params, scope = employee.user, expected = 200, tamper = false) {
  const envelope = { jsonrpc: '2.0', id: randomUUID(), method, params }
  const body = JSON.stringify(envelope)
  const timestamp = String(Date.now())
  const signature = createHmac('sha256', settings.signingKey)
    .update(`${scope.organizationId}\n${scope.id}\n${timestamp}\n${hash(body)}`)
    .digest('hex')
  const response = await fetch(remote + '/a2a', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'A2A-Version': '0.3',
      Authorization: `Bearer ${settings.serviceToken}`,
      'X-Travel-Organization': scope.organizationId,
      'X-Travel-Owner': scope.id,
      'X-Travel-Timestamp': timestamp,
      'X-Travel-Signature': signature,
    },
    body: body + (tamper ? ' ' : ''),
    signal: AbortSignal.timeout(5000),
  })
  assert.equal(response.status, expected)
  const value = await response.json()
  if (expected === 200) assert.equal(value.id, envelope.id)
  return value
}
async function until(path, statuses, token = employee.token) {
  for (let attempt = 0; attempt < 100; attempt++) {
    const value = await request(path, token)
    if (statuses.includes(value.status)) return value
    assert.ok(
      !['FAILED', 'CANCELLED', 'WAITING_RETRY'].includes(value.status),
      JSON.stringify(value),
    )
    await new Promise((resolve) => setTimeout(resolve, 300))
  }
  throw new Error(`Timeout: ${path}`)
}
const save = (record) => writeFile(recordFile, JSON.stringify(record, null, 2) + '\n')
const start = (trip) =>
  request(`/trips/${trip.id}/remote-expense-runs`, employee.token, {
    requestId: randomUUID(),
    version: trip.version,
  })
const getRun = (id) => request(`/remote-expense-runs/${id}`, employee.token)
async function artifact(task, token = employee.token) {
  const response = await fetch(base + `/remote-expense-runs/${task.id}/download`, {
    headers: { Authorization: `Bearer ${token}` },
    signal: AbortSignal.timeout(5000),
  })
  assert.equal(response.status, 200)
  assert.equal(response.headers.get('cache-control'), 'no-store')
  assert.match(response.headers.get('content-disposition'), /attachment/)
  const bytes = await response.text()
  assert.deepEqual(JSON.parse(bytes), task.result)
  return hash(bytes)
}
if (process.argv.includes('--probe-idle')) {
  assert.equal((await request('/a2a/expense/discover', employee.token)).protocolVersion, '0.3.0')
  console.log('PASS initial discovery; leaving A2A transport idle for 70 seconds')
  for (let interval = 0; interval < 2; interval++) {
    await new Promise((resolve) => setTimeout(resolve, 35000))
  }
  assert.equal((await request('/a2a/expense/discover', employee.token)).protocolVersion, '0.3.0')
  console.log('PASS first discovery after 70 seconds idle, without request replay')
} else if (process.argv.includes('--verify-existing')) {
  const record = await jsonFile(recordFile)
  for (const item of [record.completed, record.pending].filter(Boolean)) {
    const task = await getRun(item.id)
    assert.equal(task.status, 'SUCCEEDED')
    assert.equal(task.remoteTaskId, item.remoteTaskId)
    assert.equal(await artifact(task), item.artifactHash)
    const remoteTask = (await rpc('tasks/get', { id: task.remoteTaskId })).result
    assert.equal(remoteTask.status.state, 'completed')
  }
  const root = await request(`/coordination-runs/${record.rootId}`, employee.token)
  assert.equal(root.status, 'SUCCEEDED')
  assert.equal(root.nodes.find((node) => node.remoteRunId).remoteRunId, record.completed.id)
  const trip = await request(`/trips/${record.tripId}`, employee.token)
  assert.equal(trip.version, record.tripVersion)
  assert.equal(trip.status, 'COMPLETED')
  console.log(
    'PASS restart retained local/remote IDs, supervisor association, result bytes and business version',
  )
} else if (process.argv.includes('--prepare-pending')) {
  const record = await jsonFile(recordFile)
  const trip = await request(`/trips/${record.tripId}`, employee.token)
  const task = await until(`/remote-expense-runs/${(await start(trip)).id}`, ['REMOTE_RUNNING'])
  assert.ok(task.remoteTaskId)
  assert.equal(
    (await rpc('tasks/get', { id: task.remoteTaskId })).result.status.state,
    'submitted',
    'Start expense-agent with -PauseWorker before this check',
  )
  record.pending = { id: task.id, remoteTaskId: task.remoteTaskId }
  await save(record)
  console.log('PASS persisted remote receipt before process interruption')
} else if (process.argv.includes('--assert-offline')) {
  const record = await jsonFile(recordFile)
  const task = await until(`/remote-expense-runs/${record.pending.id}`, ['WAITING_RETRY'])
  assert.equal(task.remoteTaskId, record.pending.remoteTaskId)
  assert.equal(task.errorCode, 'A2A_UNAVAILABLE')
  assert.equal((await request('/health')).status, 'UP')
  console.log(
    'PASS stopped remote service produces explicit recoverable failure; main service remains healthy',
  )
} else if (process.argv.includes('--resume')) {
  const record = await jsonFile(recordFile)
  const before = await getRun(record.pending.id)
  await request(`/remote-expense-runs/${record.pending.id}/resume`, employee.token, {})
  const task = await until(`/remote-expense-runs/${record.pending.id}`, ['SUCCEEDED'])
  assert.equal(task.remoteTaskId, record.pending.remoteTaskId)
  assert.equal(task.recoveryCount, before.recoveryCount + 1)
  record.pending.artifactHash = await artifact(task)
  await save(record)
  console.log('PASS recovery queried original remote task and downloaded verified artifact')
} else {
  const prior = await jsonFile(new URL('../.run/capability-verification.json', import.meta.url))
  const trip = await request(`/trips/${prior.tripId}`, employee.token)
  assert.equal(trip.status, 'COMPLETED')
  assert.equal((await request('/a2a/expense/config', employee.token)).configured, true)
  const card = await request('/a2a/expense/discover', employee.token)
  assert.equal(card.protocolVersion, '0.3.0')
  assert.equal(card.skills[0].id, 'expense.review')
  const root = await request(`/trips/${trip.id}/coordination-runs`, employee.token, {
    version: trip.version,
    requestId: randomUUID(),
    message: '帮我核对报销材料',
  })
  const finished = await until(`/coordination-runs/${root.id}`, ['SUCCEEDED'])
  const child = await getRun(finished.nodes.find((node) => node.remoteRunId).remoteRunId)
  assert.equal(child.status, 'SUCCEEDED')
  assert.equal(child.result.totalCents, trip.expense.totalCents)
  assert.deepEqual(child.result.findings, [])
  const digest = await artifact(child)
  const original = await request(`/trips/${trip.id}`, employee.token)
  assert.deepEqual(original, trip, 'Analysis must not change archived business facts')
  const outsider = await login('employee', 'demo')
  const finance = await login('finance_b')
  for (const identity of [outsider, finance]) {
    await request(`/remote-expense-runs/${child.id}`, identity.token, undefined, 404)
    await request(`/remote-expense-runs/${child.id}/cancel`, identity.token, {}, 404)
    await request(`/remote-expense-runs/${child.id}/resume`, identity.token, {}, 404)
    await request(`/remote-expense-runs/${child.id}/download`, identity.token, undefined, 404)
  }
  const ownFinance = await request(`/trips/${trip.id}/remote-expense-runs`, finance.token, {
    requestId: randomUUID(),
    version: trip.version,
  })
  await until(`/remote-expense-runs/${ownFinance.id}`, ['SUCCEEDED'], finance.token)
  const snapshot = {
    tripId: trip.id,
    tripVersion: trip.version,
    booked: true,
    budgetCents: 10000,
    lines: [],
    receiptRefs: [],
  }
  const message = {
    message: {
      kind: 'message',
      role: 'user',
      messageId: randomUUID(),
      parts: [{ kind: 'data', data: snapshot }],
    },
    configuration: { blocking: false },
  }
  const first = (await rpc('message/send', message)).result
  assert.ok(first.id)
  assert.equal((await rpc('message/send', message)).result.id, first.id)
  assert.equal(
    (await rpc('tasks/get', { id: first.id }, { ...employee.user, organizationId: 'org-demo' }))
      .error.code,
    -32001,
  )
  await rpc('message/send', message, employee.user, 401, true)
  message.message.parts[0].data.budgetCents = 20000
  assert.equal((await rpc('message/send', message)).error.code, -32602)
  const requestId = randomUUID()
  const direct = await request(`/trips/${trip.id}/remote-expense-runs`, employee.token, {
    requestId,
    version: trip.version,
  })
  assert.equal(
    (
      await request(`/trips/${trip.id}/remote-expense-runs`, employee.token, {
        requestId,
        version: trip.version,
      })
    ).id,
    direct.id,
  )
  await until(`/remote-expense-runs/${direct.id}`, ['SUCCEEDED'])
  await save({
    tripId: trip.id,
    tripVersion: trip.version,
    rootId: root.id,
    completed: { id: child.id, remoteTaskId: child.remoteTaskId, artifactHash: digest },
  })
  console.log(
    'PASS two Java services: discovery, supervisor delegation, signed JSON-RPC, polling, artifacts, replay, isolation, tamper rejection and unchanged expense archive',
  )
}
