import http from 'node:http'
import { readFileSync, writeFileSync, renameSync, mkdirSync, existsSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { randomUUID } from 'node:crypto'

// Independent, loopback-only demo supplier. Every mutation is persisted before replying.
const file = resolve(process.env.SUPPLIER_DATA || '../.run/supplier-state.json')
mkdirSync(dirname(file), { recursive: true })
let state = existsSync(file) ? JSON.parse(readFileSync(file, 'utf8')) : { quotes: {}, orders: {} }
let committedStateJson = JSON.stringify(state)
const save = () => {
  try {
    const nextStateJson = JSON.stringify(state)
    writeFileSync(file + '.tmp', nextStateJson, { flush: true })
    renameSync(file + '.tmp', file)
    committedStateJson = nextStateJson
  } catch (error) {
    // A failed durable write must not remain visible as a successful in-memory order.
    state = JSON.parse(committedStateJson)
    throw error
  }
}
const validKey = (key) => typeof key === 'string' && /^[a-zA-Z0-9:-]{1,180}$/.test(key)
function fail(status, message) {
  throw Object.assign(new Error(message), { status })
}
function reply(res, status, value) {
  res.writeHead(status, { 'Content-Type': 'application/json' })
  res.end(JSON.stringify(value))
}
function used(product) {
  return Object.values(state.orders).filter(
    (o) => o.product === product && o.status === 'CONFIRMED',
  ).length
}
function quote(input) {
  const { organizationId, request, offers, mode, legacy } = input
  if (!validKey(organizationId) || !Array.isArray(offers) || offers.length < 2 || offers.length > 3)
    fail(400, 'Invalid quote request')
  const days = (Date.parse(request.endDate) - Date.parse(request.startDate)) / 86400000
  if (!Number.isInteger(days) || days < 0 || days > 14) fail(400, 'Invalid dates')
  const nearby =
    ['杭州', '上海', '南京'].includes(request.origin) &&
    ['杭州', '上海', '南京'].includes(request.destination)
  return offers.map((offer) => {
    let unit, quantity
    if (offer.kind === 'TRANSPORT') {
      const flight = !legacy && /^flight-([012])-(?:out|back)$/.exec(offer.id)
      const rail = legacy
        ? /^rail-(?:out|back)-([01])$/.exec(offer.id)
        : /^rail-([012])-(?:out|back)$/.exec(offer.id)
      const match = flight || rail
      if (!match) fail(400, 'Unsupported transport')
      // 供应商独立核价，只识别三档模拟经济舱产品，不接受客户端传入的价格。
      unit =
        (nearby ? 12000 : 58000) + (flight ? 45000 : 0) + (legacy ? 0 : Number(match[1]) * 1500)
      quantity = 1
    } else {
      const match = /^hotel-([012])$/.exec(offer.id)
      if (offer.kind !== 'HOTEL' || !match || days === 0) fail(400, 'Unsupported hotel')
      unit = 28800 + Number(match[1]) * (legacy ? 10000 : 5000)
      quantity = days
    }
    const product = [
      request.origin,
      request.destination,
      request.startDate,
      request.endDate,
      offer.id,
      legacy,
    ].join('|')
    const q = {
      quoteId: randomUUID(),
      offerId: offer.id,
      kind: offer.kind,
      amountCents: unit * quantity + (mode === 'PRICE_CHANGED' ? 1000 : 0),
      expiresAtMs: Date.now() + (mode === 'QUOTE_EXPIRED' ? -1 : 600000),
      available: Math.max(0, 20 - used(product)),
    }
    state.quotes[q.quoteId] = { ...q, organizationId, product, mode }
    return q
  })
}

const server = http.createServer(async (req, res) => {
  try {
    if (req.method === 'GET' && req.url === '/health')
      return reply(res, 200, { status: 'UP', mode: 'SIMULATED' })
    const chunks = []
    let size = 0
    for await (const chunk of req) {
      size += chunk.length
      if (size > 32768) fail(413, 'Request too large')
      chunks.push(chunk)
    }
    let input
    try {
      input = JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}')
    } catch {
      fail(400, 'Invalid JSON')
    }
    if (req.method !== 'POST') return reply(res, 404, { message: 'Not found' })
    if (req.url === '/quotes') {
      const quotes = quote(input)
      save()
      return reply(res, 200, { quotes })
    }
    if (!validKey(input.key) || !validKey(input.organizationId)) fail(400, 'Invalid order key')
    const key = input.organizationId + ':' + input.key
    let order = state.orders[key]
    if (req.url === '/orders/query')
      return reply(
        res,
        200,
        order || {
          key: input.key,
          status: 'NOT_FOUND',
          orderNo: null,
          amountCents: 0,
        },
      )
    if (req.url === '/orders/cancel') {
      if (!order)
        return reply(res, 200, {
          key: input.key,
          status: 'NOT_FOUND',
          orderNo: null,
          amountCents: 0,
        })
      if (order.status === 'CONFIRMED') {
        if (order.mode === 'CANCEL_FAILURE' && !input.operatorRetry)
          return reply(res, 200, { ...order, status: 'CANCEL_REJECTED' })
        order.status = 'CANCELLED'
        save()
      }
      return reply(res, 200, order)
    }
    if (req.url !== '/orders/create') return reply(res, 404, { message: 'Not found' })
    if (order) {
      if (order.quoteId !== input.quoteId) fail(409, 'Idempotency conflict')
      return reply(res, 200, order)
    }
    const q = state.quotes[input.quoteId]
    if (!q || q.organizationId !== input.organizationId) fail(404, 'Quote not found')
    const failed =
      q.expiresAtMs <= Date.now() ||
      used(q.product) >= 20 ||
      ((q.mode === 'HOTEL_SOLD_OUT' || q.mode === 'CANCEL_FAILURE') && q.kind === 'HOTEL')
    order = {
      key: input.key,
      quoteId: q.quoteId,
      orderNo: failed ? null : 'SIM-' + randomUUID(),
      amountCents: q.amountCents,
      status: failed ? 'REJECTED' : 'CONFIRMED',
      product: q.product,
      mode: q.mode,
    }
    state.orders[key] = order
    save()
    // A real lost response after the durable side effect, not a fabricated backend flag.
    if (!failed && q.mode === 'RESPONSE_LOST') {
      req.socket.destroy()
      return
    }
    return reply(res, 200, order)
  } catch (error) {
    reply(res, error.status || 500, {
      message: error.status ? error.message : 'Supplier error',
    })
  }
})
server.listen(Number(process.env.SUPPLIER_PORT || 8097), '127.0.0.1', () =>
  console.log('Simulated supplier ready'),
)
