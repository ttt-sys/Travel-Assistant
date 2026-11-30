<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { ElAlert, ElButton, ElMessageBox, ElOption, ElSelect } from 'element-plus'
import { api, user } from './api'
import { money, type Trip } from './types'
import { fulfillmentNames, fulfillmentMessage, itemNames, type Fulfillment } from './fulfillment'
const props = defineProps<{ trip: Trip; disabled: boolean }>()
const emit = defineEmits<{ updated: []; changed: [task: Fulfillment | null] }>()
const task = ref<Fulfillment | null>(null)
const error = ref('')
const busy = ref(false)
const loaded = ref(false)
const mode = ref('NORMAL')
let timer: number | undefined
let disposed = false
const active = computed(
  () =>
    task.value &&
    ['WAITING_APPROVAL', 'QUOTING', 'BOOKING', 'COMPENSATING'].includes(task.value.status),
)
const mayStart = computed(
  () =>
    user.value?.role === 'EMPLOYEE' &&
    !props.trip.booking &&
    ['SUBMITTED', 'APPROVED'].includes(props.trip.status),
)
/** 轮询只读快照；刷新页面不会自动授权预订，卸载后停止继续调度。 */
async function refresh() {
  window.clearTimeout(timer)
  try {
    const result = await api<{ task: Fulfillment | null }>(`/trips/${props.trip.id}/fulfillment`)
    if (disposed) return
    const previous = task.value?.status
    task.value = result.task
    loaded.value = true
    error.value = ''
    emit('changed', task.value)
    if (previous && previous !== task.value?.status) emit('updated')
    if (active.value) timer = window.setTimeout(() => void refresh(), 1500)
  } catch (e) {
    if (!disposed) error.value = (e as Error).message
  }
}
async function execute(retry = false) {
  if (busy.value || props.disabled) return
  try {
    await ElMessageBox.confirm(
      retry
        ? '确认模拟供应商已恢复后，系统将查询原订单并重试撤销，不会重新下单。'
        : '授权按已提交方案自动预订。经理审批通过后才会执行；部分失败时系统会撤销已成功项。所有订单均为模拟。',
      retry ? '恢复异常处理' : '确认预订授权',
      { confirmButtonText: '确认', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  busy.value = true
  try {
    task.value = await api<Fulfillment>(
      `/trips/${props.trip.id}/fulfillment${retry ? '/retry' : ''}`,
      'POST',
      retry ? {} : { version: props.trip.version, mode: mode.value },
    )
    emit('changed', task.value)
    emit('updated')
    await refresh()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
onMounted(refresh)
onUnmounted(() => {
  disposed = true
  window.clearTimeout(timer)
})
</script>
<template>
  <section class="fulfillment-panel" aria-label="分项预订执行进度">
    <div class="panel-title">
      <div>
        <p class="eyebrow teal">BOOKING / 独立模拟供应商</p>
        <h2>{{ task ? fulfillmentNames[task.status] : '审批通过后，分项执行预订' }}</h2>
      </div>
      <el-button :disabled="busy" @click="refresh">刷新进度</el-button>
    </div>
    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" class="mb" />
    <p v-if="!loaded && !error" role="status">正在读取预订任务…</p>
    <template v-if="task">
      <p class="muted" aria-live="polite">{{ fulfillmentMessage(task.message) }}</p>
      <div class="fulfillment-items">
        <article v-for="item in task.items" :key="item.key" class="fulfillment-item">
          <div>
            <strong>{{
              item.quote.kind === 'HOTEL'
                ? '酒店住宿'
                : item.quote.offerId.includes('back')
                  ? '返程交通'
                  : '去程交通'
            }}</strong
            ><span class="status-badge">{{ itemNames[item.status] || item.status }}</span>
          </div>
          <strong>{{ money(item.quote.amountCents) }}</strong>
          <small>供应商订单 · {{ item.orderNo || '尚无确认订单' }}</small>
          <small>报价有效至 {{ new Date(item.quote.expiresAtMs).toLocaleString('zh-CN') }}</small>
        </article>
      </div>
      <el-button
        v-if="task.status === 'MANUAL_REQUIRED' && user?.role === 'MANAGER'"
        type="primary"
        :loading="busy"
        :disabled="disabled"
        @click="execute(true)"
        >确认供应商恢复并重试处理</el-button
      >
      <details v-if="task.events.length" class="fulfillment-history">
        <summary>查看执行记录 · {{ task.events.length }} 条</summary>
        <ol>
          <li v-for="event in [...task.events].reverse()" :key="event.sequence">
            <small>{{ new Date(event.atMs).toLocaleTimeString('zh-CN') }}</small>
            {{ fulfillmentMessage(event.message) }}
          </li>
        </ol>
      </details>
    </template>
    <template v-else-if="loaded && mayStart">
      <p class="muted">
        先保存预订授权。任务会等待经理审批，随后核价、分项下单；刷新或重启后继续原任务。
      </p>
      <label class="field-label" for="supplier-scenario">演示场景</label>
      <div class="fulfillment-start">
        <el-select
          id="supplier-scenario"
          v-model="mode"
          aria-label="演示场景"
          :disabled="busy || disabled"
          ><el-option value="NORMAL" label="全部预订成功" /><el-option
            value="RESPONSE_LOST"
            label="供应商成功后响应丢失" /><el-option
            value="HOTEL_SOLD_OUT"
            label="交通成功、酒店库存不足" /><el-option
            value="CANCEL_FAILURE"
            label="部分失败、撤销需人工处理" /><el-option
            value="PRICE_CHANGED"
            label="供应商报价上涨" /><el-option
            value="QUOTE_EXPIRED"
            label="供应商报价已过期" /></el-select
        ><el-button type="primary" :loading="busy" :disabled="disabled" @click="execute()"
          >授权审批后自动预订</el-button
        >
      </div>
    </template>
    <p v-else-if="loaded && !task" class="muted">
      选定方案并提交审批后，员工可在此授权分项预订。历史订单仍保留在费用页。
    </p>
  </section>
</template>
<style scoped>
.fulfillment-panel {
  padding: 24px;
  margin-bottom: 20px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--surface, #fff);
}
.fulfillment-start {
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
}
.fulfillment-start .el-select {
  flex: 1;
  min-width: 220px;
}
.fulfillment-items {
  display: grid;
  gap: 10px;
  margin: 16px 0;
}
.fulfillment-item {
  display: grid;
  grid-template-columns: 1fr auto;
  gap: 8px;
  padding: 14px;
  border: 1px solid var(--line);
  border-radius: 6px;
}
.fulfillment-item .status-badge {
  margin-left: 10px;
}
.fulfillment-item small {
  grid-column: 1 / -1;
  color: var(--muted);
  overflow-wrap: anywhere;
}
.fulfillment-history {
  margin-top: 16px;
}
.fulfillment-history summary {
  cursor: pointer;
  padding: 12px 0;
}
.fulfillment-history li {
  padding: 6px 0;
  overflow-wrap: anywhere;
}
.fulfillment-history ol {
  max-height: 280px;
  overflow: auto;
  padding-left: 20px;
}
@media (max-width: 600px) {
  .fulfillment-panel {
    padding: 16px;
  }
  .fulfillment-item > div {
    display: flex;
    flex-direction: column;
    align-items: flex-start;
    gap: 8px;
  }
  .fulfillment-item .status-badge {
    margin-left: 0;
  }
  .fulfillment-start .el-button {
    margin: 0;
    width: 100%;
    min-height: 44px;
  }
}
</style>
