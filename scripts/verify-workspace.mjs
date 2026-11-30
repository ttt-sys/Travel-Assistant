import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'

// 对现有演示记录做只读回归；登录凭据仅驻留内存，不保存会话令牌。
const base = 'http://127.0.0.1:8096/api'
async function request(path, token, body, expected = 200) {
  const response = await fetch(base + path, {
    method: body ? 'POST' : 'GET',
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    ...(body ? { body: JSON.stringify(body) } : {}),
    signal: AbortSignal.timeout(20000),
  })
  const value = await response.json()
  assert.equal(response.status, expected, `${path}: ${value.code ?? response.status}`)
  assert.match(response.headers.get('x-trace-id') ?? '', /^[a-f0-9-]{36}$/)
  return value
}
const login = async (username, organizationCode) =>
  (await request('/auth/login', null, { username, organizationCode, password: 'Travel@2026' }))
    .token
const employee = await login('employee_b', 'partner')
const other = await login('employee', 'demo')
const admin = await login('admin_b', 'partner')
const finance = await login('finance_b', 'partner')
const fixture = JSON.parse(
  (await readFile(new URL('../.run/a2a-verification.json', import.meta.url), 'utf8')).replace(
    /^\uFEFF/,
    '',
  ),
)
const tripId = fixture.tripId
const trip = await request(`/trips/${tripId}`, employee)
const tasks = await request(`/workspace/tasks?query=${tripId}`, employee)
assert.ok(tasks.records.total > 0)
assert.ok(tasks.records.items.every((task) => task.tripId === tripId))
assert.equal(tasks.records.pageSize, 25)
for (const task of tasks.records.items) {
  const route = {
    PLANNING: 'agent-runs',
    COORDINATION: 'coordination-runs',
    REMOTE_EXPENSE: 'remote-expense-runs',
    ANALYSIS: 'analysis-tasks',
  }[task.kind]
  assert.ok(route)
  const detail = await request(`/${route}/${task.id}`, employee)
  assert.equal(detail.id, task.id)
}
const completed = await request(`/workspace/tasks?state=SUCCEEDED&query=${tripId}`, employee)
assert.ok(completed.records.items.every((task) => task.status === 'SUCCEEDED'))
assert.deepEqual(completed.counts, tasks.counts)
assert.equal((await request(`/workspace/tasks?query=${tripId}`, other)).records.total, 0)
const financeTasks = await request(`/workspace/tasks?query=${tripId}`, finance)
assert.ok(
  financeTasks.records.items.every(
    (task) => !tasks.records.items.some((own) => own.id === task.id),
  ),
)
await request('/workspace/tasks', admin, undefined, 403)
await request('/workspace/trips', admin, undefined, 403)
await request('/workspace/tasks', null, undefined, 401)
await request('/workspace/tasks?state=UNRECOGNIZED', employee, undefined, 400)
const matches = await request(
  `/workspace/trips?query=${encodeURIComponent(trip.request.purpose)}`,
  employee,
)
assert.ok(matches.items.some((item) => item.id === tripId))
assert.equal((await request('/workspace/trips?query=不存在的搜索结果phase11', employee)).total, 0)
assert.equal((await request(`/trips/${tripId}`, employee)).version, trip.version)
console.log(
  '工作台真实MySQL接口验证通过：查询、任务直达、统计、角色/组织隔离、追踪号；申请版本未变化。',
)
