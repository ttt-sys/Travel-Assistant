import type { Plan, Status, TripInput } from './types'
import type { Citation } from './knowledge'
export type CoordinationState =
  | 'QUEUED'
  | 'RUNNING'
  | 'WAITING_CONFIRMATION'
  | 'WAITING_USER'
  | 'SUCCEEDED'
  | 'FAILED'
  | 'CANCELLED'
export interface CoordinationNode {
  id: string
  parentId: string | null
  agent: 'SUPERVISOR' | 'PLANNER' | 'APPROVAL_ASSISTANT' | 'EXPENSE_ASSISTANT'
  title: string
  dependsOn: string[]
  tools: string[]
  status: CoordinationState
  attempts: number
  maxAttempts: number
  timeoutMillis: number
  maxToolSteps: number
  modelCalls: number
  costCents: number
  plannerRunId: string | null
  remoteRunId?: string | null
  errorCode: string | null
  output: {
    summary: string
    findings: { code: string; message: string }[]
    sources: Citation[]
    receiptNumbers: string[]
    totalCents: number | null
  } | null
}
export interface CoordinationRun {
  id: string
  sourceTripId: string
  workTripId: string
  parentRunId: string | null
  generation: number
  revision: number
  status: CoordinationState
  mode: 'DEMO'
  route: { tier: string; intent: string; reason: string; classifier: string }
  context: {
    tripId: string
    version: number
    status: Status
    route: string
    dates: string
    budgetCents: number
  }
  proposedRequest: TripInput | null
  changes: string[]
  excludedOfferIds: string[]
  nodes: CoordinationNode[]
  plans: Plan[]
  planChanges: {
    version: number
    reason: string
    excludedOfferIds: string[]
    retainedPlannerRunId: string
    atMs: number
  }[]
  message: string
  errorCode: string | null
  createdAtMs: number
  updatedAtMs: number
}
export interface CoordinationInput {
  version: number
  requestId: string
  message: string
  parentRunId: string | null
  departurePeriod: TripInput['departurePeriod']
  pricePreference: TripInput['pricePreference']
  excludedOfferIds: string[]
}
export const coordinationStates: Record<CoordinationState, string> = {
  QUEUED: '等待执行',
  RUNNING: '协作执行中',
  WAITING_CONFIRMATION: '等待确认变更',
  WAITING_USER: '等待保存候选',
  SUCCEEDED: '已完成',
  FAILED: '执行失败',
  CANCELLED: '已取消',
}
export const isCoordinating = (state: CoordinationState) =>
  state === 'QUEUED' || state === 'RUNNING'
