import { ApiError, user } from './api'
import type { Plan } from './types'

export type RunStatus = 'QUEUED' | 'RUNNING' | 'WAITING_USER' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED'

/** 后端已脱敏的工具执行摘要；不包含模型思维链或认证信息。 */
export interface RunStep {
  sequence: number
  toolName: string
  status: 'RUNNING' | 'SUCCEEDED' | 'FAILED'
  summary: string
  startedAt: string
  finishedAt: string | null
}

/** 时间为 ISO 时间点，候选金额沿用 Plan 的人民币分契约。 */
export interface AgentRun {
  id: string
  tripId: string
  tripVersion: number
  status: RunStatus
  mode: 'DEMO'
  attempt: number
  completedSteps: number
  decisionCount: number
  maxSteps: number
  maxDecisions: number
  deadlineAt: string | null
  lastEventSequence: number
  createdAt: string
  updatedAt: string
  errorCode: string | null
  errorMessage: string | null
  steps: RunStep[]
  plans: Plan[]
}

/** sequence 在同一任务内递增，用于补发与去重。 */
export interface RunEvent {
  sequence: number
  type: string
  message: string
  status: RunStatus
  at: string
}

export const runStatusNames: Record<RunStatus, string> = {
  QUEUED: '排队中',
  RUNNING: '执行中',
  WAITING_USER: '等待确认',
  SUCCEEDED: '已保存方案',
  FAILED: '执行失败',
  CANCELLED: '已取消',
}

export const toolNames: Record<string, string> = {
  get_application: '读取差旅申请',
  read_policy: '读取差旅标准',
  search_transport: '查询模拟交通',
  search_hotels: '查询模拟酒店',
  calculate_budget: '组合方案与校验预算',
  save_plans: '保存候选方案',
}

export function isRunActive(status: RunStatus): boolean {
  return status === 'QUEUED' || status === 'RUNNING'
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function isRunEvent(value: unknown): value is RunEvent {
  return (
    isRecord(value) &&
    Number.isSafeInteger(value.sequence) &&
    Number(value.sequence) > 0 &&
    typeof value.type === 'string' &&
    typeof value.message === 'string' &&
    typeof value.status === 'string' &&
    Object.hasOwn(runStatusNames, value.status) &&
    typeof value.at === 'string' &&
    Number.isFinite(Date.parse(value.at))
  )
}

async function streamFailure(response: Response): Promise<never> {
  if (response.status === 401) {
    sessionStorage.removeItem('travel-token')
    user.value = null
  }
  const failure: unknown = await response.json().catch(() => null)
  throw new ApiError(
    isRecord(failure) && typeof failure.code === 'string' ? failure.code : 'STREAM_FAILED',
    isRecord(failure) && typeof failure.message === 'string'
      ? failure.message
      : '进度连接失败，请重新连接',
    response.status,
  )
}

function parseFrame(frame: string): RunEvent | null {
  const lines = frame.split('\n')
  const event = lines
    .find((line) => line.startsWith('event:'))
    ?.slice(6)
    .trim()
  if (event !== 'run' && event !== 'error') return null
  const raw = lines.filter((line) => line.startsWith('data:')).map((line) => line.slice(5).trim())
  const value: unknown = JSON.parse(raw.join('\n'))
  if (event === 'error') {
    if (
      !isRecord(value) ||
      typeof value.code !== 'string' ||
      typeof value.message !== 'string' ||
      typeof value.status !== 'number'
    )
      throw new Error('进度错误响应格式不正确')
    if (value.status === 401) {
      sessionStorage.removeItem('travel-token')
      user.value = null
    }
    throw new ApiError(value.code, value.message, value.status)
  }
  const id = Number(
    lines
      .find((line) => line.startsWith('id:'))
      ?.slice(3)
      .trim(),
  )
  if (!isRunEvent(value) || id !== value.sequence) throw new Error('进度事件格式不正确')
  return value
}

/**
 * 读取一段持久化事件流。正常结束仅表示本次连接结束，任务结果仍需查询详情确认。
 * Bearer 令牌只放请求头；调用方负责重连与保存最后成功处理的事件序号。
 */
export async function streamRunEvents(
  id: string,
  after: number,
  signal: AbortSignal,
  onEvent: (event: RunEvent) => void,
): Promise<void> {
  const token = sessionStorage.getItem('travel-token')
  const response = await fetch(`/api/agent-runs/${encodeURIComponent(id)}/events?after=${after}`, {
    signal: AbortSignal.any([signal, AbortSignal.timeout(30000)]),
    headers: {
      Accept: 'text/event-stream',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
  })
  if (!response.ok) await streamFailure(response)
  if (!response.body || !response.headers.get('content-type')?.includes('text/event-stream'))
    throw new Error('服务器未返回有效的任务进度')
  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  try {
    while (true) {
      const chunk = await reader.read()
      buffer += decoder.decode(chunk.value, { stream: !chunk.done })
      // 在完整缓冲区上处理 CRLF，避免两个网络分片刚好切在 \r 与 \n 之间。
      buffer = buffer.replace(/\r\n/g, '\n')
      let end: number
      while ((end = buffer.indexOf('\n\n')) >= 0) {
        const event = parseFrame(buffer.slice(0, end))
        buffer = buffer.slice(end + 2)
        if (event) onEvent(event)
      }
      if (buffer.length > 65536) throw new Error('单条进度事件过长')
      if (chunk.done) {
        if (buffer.trim()) throw new Error('进度连接在事件完成前中断')
        break
      }
    }
  } finally {
    // 取消已关闭的读取器不改变任务结果，也不能覆盖原先的网络错误。
    await reader.cancel().catch(() => undefined)
    reader.releaseLock()
  }
}
