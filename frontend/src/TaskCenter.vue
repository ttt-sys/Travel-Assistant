<script setup lang="ts">
import { ElAlert, ElButton, ElInput, ElOption, ElSelect } from 'element-plus'
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { api, user } from './api'
import { dateTime } from './types'

type Kind = 'PLANNING' | 'COORDINATION' | 'ANALYSIS' | 'REMOTE_EXPENSE'
interface Task {
  id: string
  kind: Kind
  tripId: string
  status: string
  updatedAtMs: number
}
interface Result {
  records: { items: Task[]; total: number; page: number; pageSize: number }
  counts: {
    total: number
    active: number
    waiting: number
    succeeded: number
    failed: number
    cancelled: number
    expired: number
  }
}
const route = useRoute()
const router = useRouter()
const result = ref<Result | null>(null)
const query = ref('')
const state = ref('ALL')
const page = ref(0)
const loading = ref(false)
const error = ref('')
let generation = 0
let disposed = false
const filters = [
  { id: 'ALL', name: '全部任务' },
  { id: 'ACTIVE', name: '执行中' },
  { id: 'WAITING', name: '等待处理' },
  { id: 'FAILED', name: '失败' },
  { id: 'SUCCEEDED', name: '成功' },
  { id: 'CANCELLED', name: '已取消' },
  { id: 'EXPIRED', name: '已过期' },
]
const kinds: Record<Kind, string> = {
  PLANNING: '行程规划',
  COORDINATION: '助手协作',
  ANALYSIS: '分析报表',
  REMOTE_EXPENSE: '远程报销核对',
}
const statuses: Record<string, string> = {
  QUEUED: '等待执行',
  RUNNING: '执行中',
  SUBMITTING: '正在委派',
  REMOTE_RUNNING: '远程执行中',
  CANCEL_REQUESTED: '正在确认取消',
  WAITING_USER: '等待人工确认',
  WAITING_CONFIRMATION: '等待人工确认',
  WAITING_RETRY: '等待恢复',
  FAILED: '失败',
  SUCCEEDED: '成功',
  CANCELLED: '已取消',
  EXPIRED: '已过期',
}
const successRate = computed(() => {
  const counts = result.value?.counts
  if (!counts || counts.succeeded + counts.failed === 0) return '暂无已结算任务'
  return `${((100 * counts.succeeded) / (counts.succeeded + counts.failed)).toFixed(1)}%`
})
/** 只读刷新不重放任何任务；条件变化时丢弃旧响应。 */
async function load() {
  const current = ++generation
  loading.value = true
  error.value = ''
  try {
    const params = new URLSearchParams({
      page: String(page.value),
      state: state.value,
      query: query.value,
    })
    const response = await api<Result>(`/workspace/tasks?${params}`)
    if (!disposed && current === generation) result.value = response
  } catch (failure) {
    if (!disposed && current === generation) error.value = (failure as Error).message
  } finally {
    if (!disposed && current === generation) loading.value = false
  }
}
function search(nextPage = 0) {
  const target = {
    path: '/tasks',
    query: { page: String(nextPage), state: state.value, query: query.value.trim() },
  }
  if (router.resolve(target).fullPath === route.fullPath) void load()
  else void router.push(target)
}
function taskLink(task: Task) {
  const key = {
    PLANNING: 'planner',
    COORDINATION: 'coordination',
    ANALYSIS: 'analysis',
    REMOTE_EXPENSE: 'remote',
  }[task.kind]
  return {
    path: `/trips/${task.tripId}`,
    query: {
      [key]: task.id,
      tab:
        task.kind === 'REMOTE_EXPENSE'
          ? 'expense'
          : task.kind === 'ANALYSIS'
            ? 'analysis'
            : 'itinerary',
    },
  }
}
watch(
  () => route.fullPath,
  () => {
    const value = Number(route.query.page ?? 0)
    page.value = Number.isInteger(value) && value >= 0 && value <= 1000 ? value : 0
    state.value = filters.some((filter) => filter.id === route.query.state)
      ? String(route.query.state)
      : 'ALL'
    query.value = typeof route.query.query === 'string' ? route.query.query : ''
    if (user.value?.role !== 'ADMIN') void load()
  },
  { immediate: true },
)
onBeforeUnmount(() => {
  disposed = true
  generation++
})
</script>

