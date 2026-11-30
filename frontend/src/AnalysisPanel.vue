<script setup lang="ts">
import { ElAlert, ElButton, ElTag } from 'element-plus'
import { onMounted, onUnmounted, ref, watch } from 'vue'
import { api, attachmentRequest } from './api'
import { useTaskLocation } from './task-location'
import { money, dateTime, type Trip } from './types'

type Kind = 'BUDGET_COMPARISON' | 'EXPENSE_SUMMARY'
type State = 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED' | 'EXPIRED'
interface Task {
  id: string
  tripId: string
  tripVersion: number
  kind: Kind
  status: State
  attempt: number
  errorCode: string | null
  createdAtMs: number
  expiresAtMs: number
}
interface Report {
  rows: { label: string; amountCents: number; remainingCents: number }[]
}
const categoryNames: Record<string, string> = {
  TRANSPORT: '交通',
  HOTEL: '住宿',
  MEAL: '餐饮',
  OTHER: '其他',
}
const props = defineProps<{ trip: Trip }>()
const location = useTaskLocation('analysis')
const tasks = ref<Task[]>([])
const configured = ref(false)
const loaded = ref(false)
const busy = ref(false)
const error = ref('')
const preview = ref<Report | null>(null)
const previewTask = ref<Task | null>(null)
const names: Record<State, string> = {
  QUEUED: '等待执行',
  RUNNING: '正在生成',
  SUCCEEDED: '已生成',
  FAILED: '生成失败',
  CANCELLED: '已取消',
  EXPIRED: '已过期',
}
const kinds: Record<Kind, string> = {
  BUDGET_COMPARISON: '预算方案对比',
  EXPENSE_SUMMARY: '费用分类汇总',
}
const errors: Record<string, string> = {
  SANDBOX_NOT_CONFIGURED: '沙箱未配置，请联系管理员配置容器环境。',
  SANDBOX_UNAVAILABLE: '容器服务不可用，请检查环境后重试。',
  SANDBOX_EXECUTION_FAILED: '容器执行失败，请检查镜像及容器服务后重试。',
  SANDBOX_TIMEOUT: '执行超过时间限制，可以重试。',
  SANDBOX_INTERRUPTED: '上次执行已中断，重试将使用原输入快照。',
  REPORT_INVALID: '输出未通过校验，请联系管理员检查报表模板。',
  SANDBOX_OUTPUT_LIMIT: '报表输出超过大小限制。',
  ANALYSIS_INPUT_LIMIT: '报表输入超过大小限制。',
}
let disposed = false
let timer: number | undefined
// 不确定创建是否已到达服务端时保留幂等键；切换模板或申请版本后建立新请求。
let pending: { key: string; requestId: string } | null = null
async function load() {
  const [config, history] = await Promise.all([
    api<{ configured: boolean }>('/analysis/config'),
    api<Task[]>(`/trips/${props.trip.id}/analysis-tasks`),
  ])
  if (disposed) return
  const id = location.selectedId.value
  if (id && !history.some((task) => task.id === id)) {
    const task = await api<Task>(`/analysis-tasks/${encodeURIComponent(id)}`)
    if (disposed) return
    if (task.tripId !== props.trip.id) throw new Error('任务不属于当前申请，请从任务中心重新打开')
    history.unshift(task)
  }
  configured.value = config.configured
  tasks.value = history
  loaded.value = true
}
async function action(work: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    await work()
  } catch (failure) {
    if (!disposed) error.value = (failure as Error).message
  } finally {
    if (!disposed) busy.value = false
  }
}
async function start(kind: Kind) {
  await action(async () => {
    const key = `${props.trip.id}:${props.trip.version}:${kind}`
    if (pending?.key !== key) pending = { key, requestId: crypto.randomUUID() }
    await api(`/trips/${props.trip.id}/analysis-tasks`, 'POST', {
      requestId: pending.requestId,
      version: props.trip.version,
      kind,
    })
    pending = null
    await load()
  })
}
async function change(task: Task, operation: 'cancel' | 'retry') {
  await action(async () => {
    await api(`/analysis-tasks/${task.id}/${operation}`, 'POST')
    await load()
  })
}
async function show(task: Task) {
  await action(async () => {
    const result = await api<Report>(`/analysis-tasks/${task.id}/report`)
    if (!disposed) {
      preview.value = result
      previewTask.value = task
      location.remember(task.id)
    }
  })
}
async function download(task: Task) {
  await action(async () => {
    const response = await attachmentRequest(`/analysis-tasks/${task.id}/download`)
    const blob = await response.blob()
    if (disposed) return
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = `${kinds[task.kind]}-v${task.tripVersion}.csv`
    link.click()
    window.setTimeout(() => URL.revokeObjectURL(url), 1000)
  })
}
async function poll() {
  if (disposed) return
  if (!busy.value && tasks.value.some((task) => ['QUEUED', 'RUNNING'].includes(task.status)))
    await action(load)
  if (!disposed) timer = window.setTimeout(poll, 2500)
}
watch(location.selectedId, () => {
  if (!busy.value) void action(load)
})
onMounted(async () => {
  await action(load)
  if (!disposed) timer = window.setTimeout(poll, 2500)
})
onUnmounted(() => {
  disposed = true
  window.clearTimeout(timer)
})
</script>

