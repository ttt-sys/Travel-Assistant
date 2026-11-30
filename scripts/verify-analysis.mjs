import assert from 'node:assert/strict'
import { readFile, writeFile } from 'node:fs/promises'
const base = 'http://127.0.0.1:8096/api'
let token
async function request(path, method = 'GET', body, status = 200) {
  const response = await fetch(base + path, {
    method,
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    ...(body ? { body: JSON.stringify(body) } : {}),
    signal: AbortSignal.timeout(15000),
  })
  const result = await response.json()
  assert.equal(response.status, status, `${path}: ${JSON.stringify(result)}`)
  return result
}
async function login(username = 'employee_b', organizationCode = 'partner') {
  token = (
    await request('/auth/login', 'POST', { username, password: 'Travel@2026', organizationCode })
  ).token
}
await login()
const recordFile = new URL('../.run/analysis-verification.json', import.meta.url)
if (process.argv.includes('--verify-existing')) {
  const saved = JSON.parse(await readFile(recordFile, 'utf8'))
  const task = await request(`/analysis-tasks/${saved.taskId}`)
  assert.equal(task.status, 'SUCCEEDED')
  assert.deepEqual(await request(`/analysis-tasks/${task.id}/report`), saved.report)
  console.log('PASS: 已保存报表跨应用重启保持一致')
} else if (process.argv.includes('--container')) {
  assert.equal((await request('/analysis/config')).configured, true)
  // 复用已完成机票演示单，只生成只读报表，不创建或修改订单。
  const previous = JSON.parse(
    await readFile(new URL('../.run/capability-verification.json', import.meta.url), 'utf8'),
  )
  const trip = await request(`/trips/${previous.tripId}`)
  for (const kind of ['BUDGET_COMPARISON', 'EXPENSE_SUMMARY']) {
    let task = await request(`/trips/${trip.id}/analysis-tasks`, 'POST', {
      requestId: crypto.randomUUID(),
      version: trip.version,
      kind,
    })
    const end = Date.now() + 45000
    while (['QUEUED', 'RUNNING'].includes(task.status) && Date.now() < end) {
      await new Promise((resolve) => setTimeout(resolve, 500))
      task = await request(`/analysis-tasks/${task.id}`)
    }
    assert.equal(task.status, 'SUCCEEDED', JSON.stringify(task))
    const report = await request(`/analysis-tasks/${task.id}/report`)
    assert.ok(report.rows.length > 0)
    const csv = await fetch(`${base}/analysis-tasks/${task.id}/download`, {
      headers: { Authorization: `Bearer ${token}` },
      signal: AbortSignal.timeout(5000),
    })
    assert.equal(csv.status, 200)
    assert.match(await csv.text(), /金额（分）/)
    await writeFile(recordFile, JSON.stringify({ taskId: task.id, report }, null, 2))
    await login('colleague', 'demo')
    await request(`/analysis-tasks/${task.id}/download`, 'GET', undefined, 404)
    await login('manager_b', 'partner')
    await request(`/analysis-tasks/${task.id}/report`, 'GET', undefined, 403)
    await login()
  }
  assert.equal((await request(`/trips/${trip.id}`)).version, trip.version)
  console.log('PASS: 两类容器报表、授权下载、跨组织/越权角色拒绝、业务版本不变')
} else {
  assert.equal((await request('/analysis/config')).configured, false)
  const trips = await request('/trips')
  assert.ok(trips.length > 0, '需要已有本人员工申请')
  const trip = trips[0]
  const before = await request(`/trips/${trip.id}/analysis-tasks`)
  const rejected = await request(
    `/trips/${trip.id}/analysis-tasks`,
    'POST',
    { requestId: crypto.randomUUID(), version: trip.version, kind: 'BUDGET_COMPARISON' },
    503,
  )
  assert.equal(rejected.code, 'SANDBOX_NOT_CONFIGURED')
  assert.deepEqual(await request(`/trips/${trip.id}/analysis-tasks`), before)
  token = undefined
  await request('/analysis/config', 'GET', undefined, 401)
  console.log('PASS: 未配置沙箱明确拒绝生成、未新增任务、未认证请求拒绝；没有执行容器验收')
}
