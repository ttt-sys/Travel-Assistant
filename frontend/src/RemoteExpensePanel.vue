<script setup lang="ts">
import { ElAlert, ElButton, ElTag } from 'element-plus'
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { api, attachmentRequest } from './api'
import { useTaskLocation } from './task-location'
import { dateTime, money, type Trip } from './types'

type State =
  | 'QUEUED'
  | 'SUBMITTING'
  | 'REMOTE_RUNNING'
  | 'WAITING_RETRY'
  | 'CANCEL_REQUESTED'
  | 'CANCELLED'
  | 'SUCCEEDED'
  | 'FAILED'
interface Finding {
  code: string
  lineIndex: number
}
interface Review {
  totalCents: number
  receiptCount: number
  findings: Finding[]
}
interface Task {
  id: string
  tripId: string
  tripVersion: number
  status: State
  remoteTaskId: string | null
  remoteState: string | null
  recoveryCount: number
  cancelRequested: boolean
  errorCode: string | null
  createdAtMs: number
  result: Review | null
}
const props = defineProps<{ trip: Trip; active: boolean }>()
const tasks = ref<Task[]>([])
const configured = ref(false)
const loaded = ref(false)
const busy = ref(false)
const error = ref('')
const connection = ref('')
const location = useTaskLocation('remote')
const selectedId = computed({
  get: () => location.selectedId.value || null,
  set: location.remember,
})
const selected = computed(() => tasks.value.find((task) => task.id === selectedId.value))
const names: Record<State, string> = {
  QUEUED: '等待委派',
  SUBMITTING: '正在联系报销助手',
  REMOTE_RUNNING: '远程核对中',
  WAITING_RETRY: '通信中断，等待恢复',
  CANCEL_REQUESTED: '正在确认取消',
  CANCELLED: '已取消',
  SUCCEEDED: '核对完成',
  FAILED: '核对失败',
}
const remoteNames: Record<string, string> = {
  submitted: '已接单',
  working: '核对中',
  completed: '已完成',
  failed: '失败',
  canceled: '已取消',
  rejected: '已拒绝',
}
const errors: Record<string, string> = {
  A2A_UNAVAILABLE: '独立报销服务暂时不可用。服务恢复后，可继续查询原任务。',
  A2A_AUTHENTICATION: '服务认证失败，请联系管理员核对配置后恢复。',
  A2A_WAIT_LIMIT: '等待超过 90 秒。检查服务状态后，可继续查询原任务。',
  A2A_CAPACITY: '远程服务任务已满，稍后恢复。',
  A2A_PROTOCOL: '远程回执未通过协议校验，请联系管理员检查。',
  A2A_RESULT_INVALID: '结果与费用快照不一致，已拒绝采用。',
  A2A_TASK_NOT_FOUND: '远程任务不存在，请检查独立服务的数据是否被清除。',
  TASK_ROLE_CHANGED: '账号角色已变化，请重新创建任务。',
}
function describe(finding: Finding): string {
  const labels: Record<string, string> = {
    BOOKING_REQUIRED: '尚无成功预订记录',
    EXPENSE_ITEMS_REQUIRED: '尚未保存报销费用明细',
    RECEIPT_REQUIRED: `第 ${finding.lineIndex + 1} 项费用缺少关联凭证`,
    DUPLICATE_RECEIPT: `第 ${finding.lineIndex + 1} 项费用重复使用凭证`,
    UNUSED_RECEIPT: '存在未关联费用的凭证',
    OVER_BUDGET: '费用合计超过申请预算',
  }
  return labels[finding.code] ?? '未识别的核对建议，请联系管理员'
}
const running = (task: Task) =>
  ['QUEUED', 'SUBMITTING', 'REMOTE_RUNNING', 'CANCEL_REQUESTED'].includes(task.status)
