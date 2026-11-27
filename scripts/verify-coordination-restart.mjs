import assert from 'node:assert/strict'
import { readFile, writeFile } from 'node:fs/promises'
const base = 'http://127.0.0.1:8096/api'
const recordFile = new URL('../.run/coordination-interrupted.json', import.meta.url)
let token
async function request(path, body) {
  const response = await fetch(base + path, { method: body === undefined ? 'GET' : 'POST',
    headers: { 'Content-Type': 'application/json', ...(token ? { Authorization: `Bearer ${token}` } : {}) },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }), signal: AbortSignal.timeout(10000) })
  assert.equal(response.status, path === '/trips' && body !== undefined ? 201 : 200, path)
  return response.json()
}
token = (await request('/auth/login', { username: 'employee_b', password: 'Travel@2026', organizationCode: 'partner' })).token
if (process.argv.includes('--prepare')) {
  const date = days => new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' }).format(new Date(Date.now() + days * 86400000))
  const trip = await request('/trips', { origin: '杭州', destination: '南京', startDate: date(35), endDate: date(37), purpose: '第六阶段运行中停机恢复验收', budgetCents: 200000, preferences: '' })
  const run = await request(`/trips/${trip.id}/coordination-runs`, { version: trip.version, requestId: crypto.randomUUID(), message: '规划方案并核对差标' })
  for (let attempt = 0; attempt < 400; attempt++) {
    const current = await request(`/coordination-runs/${run.id}`)
    const plannerId = current.nodes.find(node => node.agent === 'PLANNER').plannerRunId
    if (plannerId) {
      const planner = await request(`/agent-runs/${plannerId}`)
      if (planner.completedSteps >= 2 && planner.completedSteps < 5 && planner.status === 'RUNNING') {
        await writeFile(recordFile, JSON.stringify({ runId: run.id, tripId: trip.id, plannerId,
          successfulSteps: planner.steps.filter(step => step.status === 'SUCCEEDED'), nodeIds: current.nodes.map(node => node.id) }, null, 2))
        console.log('READY: running coordination and successful tool checkpoints recorded; stop backend immediately')
        process.exit(0)
      }
    }
    await new Promise(resolve => setTimeout(resolve, 15))
  }
  throw new Error('No partial checkpoint observed; do not claim interrupted execution')
} else {
  const record = JSON.parse(await readFile(recordFile, 'utf8'))
  let run
  for (let attempt = 0; attempt < 180; attempt++) {
    run = await request(`/coordination-runs/${record.runId}`)
    if (!['RUNNING', 'QUEUED'].includes(run.status)) break
    await new Promise(resolve => setTimeout(resolve, 250))
  }
  assert.equal(run.status, 'WAITING_USER', JSON.stringify(run))
  assert.deepEqual(run.nodes.map(node => node.id), record.nodeIds)
  const planner = await request(`/agent-runs/${record.plannerId}`)
  assert.equal(planner.completedSteps, 5)
  for (const step of record.successfulSteps) assert.deepEqual(planner.steps.find(current => current.sequence === step.sequence), step)
  assert.equal((await request(`/trips/${record.tripId}`)).plans.length, 0)
  console.log('PASS: interrupted parent/child run resumed with identical node IDs and retained successful checkpoints; no automatic candidate save')
}
