import { test } from 'node:test'
import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { generateReport } from './report.mjs'

const input = (kind = 'BUDGET_COMPARISON') => ({
  executionId: randomUUID(),
  snapshot: {
    kind,
    budgetCents: 10000,
    entries: [
      { label: '经济方案', amountCents: 8000 },
      { label: '舒适方案', amountCents: 12000 },
    ],
  },
})
test('预算方案独立比较，不累计多方案费用', () => {
  assert.deepEqual(
    generateReport(input()).rows.map((row) => row.remainingCents),
    [2000, -2000],
  )
})
test('费用分类累计扣减预算，保留负余额', () => {
  assert.deepEqual(
    generateReport(input('EXPENSE_SUMMARY')).rows.map((row) => row.remainingCents),
    [2000, -10000],
  )
})
test('拒绝非整数、负数和超过范围的金额', () => {
  for (const amount of [NaN, Infinity, -1, 1.1, 300000001]) {
    const request = input()
    request.snapshot.entries[0].amountCents = amount
    assert.throws(() => generateReport(request), /INVALID_ENTRY/)
  }
})
test('拒绝未知模板、超量明细和长文本', () => {
  assert.throws(() => generateReport(input('SHELL')), /INVALID_INPUT/)
  const request = input()
  request.snapshot.entries = Array(31).fill({ label: 'x', amountCents: 1 })
  assert.throws(() => generateReport(request), /INVALID_INPUT/)
  request.snapshot.entries = [{ label: 'x'.repeat(201), amountCents: 1 }]
  assert.throws(() => generateReport(request), /INVALID_ENTRY/)
})
test('输入中的命令文本只能作为字符串进入报表', () => {
  const request = input()
  request.snapshot.entries[0].label = '$(curl example.com); ../../secret'
  assert.equal(generateReport(request).rows[0].label, request.snapshot.entries[0].label)
})