<template>
  <section class="analysis-panel" aria-label="差旅分析报表">
    <div class="analysis-heading">
      <div>
        <h3>差旅分析报表</h3>
        <p class="muted">比较方案预算、汇总费用。报表保留生成时的申请快照，生成后可下载 7 天。</p>
      </div>
      <el-button :disabled="busy" @click="action(load)">刷新</el-button>
    </div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
    <el-alert
      v-if="loaded && !configured"
      title="沙箱尚未配置"
      description="容器环境配置完成后即可生成报表。已保存的历史报表仍可在有效期内查看和下载。"
      type="info"
      :closable="false"
      show-icon
    />
    <div class="analysis-actions">
      <el-button
        type="primary"
        :disabled="!configured || busy || !trip.plans.length"
        @click="start('BUDGET_COMPARISON')"
        >生成预算对比</el-button
      >
      <el-button :disabled="!configured || busy || !trip.expense" @click="start('EXPENSE_SUMMARY')"
        >生成费用汇总</el-button
      >
    </div>
    <p class="muted">
      {{ !trip.plans.length ? '生成行程方案后可比较预算。' : '预算对比逐项展示各方案的预算余额。'
      }}{{ !trip.expense ? '登记费用后可生成分类汇总。' : '费用汇总按分类累计扣减预算。' }}
    </p>
    <p v-if="!loaded && busy" role="status" class="muted">正在读取报表记录…</p>
    <div v-else-if="loaded && !tasks.length" class="analysis-empty">
      还没有生成过报表。生成后可以在这里查看进度、预览和下载。
    </div>
    <ol class="analysis-history" aria-live="polite">
      <li
        v-for="task in tasks"
        :key="task.id"
        :class="{ located: location.selectedId.value === task.id }"
      >
        <p v-if="location.selectedId.value === task.id" class="muted">
          当前定位任务 · {{ task.id }}
        </p>
        <div class="analysis-heading">
          <strong>{{ kinds[task.kind] }}</strong
          ><el-tag
            :type="
              task.status === 'FAILED' ? 'danger' : task.status === 'SUCCEEDED' ? 'success' : 'info'
            "
            >{{ names[task.status] }}</el-tag
          >
        </div>
        <p class="muted">
          申请版本 {{ task.tripVersion }} ·
          {{ dateTime(new Date(task.createdAtMs).toISOString()) }} · 已执行 {{ task.attempt }} 次
        </p>
        <p v-if="task.tripVersion !== trip.version" class="muted">
          申请已更新，此报表仍对应生成时的旧版本。
        </p>
        <p v-if="task.errorCode" role="status">
          {{ errors[task.errorCode] || '执行失败，请刷新状态或联系管理员。' }}
        </p>
        <div class="analysis-actions">
          <template v-if="task.status === 'SUCCEEDED'"
            ><el-button :disabled="busy" @click="show(task)">预览</el-button
            ><el-button :disabled="busy" @click="download(task)">下载 CSV</el-button
            ><small class="muted"
              >有效期至 {{ dateTime(new Date(task.expiresAtMs).toISOString()) }}</small
            ></template
          >
          <el-button
            v-if="['QUEUED', 'RUNNING'].includes(task.status)"
            :disabled="busy"
            @click="change(task, 'cancel')"
            >取消生成</el-button
          >
          <el-button
            v-if="task.status === 'FAILED' && task.attempt < 3"
            :disabled="busy || !configured"
            @click="change(task, 'retry')"
            >使用原快照重试</el-button
          >
        </div>
      </li>
    </ol>
    <section v-if="preview && previewTask" class="analysis-preview" aria-label="报表预览">
      <div class="analysis-heading">
        <h4>{{ kinds[previewTask.kind] }} · 版本 {{ previewTask.tripVersion }}</h4>
        <el-button text @click="preview = null">关闭预览</el-button>
      </div>
      <div class="analysis-scroll" tabindex="0" aria-label="报表明细，可横向滚动">
        <table>
          <thead>
            <tr>
              <th>项目</th>
              <th>金额</th>
              <th>{{ previewTask.kind === 'EXPENSE_SUMMARY' ? '累计扣减后余额' : '预算余额' }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(row, index) in preview.rows" :key="index">
              <td>{{ categoryNames[row.label] || row.label }}</td>
              <td>{{ money(row.amountCents) }}</td>
              <td>{{ money(row.remainingCents) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <p class="muted">分析结果仅供参考，审批、预订与报销仍以业务单据为准。</p>
    </section>
  </section>
</template>

<style scoped>
.located {
  outline: 2px solid var(--accent);
  outline-offset: 4px;
  overflow-wrap: anywhere;
}
.analysis-panel {
  display: grid;
  gap: 16px;
  padding: 20px 0;
}
.analysis-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
.analysis-heading h3,
.analysis-heading h4 {
  margin: 0;
}
.analysis-heading p {
  margin-bottom: 0;
}
.analysis-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
}
.analysis-actions .el-button {
  margin: 0;
}
.analysis-empty {
  padding: 28px 16px;
  background: var(--el-fill-color-light);
  border-radius: 8px;
  color: var(--el-text-color-secondary);
}
.analysis-history {
  list-style: none;
  padding: 0;
  margin: 0;
  display: grid;
  gap: 12px;
}
.analysis-history li,
.analysis-preview {
  border: 1px solid var(--el-border-color-light);
  border-radius: 8px;
  padding: 16px;
}
.analysis-scroll {
  overflow-x: auto;
}
table {
  width: 100%;
  border-collapse: collapse;
  min-width: 350px;
  margin-top: 12px;
}
th,
td {
  padding: 12px 8px;
  border-bottom: 1px solid var(--el-border-color-light);
  text-align: right;
}
th:first-child,
td:first-child {
  text-align: left;
  overflow-wrap: anywhere;
}
@media (max-width: 540px) {
  .analysis-heading {
    flex-wrap: wrap;
  }
  .analysis-history li,
  .analysis-preview {
    padding: 12px;
  }
}
</style>