let disposed = false
let timer: number | undefined
// 响应丢失时保留同一请求键，后端找回原回执；申请版本变化则重新建立快照。
let pending: { version: number; requestId: string } | null = null
async function load() {
  const [config, history] = await Promise.all([
    api<{ configured: boolean }>('/a2a/expense/config'),
    api<Task[]>(`/trips/${props.trip.id}/remote-expense-runs`),
  ])
  if (disposed) return
  const id = selectedId.value
  if (id && !history.some((task) => task.id === id)) {
    const task = await api<Task>(`/remote-expense-runs/${encodeURIComponent(id)}`)
    if (disposed) return
    if (task.tripId !== props.trip.id) throw new Error('任务不属于当前申请，请从任务中心重新打开')
    history.unshift(task)
  }
  configured.value = config.configured
  tasks.value = history
  loaded.value = true
}
async function action(work: () => Promise<void>) {
  if (busy.value || disposed) return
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
async function start() {
  await action(async () => {
    if (pending?.version !== props.trip.version)
      pending = { version: props.trip.version, requestId: crypto.randomUUID() }
    const task = await api<Task>(`/trips/${props.trip.id}/remote-expense-runs`, 'POST', pending)
    pending = null
    if (disposed) return
    selectedId.value = task.id
    await load()
  })
}
async function change(task: Task, operation: 'resume' | 'cancel') {
  await action(async () => {
    await api(`/remote-expense-runs/${task.id}/${operation}`, 'POST')
    await load()
  })
}
async function discover() {
  await action(async () => {
    connection.value = ''
    await api('/a2a/expense/discover')
    if (!disposed) connection.value = '报销助手连接正常，支持费用与凭证关联核对。'
  })
}
async function download(task: Task) {
  await action(async () => {
    const response = await attachmentRequest(`/remote-expense-runs/${task.id}/download`)
    const blob = await response.blob()
    if (disposed) return
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = `报销核对-v${task.tripVersion}.json`
    link.click()
    window.setTimeout(() => URL.revokeObjectURL(url), 1000)
  })
}
async function poll() {
  if (disposed) return
  if (props.active && !busy.value && !error.value && tasks.value.some(running)) await action(load)
  if (!disposed) timer = window.setTimeout(poll, 2000)
}
watch(
  () => props.active,
  (active) => {
    if (active) void action(load)
  },
)
watch(location.selectedId, () => {
  if (!busy.value) void action(load)
})
onMounted(async () => {
  await action(load)
  if (!disposed) timer = window.setTimeout(poll, 2000)
})
onUnmounted(() => {
  disposed = true
  window.clearTimeout(timer)
})
</script>

<template>
  <section class="remote-expense" aria-label="独立报销助手">
    <div class="heading">
      <div>
        <h3>独立报销助手 <el-tag size="small" type="info">演示规则</el-tag></h3>
        <p class="muted">
          核对已保存的费用与凭证关联，结果供人工参考。不会提交报销或替代财务审批。
        </p>
      </div>
      <el-button :disabled="busy" @click="action(load)">刷新核对记录</el-button>
    </div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
    <el-alert
      v-if="loaded && !configured"
      title="独立报销服务尚未配置"
      description="配置完成后可发起远程核对；已保存的核对记录仍可查看。"
      type="info"
      :closable="false"
      show-icon
    />
    <div class="actions">
      <el-button type="primary" :disabled="busy || !configured" @click="start"
        >发起报销核对</el-button
      >
      <el-button :disabled="busy || !configured" @click="discover">检查服务连接</el-button>
    </div>
    <p v-if="connection" role="status" class="muted">{{ connection }}</p>
    <p v-if="!loaded && busy" role="status">正在读取核对记录…</p>
    <p v-else-if="loaded && !tasks.length" class="empty">
      还没有核对记录。即使材料未齐，也可以先核对缺少哪些内容。
    </p>
    <ol class="history" aria-live="polite">
      <li v-for="task in tasks" :key="task.id" :class="{ located: selectedId === task.id }">
        <p v-if="selectedId === task.id" class="muted">当前定位任务 · {{ task.id }}</p>
        <div class="heading">
          <strong>申请版本 {{ task.tripVersion }} · 报销核对</strong>
          <el-tag
            :type="
              task.status === 'SUCCEEDED'
                ? 'success'
                : ['FAILED', 'WAITING_RETRY'].includes(task.status)
                  ? 'warning'
                  : 'info'
            "
            >{{ names[task.status] }}</el-tag
          >
        </div>
        <p class="muted">
          {{ dateTime(new Date(task.createdAtMs).toISOString()) }} · 已恢复
          {{ task.recoveryCount }} / 3 次
        </p>
        <p v-if="task.tripVersion !== trip.version" class="muted">
          申请已更新，本结果仍对应版本 {{ task.tripVersion }} 的快照。
        </p>
        <p v-if="task.errorCode" role="status">
          {{ errors[task.errorCode] || '任务未完成，请查看状态或联系管理员。' }}
        </p>
        <p v-if="task.status === 'CANCEL_REQUESTED'" class="muted">
          正在查询远程结果并请求取消；即使远程已完成，也不再采用结果。
        </p>
        <div class="actions">
          <template v-if="task.status === 'SUCCEEDED'">
            <el-button
              :aria-expanded="selectedId === task.id"
              @click="selectedId = selectedId === task.id ? null : task.id"
              >{{ selectedId === task.id ? '收起核对结果' : '查看核对结果' }}</el-button
            >
            <el-button :disabled="busy" @click="download(task)">下载核对结果</el-button>
          </template>
          <el-button
            v-if="task.status === 'WAITING_RETRY' && task.recoveryCount < 3"
            :disabled="busy || !configured"
            @click="change(task, 'resume')"
            >{{ task.cancelRequested ? '继续确认取消' : '恢复原任务' }}</el-button
          >
          <el-button
            v-if="
              ['QUEUED', 'SUBMITTING', 'REMOTE_RUNNING'].includes(task.status) ||
              (task.status === 'WAITING_RETRY' && !task.cancelRequested)
            "
            :disabled="busy"
            @click="change(task, 'cancel')"
            >取消核对</el-button
          >
        </div>
        <p v-if="task.status === 'WAITING_RETRY' && task.recoveryCount >= 3" class="muted">
          已达到恢复上限，请联系管理员核查原任务。
        </p>
        <details>
          <summary>查看任务关联</summary>
          <dl>
            <dt>本地任务</dt>
            <dd>{{ task.id }}</dd>
            <dt>远程任务</dt>
            <dd>{{ task.remoteTaskId || '尚未取得远程回执' }}</dd>
            <dt>远程状态</dt>
            <dd>{{ remoteNames[task.remoteState || ''] || '待确认' }}</dd>
          </dl>
        </details>
        <section
          v-if="selected?.id === task.id && task.result"
          class="review"
          aria-label="核对结果"
        >
          <h4>费用 {{ money(task.result.totalCents) }} · 凭证 {{ task.result.receiptCount }} 份</h4>
          <ul v-if="task.result.findings.length">
            <li
              v-for="finding in task.result.findings"
              :key="`${finding.code}:${finding.lineIndex}`"
            >
              {{ describe(finding) }}
            </li>
          </ul>
          <p v-else>费用与凭证关联未发现缺项。票据真实性和费用合理性仍需人工核验。</p>
        </section>
      </li>
    </ol>
  </section>
</template>

<style scoped>
.located {
  outline: 2px solid var(--accent);
  outline-offset: 4px;
  overflow-wrap: anywhere;
}
.remote-expense {
  display: grid;
  gap: 16px;
  padding: 24px 0;
  border-top: 1px solid var(--line);
  min-width: 0;
}
.heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
h3,
h4 {
  margin: 0;
}
h3 .el-tag {
  margin-left: 8px;
}
p {
  line-height: 1.7;
  margin: 8px 0 0;
}
.actions {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  align-items: center;
}
.actions .el-button {
  margin: 0;
}
.remote-expense :deep(.el-button) {
  min-height: 44px;
  white-space: normal;
}
.history {
  list-style: none;
  padding: 0;
  margin: 0;
  display: grid;
  gap: 12px;
}
.history > li {
  padding: 16px;
  border: 1px solid var(--line);
  border-radius: 8px;
  min-width: 0;
}
.history .actions {
  margin: 12px 0;
}
.empty,
.review {
  background: var(--el-fill-color-light);
  border-radius: 8px;
  padding: 16px;
}
.review li {
  line-height: 1.8;
}
summary {
  cursor: pointer;
  color: var(--accent);
  min-height: 44px;
  align-content: center;
  font-size: 13px;
}
summary:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
}
dl {
  display: grid;
  grid-template-columns: 80px minmax(0, 1fr);
  gap: 8px;
  font-size: 12px;
}
dd {
  margin: 0;
  overflow-wrap: anywhere;
  font-variant-numeric: tabular-nums;
}
dt {
  color: var(--muted);
}
@media (max-width: 540px) {
  .history > li {
    padding: 12px;
  }
  .heading {
    align-items: flex-start;
  }
}
</style>
