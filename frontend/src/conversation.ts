import type { TripInput } from './types'

export type Draft = { [K in keyof TripInput]: TripInput[K] | null }
export interface DraftIssue {
  field: string
  message: string
}
export interface DraftChange {
  field: string
  label: string
  before: string
  after: string
}
export interface ConversationTurn {
  sequence: number
  requestId: string
  userContent: string
  reply: string
  mode: 'DEMO' | 'LIVE' | 'MANUAL'
  model: string | null
  usage: { promptTokens: number | null; completionTokens: number | null } | null
  changes: DraftChange[]
  at: string
}
export interface Conversation {
  id: string
  version: number
  draft: Draft
  tripId: string | null
  createdAt: string
  updatedAt: string
  turns: ConversationTurn[]
  issues: DraftIssue[]
  ready: boolean
}
export interface ConversationSummary {
  id: string
  version: number
  title: string
  tripId: string | null
  updatedAt: string
}
export interface MessageInput {
  version: number
  requestId: string
  content: string
}
export const departureNames = { ANY: '时段不限', MORNING: '上午出发', AFTERNOON: '下午出发' }
export const priceNames = { BALANCED: '比较全部方案', LOWEST: '只看最低价方案' }
export function changeValue(change: DraftChange, value: string) {
  if (value === '未填写') return value
  if (change.field === 'budgetCents') return `¥${(Number(value) / 100).toFixed(2)}`
  if (change.field === 'departurePeriod' && value in departureNames)
    return departureNames[value as keyof typeof departureNames]
  if (change.field === 'pricePreference' && value in priceNames)
    return priceNames[value as keyof typeof priceNames]
  return value
}
