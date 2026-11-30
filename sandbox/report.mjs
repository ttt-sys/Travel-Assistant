/** 可信固定模板，纯整数运算；此模块不读文件、不访问网络，也不执行输入中的代码。 */
export function generateReport({ executionId, snapshot }) {
  if (!/^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(executionId))
    throw new Error('INVALID_EXECUTION')
  const { kind, budgetCents, entries } = snapshot ?? {}
  if (
    !['BUDGET_COMPARISON', 'EXPENSE_SUMMARY'].includes(kind) ||
    !Number.isSafeInteger(budgetCents) ||
    budgetCents < 100 ||
    budgetCents > 10000000 ||
    !Array.isArray(entries) ||
    entries.length < 1 ||
    entries.length > 30
  )
    throw new Error('INVALID_INPUT')
  let spent = 0
  const rows = entries.map(({ label, amountCents }) => {
    if (
      typeof label !== 'string' ||
      label.length > 200 ||
      !Number.isSafeInteger(amountCents) ||
      amountCents < 0 ||
      amountCents > 300000000
    )
      throw new Error('INVALID_ENTRY')
    spent = kind === 'EXPENSE_SUMMARY' ? spent + amountCents : amountCents
    return { label, amountCents, remainingCents: budgetCents - spent }
  })
  return { executionId, rows }
}
