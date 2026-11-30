import { onBeforeUnmount, ref, watch } from 'vue'
import { api } from './api'
import { useTaskLocation } from './task-location'
import { isCoordinating, type CoordinationInput, type CoordinationRun } from './coordination'

/** 单一轮询链，切换申请/任务及卸载后忽略迟到结果；失败保留输入与幂等键。 */
export function useCoordination(tripId: () => string, updated: () => void) {
  const location = useTaskLocation('coordination')
  const runs = ref<CoordinationRun[]>([])
  const run = ref<CoordinationRun | null>(null)
  const isLoading = ref(false)
  const isBusy = ref(false)
  const error = ref('')
  let timer: ReturnType<typeof setTimeout> | undefined
  let sequence = 0
  let disposed = false
  function stopPolling() {
    if (timer) clearTimeout(timer)
    timer = undefined
  }
  function save(result: CoordinationRun) {
    run.value = result
    runs.value = [result, ...runs.value.filter((item) => item.id !== result.id)].slice(0, 20)
  }
  function schedulePoll() {
    stopPolling()
    if (disposed || !run.value || !isCoordinating(run.value.status)) return
    const selectedId = run.value.id
    const requestSequence = sequence
    timer = setTimeout(async () => {
      try {
        const result = await api<CoordinationRun>(`/coordination-runs/${selectedId}`)
        if (disposed || requestSequence !== sequence) return
        save(result)
        schedulePoll()
      } catch (caught) {
        if (!disposed && requestSequence === sequence)
          error.value = `${(caught as Error).message}；可点击刷新恢复`
      }
    }, 1200)
  }
  async function load() {
    stopPolling()
    const requestSequence = ++sequence
    isLoading.value = true
    error.value = ''
    try {
      const result = await api<CoordinationRun[]>(`/trips/${tripId()}/coordination-runs`)
      if (disposed || requestSequence !== sequence) return
      const selectedId = location.selectedId.value || run.value?.id
      runs.value = result
      let selected = selectedId ? result.find((item) => item.id === selectedId) : result[0]
      if (selectedId && !selected) {
        selected = await api<CoordinationRun>(
          `/coordination-runs/${encodeURIComponent(selectedId)}`,
        )
        if (disposed || requestSequence !== sequence) return
        if (selected.sourceTripId !== tripId() && selected.workTripId !== tripId())
          throw new Error('任务不属于当前申请，请从任务中心重新打开')
      }
      if (selected) save(selected)
      else run.value = null
      schedulePoll()
    } catch (caught) {
      if (!disposed && requestSequence === sequence) error.value = (caught as Error).message
    } finally {
      if (!disposed && requestSequence === sequence) isLoading.value = false
    }
  }
  function select(id: string) {
    stopPolling()
    sequence++
    run.value = runs.value.find((item) => item.id === id) ?? null
    location.remember(run.value?.id ?? null)
    schedulePoll()
  }
  async function submit(input: CoordinationInput) {
    if (isBusy.value) return false
    stopPolling()
    const requestSequence = ++sequence
    isBusy.value = true
    error.value = ''
    try {
      const result = await api<CoordinationRun>(
        `/trips/${tripId()}/coordination-runs`,
        'POST',
        input,
      )
      if (disposed || requestSequence !== sequence) return false
      save(result)
      location.remember(result.id)
      schedulePoll()
      return true
    } catch (caught) {
      if (!disposed && requestSequence === sequence) error.value = (caught as Error).message
      return false
    } finally {
      if (!disposed && requestSequence === sequence) isBusy.value = false
    }
  }
  async function act(
    action: 'confirm' | 'cancel' | 'replan',
    replan?: { excludedOfferIds: string[]; reason: string },
  ) {
    if (!run.value || isBusy.value) return
    stopPolling()
    const requestSequence = ++sequence
    const current = run.value
    isBusy.value = true
    error.value = ''
    try {
      const result = await api<CoordinationRun>(
        `/coordination-runs/${current.id}/${action}`,
        'POST',
        action === 'cancel' ? {} : { revision: current.revision, ...replan },
      )
      if (disposed || requestSequence !== sequence) return
      save(result)
      schedulePoll()
      if (action === 'confirm' && result.status === 'SUCCEEDED') updated()
    } catch (caught) {
      if (!disposed && requestSequence === sequence) error.value = (caught as Error).message
    } finally {
      if (!disposed && requestSequence === sequence) isBusy.value = false
    }
  }
  watch(
    tripId,
    () => {
      run.value = null
      runs.value = []
      void load()
    },
    { immediate: true },
  )
  watch(location.selectedId, (id) => {
    if (id && id !== run.value?.id) {
      run.value = null
      void load()
    }
  })
  onBeforeUnmount(() => {
    disposed = true
    sequence++
    stopPolling()
  })
  return { runs, run, isLoading, isBusy, error, load, select, submit, act }
}