<template>
  <div class="page-heading">
    <div>
      <p class="eyebrow teal">TASK WORKSPACE</p>
      <h1>任务中心</h1>
      <p class="muted">找到你发起的任务，回到对应差旅单继续处理。</p>
    </div>
    <el-button v-if="user?.role !== 'ADMIN'" :loading="loading" @click="load">刷新任务</el-button>
  </div>
  <section v-if="user?.role === 'ADMIN'" class="surface task-empty">
    <h2>组织管理身份不读取差旅任务</h2>
    <p>请使用能力与工具页面查看组织配置和脱敏调用审计。</p>
    <RouterLink to="/capabilities">打开能力与工具 →</RouterLink>
  </section>
  <template v-else>
    <section v-if="result" class="task-summary" aria-label="实际任务统计">
      <div>
        <small>本人可见任务</small><strong>{{ result.counts.total }}</strong>
      </div>
      <div>
        <small>执行中 / 等待处理</small
        ><strong>{{ result.counts.active }} / {{ result.counts.waiting }}</strong>
      </div>
      <div>
        <small>成功 / 失败</small
        ><strong>{{ result.counts.succeeded }} / {{ result.counts.failed }}</strong>
      </div>
      <div>
        <small>已结算任务成功率</small><strong>{{ successRate }}</strong>
      </div>
      <p>统计全部可见记录，不受下方筛选影响。成功率仅计算成功与失败，等待、取消及过期不计入。</p>
    </section>
    <section class="surface task-surface" :aria-busy="loading">
      <form class="task-filters" @submit.prevent="search()">
        <label
          >任务状态<el-select v-model="state" aria-label="任务状态"
            ><el-option
              v-for="filter in filters"
              :key="filter.id"
              :value="filter.id"
              :label="filter.name" /></el-select
        ></label>
        <label class="task-query"
          >任务或申请编号<el-input
            v-model="query"
            maxlength="36"
            clearable
            placeholder="粘贴完整编号"
            aria-label="任务或申请编号"
        /></label>
        <el-button native-type="submit" type="primary" :disabled="loading">查询</el-button>
      </form>
      <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
      <div v-if="loading" class="task-empty" role="status">正在读取任务记录…</div>
      <div v-else-if="!error && !result?.records.items.length" class="task-empty">
        <h2>没有符合条件的任务</h2>
        <p>可以调整筛选，或从差旅单中发起规划和核对。</p>
        <RouterLink to="/">返回差旅工作台 →</RouterLink>
      </div>
      <ul v-else-if="!error" class="task-records">
        <li v-for="task in result?.records.items" :key="`${task.kind}:${task.id}`">
          <div>
            <strong>{{ kinds[task.kind] }}</strong>
            <p class="task-id">任务 {{ task.id }}</p>
            <small>更新于 {{ dateTime(new Date(task.updatedAtMs).toISOString()) }}</small>
          </div>
          <span
            :class="[
              'task-status',
              { attention: ['FAILED', 'WAITING_RETRY'].includes(task.status) },
            ]"
            >{{ statuses[task.status] || task.status }}</span
          >
          <RouterLink :to="taskLink(task)" class="task-open">查看任务 →</RouterLink>
        </li>
      </ul>
      <div class="pagination">
        <el-button :disabled="page === 0 || loading" @click="search(page - 1)">上一页</el-button
        ><span>第 {{ page + 1 }} 页 · {{ result?.records.total ?? 0 }} 条</span
        ><el-button
          :disabled="loading || page >= 1000 || (page + 1) * 25 >= (result?.records.total ?? 0)"
          @click="search(page + 1)"
          >下一页</el-button
        >
      </div>
    </section>
    <p class="muted task-note">
      任务记录来自数据库。DEMO 任务不调用付费模型；此处不把任务数当作 Token 用量或实际模型费用。
    </p>
  </template>
</template>

<style scoped>
.task-summary {
  display: flex;
  flex-wrap: wrap;
  gap: 20px 36px;
  margin-bottom: 22px;
  padding: 20px 0;
  border-block: 1px solid var(--line);
}
.task-summary div {
  display: grid;
  gap: 7px;
}
.task-summary strong {
  font-size: 21px;
  font-variant-numeric: tabular-nums;
}
.task-summary small,
.task-summary p,
.task-records small {
  color: var(--muted);
}
.task-summary p {
  flex-basis: 100%;
  margin: 0;
  font-size: 12px;
  line-height: 1.6;
}
.task-surface {
  padding: 22px;
}
.task-filters {
  display: flex;
  align-items: end;
  gap: 14px;
  margin-bottom: 22px;
}
.task-filters label {
  display: grid;
  gap: 8px;
  width: 180px;
  font-size: 13px;
}
.task-filters .task-query {
  flex: 1;
  max-width: 440px;
}
.task-records {
  padding: 0;
  list-style: none;
  margin: 0;
}
.task-records li {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 150px 110px;
  gap: 16px;
  align-items: center;
  padding: 22px 0;
  border-top: 1px solid var(--line);
}
.task-id {
  overflow-wrap: anywhere;
  color: var(--muted);
  font-size: 12px;
}
.task-open,
.task-empty a {
  display: inline-flex;
  min-height: 44px;
  align-items: center;
  color: var(--accent);
  font-weight: 600;
}
.task-status {
  font-size: 13px;
}
.attention {
  color: #975c18;
  font-weight: 600;
}
.task-empty {
  padding: 40px 20px;
  text-align: center;
}
.task-empty h2 {
  font-size: 20px;
}
.task-note {
  line-height: 1.6;
  font-size: 12px;
}
.task-open:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 3px;
}
@media (max-width: 760px) {
  .task-surface {
    padding: 16px;
  }
  .task-summary {
    gap: 20px;
  }
  .task-summary div {
    flex-basis: calc(50% - 10px);
  }
  .task-summary strong {
    font-size: 18px;
  }
  .task-filters {
    flex-wrap: wrap;
  }
  .task-filters label,
  .task-filters .task-query {
    width: 100%;
    flex-basis: 100%;
  }
  .task-records li {
    grid-template-columns: minmax(0, 1fr) auto;
    gap: 8px;
  }
  .task-records li > div {
    grid-column: 1 / -1;
  }
  .task-surface :deep(.el-button),
  .task-surface :deep(.el-input__wrapper),
  .task-surface :deep(.el-input__inner),
  .task-surface :deep(.el-select__wrapper) {
    min-height: 44px;
  }
}
</style>
