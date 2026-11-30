const assert = require('node:assert/strict')
const fs = require('node:fs')
const vm = require('node:vm')
const path = require('node:path')
const ts = require('../frontend/node_modules/typescript')
const sourceRoot = path.join(__dirname, '../frontend/src')
const stored = new Map([['travel-token', 'local-test-token']])
const user = { value: { id: 'employee-test', organizationId: 'org-test' } }
class ApiError extends Error {
  constructor(code, message, status) {
    super(message)
    this.code = code
    this.status = status
  }
}
let respond
const fetch = async (url, options) => {
  assert.ok(!url.includes('local-test-token'))
  assert.equal(options.headers.Authorization, 'Bearer local-test-token')
  return respond()
}
const sessionStorage = {
  getItem: (key) => stored.get(key) ?? null,
  setItem: (key, value) => stored.set(key, value),
  removeItem: (key) => stored.delete(key),
}
function loadSource(filename, dependencies, extra = {}) {
  const source = fs.readFileSync(path.join(sourceRoot, filename), 'utf8')
  const compiled = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText
  const exports = {}
  vm.runInNewContext(
    compiled,
    {
      exports,
      require: (name) => {
        if (!(name in dependencies)) throw new Error(`Unexpected dependency ${name}`)
        return dependencies[name]
      },
      fetch,
      sessionStorage,
      AbortSignal,
      Error,
      TextDecoder,
      console,
      ...extra,
    },
    { filename },
  )
  return exports
}
const helpers = loadSource('agent-run.ts', { './api': { ApiError, user } })
const event = {
  sequence: 1,
  type: 'QUEUED',
  message: '任务已加入队列',
  status: 'QUEUED',
  at: '2026-11-25T06:00:00Z',
}
const frame = `id: 1\r\nevent: run\r\ndata: ${JSON.stringify(event)}\r\n\r\n`
const signal = new AbortController().signal
function byteStream(text) {
  const bytes = new TextEncoder().encode(text)
  return new Response(
    new ReadableStream({
      start(controller) {
        for (const byte of bytes) controller.enqueue(Uint8Array.of(byte))
        controller.close()
      },
    }),
    { headers: { 'Content-Type': 'text/event-stream' } },
  )
}
async function main() {
  respond = () => byteStream(`: heartbeat\r\n\r\n${frame}`)
  const received = []
  await helpers.streamRunEvents('run-test', 0, signal, (value) => received.push(value))
  assert.equal(received.length, 1)
  assert.equal(received[0].message, event.message)
  console.log('PASS: byte-split UTF-8/CRLF frames and heartbeat preserve event data')

  respond = () => byteStream(frame.replace('id: 1', 'id: 2'))
  await assert.rejects(() => helpers.streamRunEvents('run-test', 0, signal, () => {}), /格式/)
  console.log('PASS: mismatched SSE id is rejected')

  respond = () => byteStream(frame.slice(0, -4))
  await assert.rejects(() => helpers.streamRunEvents('run-test', 0, signal, () => {}), /中断/)
  console.log('PASS: incomplete last event is not accepted as completion')

  respond = () =>
    byteStream(
      'event: error\ndata: {"code":"FORBIDDEN","message":"当前任务不可见","status":403}\n\n',
    )
  await assert.rejects(
    () => helpers.streamRunEvents('run-test', 0, signal, () => {}),
    (failure) => failure.status === 403,
  )
  console.log('PASS: authorization error inside an open SSE stream is not discarded')

  respond = () =>
    new Response(JSON.stringify({ code: 'UNAUTHENTICATED', message: '请重新登录' }), {
      status: 401,
      headers: { 'Content-Type': 'application/json' },
    })
  await assert.rejects(
    () => helpers.streamRunEvents('run-test', 0, signal, () => {}),
    (failure) => failure.status === 401,
  )
  assert.equal(stored.get('travel-token'), undefined)
  assert.equal(user.value, null)
  console.log('PASS: unauthorized event stream clears session and rejects')

  let saved = false
  const completed = {
    id: 'run-test',
    status: 'SUCCEEDED',
    lastEventSequence: 14,
    createdAt: event.at,
  }
  const location = {
    selectedId: { value: '' },
    remember(id) {
      this.selectedId.value = id ?? ''
    },
  }
  let routeWatcher
  let apiResponse = async () => completed
  const composable = loadSource(
    'useAgentRun.ts',
    {
      vue: {
        ref: (value) => ({ value }),
        computed: (read) => ({
          get value() {
            return read()
          },
        }),
        watch: (source, callback) => {
          if (source === location.selectedId) routeWatcher = callback
        },
        onBeforeUnmount: () => {},
      },
      './api': { api: (...args) => apiResponse(...args), ApiError, user },
      './task-location': { useTaskLocation: () => location },
      './agent-run': {
        isRunActive: helpers.isRunActive,
        streamRunEvents: () => new Promise(() => {}),
      },
    },
    {
      AbortController,
      window: { setTimeout: () => 0, clearTimeout: () => {} },
    },
  )
  const state = composable.useAgentRun(
    { tripId: 'trip-test', tripVersion: 0, canPlan: true },
    () => {
      saved = true
    },
  )
  state.run.value = {
    id: 'run-test',
    status: 'WAITING_USER',
    lastEventSequence: 12,
    createdAt: event.at,
  }
  await state.act('confirm')
  assert.equal(state.busy.value, '')
  assert.equal(state.run.value.status, 'SUCCEEDED')
  assert.equal(saved, true)
  console.log('PASS: confirmed save releases busy state before reconnect and notifies parent')

  const historical = { ...completed, id: 'historical-run', tripId: 'trip-test' }
  location.selectedId.value = historical.id
  apiResponse = async (url) => (url.startsWith('/trips/') ? [] : historical)
  routeWatcher(historical.id)
  await state.loadRuns()
  assert.equal(state.run.value.id, historical.id)
  assert.equal(state.runs.value[0].id, historical.id)
  console.log('PASS: route selection reads a historical task outside the recent list')

  location.selectedId.value = 'foreign-run'
  apiResponse = async (url) =>
    url.startsWith('/trips/') ? [] : { ...historical, id: 'foreign-run', tripId: 'different-trip' }
  routeWatcher('foreign-run')
  await state.loadRuns()
  assert.equal(state.run.value, null)
  assert.match(state.error.value, /不属于当前申请/)
  console.log('PASS: foreign-trip route selection does not retain the previous task')

  location.selectedId.value = 'missing-run'
  apiResponse = async (url) => {
    if (url.startsWith('/trips/')) return []
    throw new ApiError('NOT_FOUND', '任务不存在或不可见', 404)
  }
  routeWatcher('missing-run')
  await state.loadRuns()
  assert.equal(state.run.value, null)
  assert.match(state.error.value, /不可见/)
  console.log('PASS: missing route selection keeps an explicit error with no stale task')
}
main().catch((error) => {
  console.error(error)
  process.exitCode = 1
})
