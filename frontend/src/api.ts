import { ref } from 'vue'
import type { Actor } from './types'
import type { Conversation, MessageInput } from './conversation'

export const user = ref<Actor | null>(null)
export class ApiError extends Error {
  constructor(
    public code: string,
    message: string,
    public status: number,
    public traceId?: string,
  ) {
    super(traceId ? `${message}（追踪号：${traceId}）` : message)
  }
}
/** 统一请求边界。令牌保存在当前标签页，401 时清理会话并由界面显示登录页。 */
export async function api<T>(path: string, method = 'GET', body?: unknown): Promise<T> {
  const controller = new AbortController()
  const timeout = window.setTimeout(() => controller.abort(), 60000)
  try {
    const token = sessionStorage.getItem('travel-token')
    const response = await fetch(`/api${path}`, {
      method,
      signal: controller.signal,
      headers: {
        'Content-Type': 'application/json',
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
      },
      ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
    })
    const data = await response.json()
    if (!response.ok) {
      if (response.status === 401) {
        sessionStorage.removeItem('travel-token')
        user.value = null
      }
      throw new ApiError(
        data.code ?? 'REQUEST_FAILED',
        data.message ?? '请求失败，请重试',
        response.status,
        response.headers.get('X-Trace-Id') ?? undefined,
      )
    }
    return data as T
  } catch (error) {
    if (error instanceof ApiError) throw error
    throw new Error(
      error instanceof DOMException && error.name === 'AbortError'
        ? '请求超时，请刷新确认处理结果'
        : '无法连接服务，请检查后端是否启动',
    )
  } finally {
    window.clearTimeout(timeout)
  }
}
export async function login(username: string, password: string, organizationCode: string) {
  const result = await api<{ token: string; user: Actor }>('/auth/login', 'POST', {
    username,
    password,
    organizationCode,
  })
  sessionStorage.setItem('travel-token', result.token)
  user.value = result.user
}
export async function logout() {
  await api('/auth/logout', 'POST')
  sessionStorage.removeItem('travel-token')
  user.value = null
}

/** 凭证上传/下载保留浏览器生成的 multipart 边界，且每次读取都携带当前标签页身份。 */
export async function attachmentRequest(path: string, body?: FormData): Promise<Response> {
  const token = sessionStorage.getItem('travel-token')
  const response = await fetch(`/api${path}`, {
    method: body ? 'POST' : 'GET',
    body,
    headers: token ? { Authorization: `Bearer ${token}` } : {},
    signal: AbortSignal.timeout(20000),
  })
  if (!response.ok) {
    if (response.status === 401) {
      sessionStorage.removeItem('travel-token')
      user.value = null
    }
    const error = await response.json()
    throw new ApiError(
      error.code || 'FILE_REQUEST_FAILED',
      error.message || '凭证请求失败',
      response.status,
      response.headers.get('X-Trace-Id') ?? undefined,
    )
  }
  return response
}

/** 消费真实SSE处理进度。流中断/错误/没有done都不是成功；调用方保留requestId用于幂等重试。 */
export async function streamConversation(
  id: string,
  input: MessageInput,
  signal: AbortSignal,
  onProgress: (message: string) => void,
): Promise<Conversation> {
  const token = sessionStorage.getItem('travel-token')
  const timeout = AbortSignal.timeout(60000)
  let reader: ReadableStreamDefaultReader<Uint8Array> | undefined
  try {
    const response = await fetch(`/api/conversations/${id}/messages/stream`, {
      method: 'POST',
      signal: AbortSignal.any([signal, timeout]),
      headers: {
        'Content-Type': 'application/json',
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
      },
      body: JSON.stringify(input),
    })
    if (!response.ok) {
      if (response.status === 401) {
        sessionStorage.removeItem('travel-token')
        user.value = null
      }
      const failure = await response.json()
      throw new ApiError(
        failure.code ?? 'REQUEST_FAILED',
        failure.message ?? '请求失败',
        response.status,
      )
    }
    if (!response.headers.get('content-type')?.includes('text/event-stream') || !response.body)
      throw new Error('服务器未返回有效对话流')
    reader = response.body.getReader()
    const decoder = new TextDecoder()
    let buffer = ''
    let result: Conversation | undefined
    while (true) {
      const chunk = await reader.read()
      buffer += decoder.decode(chunk.value, { stream: !chunk.done }).replace(/\r\n/g, '\n')
      let end: number
      while ((end = buffer.indexOf('\n\n')) !== -1) {
        const frame = buffer.slice(0, end)
        buffer = buffer.slice(end + 2)
        const event = frame
          .split('\n')
          .find((line) => line.startsWith('event:'))
          ?.slice(6)
          .trim()
        const data = frame
          .split('\n')
          .filter((line) => line.startsWith('data:'))
          .map((line) => line.slice(5).trim())
          .join('\n')
        if (!data) continue
        const value = JSON.parse(data)
        if (event === 'error') throw new ApiError(value.code, value.message, value.status)
        if (event === 'progress' && typeof value.message === 'string') onProgress(value.message)
        if (event === 'done') {
          if (
            value.id !== id ||
            !Number.isInteger(value.version) ||
            !Array.isArray(value.turns) ||
            !Array.isArray(value.issues) ||
            typeof value.ready !== 'boolean' ||
            !value.draft
          )
            throw new Error('对话结果格式不正确')
          result = value as Conversation
        }
      }
      if (buffer.length > 2000000) throw new Error('对话响应过长')
      if (chunk.done) break
    }
    if (!result) throw new Error('连接已中断，请刷新确认结果，或重试本条消息')
    return result
  } catch (error) {
    if (error instanceof DOMException && ['AbortError', 'TimeoutError'].includes(error.name))
      throw new Error('等待已结束，请刷新确认结果后重试')
    throw error
  } finally {
    await reader?.cancel().catch(() => undefined)
    reader?.releaseLock()
  }
}
