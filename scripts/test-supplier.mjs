import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
const base = 'http://127.0.0.1:8097'
const organizationId = 'test-' + randomUUID()
async function call(path, body, status = 200) {
  const response = await fetch(base + path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
    signal: AbortSignal.timeout(5000),
  })
  const data = await response.json()
  assert.equal(response.status, status, JSON.stringify(data))
  return data
}
const input = {
  organizationId,
  request: {
    origin: '杭州',
    destination: '上海',
    startDate: '2027-07-01',
    endDate: '2027-07-03',
  },
  offers: [
    { id: 'rail-0-out', kind: 'TRANSPORT' },
    { id: 'rail-0-back', kind: 'TRANSPORT' },
    { id: 'hotel-0', kind: 'HOTEL' },
  ],
  mode: 'NORMAL',
  legacy: false,
}
async function main() {
  const quote = (await call('/quotes', input)).quotes[0]
  assert.equal(quote.amountCents, 12000)
  const key = randomUUID()
  const first = await call('/orders/create', {
    organizationId,
    key,
    quoteId: quote.quoteId,
  })
  assert.deepEqual(
    await call('/orders/create', {
      organizationId,
      key,
      quoteId: quote.quoteId,
    }),
    first,
  )
  const another = (await call('/quotes', input)).quotes[0]
  await call('/orders/create', { organizationId, key, quoteId: another.quoteId }, 409)
  assert.equal(
    (await call('/orders/query', { organizationId: 'unrelated', key })).status,
    'NOT_FOUND',
  )
  await call(
    '/orders/create',
    { organizationId: 'unrelated', key: randomUUID(), quoteId: quote.quoteId },
    404,
  )
  const keys = [key]
  // Fixed capacity belongs to product/date, so use a new date for repeatable isolation.
  input.request.startDate = '2027-08-' + String(1 + Math.floor(Math.random() * 20)).padStart(2, '0')
  input.request.endDate = input.request.startDate
  input.offers = input.offers.slice(0, 2)
  const inventoryQuote = (await call('/quotes', input)).quotes[0]
  const available = inventoryQuote.available
  for (let i = 0; i <= available; i++) {
    const orderKey = randomUUID()
    keys.push(orderKey)
    const order = await call('/orders/create', {
      organizationId,
      key: orderKey,
      quoteId: inventoryQuote.quoteId,
    })
    assert.equal(order.status, i < available ? 'CONFIRMED' : 'REJECTED')
  }
  assert.equal((await call('/quotes', input)).quotes[0].available, 0)
  if (available > 0) {
    await call('/orders/cancel', { organizationId, key: keys[1] })
    assert.equal((await call('/quotes', input)).quotes[0].available, 1)
    await call('/orders/cancel', { organizationId, key: keys[1] })
    assert.equal((await call('/quotes', input)).quotes[0].available, 1)
  }
  const expired = (await call('/quotes', { ...input, mode: 'QUOTE_EXPIRED' })).quotes[0]
  assert.equal(
    (
      await call('/orders/create', {
        organizationId,
        key: randomUUID(),
        quoteId: expired.quoteId,
      })
    ).status,
    'REJECTED',
  )
  for (const orderKey of keys) await call('/orders/cancel', { organizationId, key: orderKey })
  console.log(
    'PASS supplier: durable idempotency, conflicting key, organization isolation, inventory exhaustion, cancellation release and expired quotes',
  )
}
main().catch((error) => {
  console.error(error)
  process.exitCode = 1
})
