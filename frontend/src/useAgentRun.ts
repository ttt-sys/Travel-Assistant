import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { api, ApiError, user } from './api'
import { useTaskLocation } from './task-location'
import { isRunActive, streamRunEvents, type AgentRun, type RunEvent } from './agent-run'

interface RunPanelProps {
  tripId: string
  tripVersion: number
  canPlan: boolean
  disabled?: boolean
}

/**
 * 管理单张申请的任务选择、写操作和可重放进度订阅。
 * 页面刷新只读取已有任务；创建只由用户操作触发。离开页面停止订阅，不取消后台任务。
 */
export function useAgentRun(props: RunPanelProps, onSaved: () => void) {
  const location = useTaskLocation('planner')
  const runs = ref<AgentRun[]>([])
  const run = ref<AgentRun | null>(null)
  const events = ref<RunEvent[]>([])
  const loading = ref(true)
  const busy = ref('')
  const error = ref('')
  const connection = ref<'connecting' | 'connected' | 'reconnecting' | 'paused' | 'idle'>('idle')
  const connectionError = ref('')
  let disposed = false
  let selectionGeneration = 0
  let listGeneration = 0
  let cursor = 0
  let retryCount = 0
  let subscription: AbortController | undefined
  let reconnectTimer: number | undefined
  let refreshTimer: number | undefined

  const currentVersionRun = computed(() =>
    runs.value.find((item) => item.tripVersion === props.tripVersion),
  )
  const hasUnfinishedRun = computed(
    () =>
      !!currentVersionRun.value &&
      (isRunActive(currentVersionRun.value.status) ||
        currentVersionRun.value.status === 'WAITING_USER'),
  )
  const canStart = computed(
    () =>
      props.canPlan && !currentVersionRun.value && !props.disabled && !busy.value && !loading.value,
  )
  const isCurrentVersion = computed(() => run.value?.tripVersion === props.tripVersion)

  function stopSubscription() {
    subscription?.abort()
    subscription = undefined
    window.clearTimeout(reconnectTimer)
    window.clearTimeout(refreshTimer)
  }

  function updateRun(value: AgentRun) {
    if (run.value?.id === value.id && value.lastEventSequence < run.value.lastEventSequence) return
    run.value = value
    runs.value = [value, ...runs.value.filter((item) => item.id !== value.id)]
      .sort((left, right) => right.createdAt.localeCompare(left.createdAt))
      .slice(0, 20)
  }

  async function refreshSelected(generation: number) {
    const id = run.value?.id
    if (!id) return
    const latest = await api<AgentRun>(`/agent-runs/${id}`)
    if (!disposed && selectionGeneration === generation && run.value?.id === id) updateRun(latest)
  }

  function queueRefresh(generation: number) {
    window.clearTimeout(refreshTimer)
    refreshTimer = window.setTimeout(() => {
      void refreshSelected(generation).catch((failure: unknown) => {
        if (!disposed && selectionGeneration === generation)
          connectionError.value = failure instanceof Error ? failure.message : '无法刷新任务状态'
      })
    }, 180)
  }

  function scheduleReconnect(generation: number, delayMillis: number) {
    window.clearTimeout(reconnectTimer)
    reconnectTimer = window.setTimeout(() => void connect(generation), delayMillis)
  }

  async function connect(generation: number) {
    if (disposed || generation !== selectionGeneration || !run.value) return
    const id = run.value.id
    const controller = new AbortController()
    subscription = controller
    connection.value = retryCount ? 'reconnecting' : 'connecting'
    try {
      await streamRunEvents(id, cursor, controller.signal, (event) => {
        if (disposed || generation !== selectionGeneration || event.sequence <= cursor) return
        // 发现序号缺口时不越过它；下次连接仍从最后已处理事件补发。
        if (event.sequence !== cursor + 1) throw new Error('进度序号不连续，正在重新补发')
        cursor = event.sequence
        events.value.push(event)
        connection.value = 'connected'
        connectionError.value = ''
        retryCount = 0
        queueRefresh(generation)
      })
      if (disposed || generation !== selectionGeneration || controller.signal.aborted) return
      await refreshSelected(generation)
      if (disposed || generation !== selectionGeneration) return
      if (run.value && (isRunActive(run.value.status) || cursor < run.value.lastEventSequence)) {
        scheduleReconnect(generation, 800)
      } else {
        connection.value = 'idle'
        connectionError.value = ''
      }
    } catch (failure) {
      if (disposed || generation !== selectionGeneration || controller.signal.aborted) return
      connectionError.value = failure instanceof Error ? failure.message : '进度连接已中断'
      const forbidden = failure instanceof ApiError && [401, 403, 404].includes(failure.status)
      if (forbidden || ++retryCount > 5) {
        connection.value = 'paused'
      } else {
        connection.value = 'reconnecting'
        scheduleReconnect(generation, Math.min(1000 * 2 ** (retryCount - 1), 8000))
      }
    }
  }

  function selectRun(value: AgentRun, remember = true) {
    stopSubscription()
    selectionGeneration++
    run.value = value
    if (remember) location.remember(value.id)
    events.value = []
    error.value = ''
    connectionError.value = ''
    cursor = 0
    retryCount = 0
    void connect(selectionGeneration)
  }

  async function loadRuns() {
    const generation = ++listGeneration
    const tripId = props.tripId
    loading.value = true
    error.value = ''
    try {
      const loaded = await api<AgentRun[]>(`/trips/${tripId}/agent-runs`)
      if (disposed || generation !== listGeneration || tripId !== props.tripId) return
      runs.value = loaded
      const id = location.selectedId.value || run.value?.id
      let selected = id ? loaded.find((item) => item.id === id) : loaded[0]
      if (id && !selected) {
        selected = await api<AgentRun>(`/agent-runs/${encodeURIComponent(id)}`)
        if (disposed || generation !== listGeneration) return
        if (selected.tripId !== tripId) throw new Error('任务不属于当前申请，请从任务中心重新打开')
        runs.value = [selected, ...loaded]
      }
      if (selected) {
        if (run.value?.id === selected.id) updateRun(selected)
        else selectRun(selected, false)
      }
    } catch (failure) {
      if (!disposed && generation === listGeneration)
        error.value = failure instanceof Error ? failure.message : '无法读取任务记录'
    } finally {
      if (!disposed && generation === listGeneration) loading.value = false
    }
  }

  /** 创建结果不确定时复用原 requestId；同标签页刷新后仍可安全重试。 */
  async function startRun(transportSkill: 'rail' | 'flight' = 'rail') {
    if (!canStart.value || !user.value) return
    const tripId = props.tripId
    const version = props.tripVersion
    const storageKey = `travel-run:${user.value.organizationId}:${user.value.id}:${tripId}:${version}:${transportSkill}`
    busy.value = 'create'
    error.value = ''
    try {
      const requestId = sessionStorage.getItem(storageKey) || crypto.randomUUID()
      sessionStorage.setItem(storageKey, requestId)
      const created = await api<AgentRun>(`/trips/${tripId}/agent-runs`, 'POST', {
        version,
        requestId,
        transportSkill,
      })
      sessionStorage.removeItem(storageKey)
      if (disposed || tripId !== props.tripId) return
      updateRun(created)
      selectRun(created)
    } catch (failure) {
      if (!disposed) error.value = failure instanceof Error ? failure.message : '创建任务失败'
    } finally {
      if (!disposed) busy.value = ''
    }
  }

  /** 取消、恢复与确认均等待服务端结果；确认失败时保留待确认候选。 */
  async function act(action: 'cancel' | 'retry' | 'confirm') {
    if (!run.value || busy.value || props.disabled) return
    const id = run.value.id
    const generation = selectionGeneration
    busy.value = action
    error.value = ''
    try {
      const updated = await api<AgentRun>(`/agent-runs/${id}/${action}`, 'POST', {})
      if (disposed || generation !== selectionGeneration) return
      updateRun(updated)
      busy.value = ''
      reconnect()
      if (action === 'confirm' && updated.status === 'SUCCEEDED') onSaved()
    } catch (failure) {
      if (!disposed && generation === selectionGeneration)
        error.value = failure instanceof Error ? failure.message : '任务操作失败'
    } finally {
      if (!disposed && generation === selectionGeneration) busy.value = ''
    }
  }

  function reconnect() {
    if (!run.value) return
    stopSubscription()
    selectionGeneration++
    retryCount = 0
    connectionError.value = ''
    void connect(selectionGeneration)
  }

  watch(
    () => [props.tripId, props.tripVersion] as const,
    ([id], previous) => {
      if (previous && id !== previous[0]) {
        stopSubscription()
        selectionGeneration++
        run.value = null
        runs.value = []
        events.value = []
      }
      void loadRuns()
    },
    { immediate: true },
  )
  watch(location.selectedId, (id) => {
    if (id && id !== run.value?.id) {
      stopSubscription()
      selectionGeneration++
      run.value = null
      events.value = []
      connection.value = 'idle'
      void loadRuns()
    }
  })
  onBeforeUnmount(() => {
    disposed = true
    selectionGeneration++
    listGeneration++
    stopSubscription()
  })

  return {
    runs,
    run,
    events,
    loading,
    busy,
    error,
    connection,
    connectionError,
    canStart,
    currentVersionRun,
    hasUnfinishedRun,
    isCurrentVersion,
    loadRuns,
    selectRun,
    startRun,
    act,
    reconnect,
  }
}
