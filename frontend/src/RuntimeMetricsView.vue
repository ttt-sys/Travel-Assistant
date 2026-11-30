<script setup lang="ts">
import { ElAlert, ElButton } from 'element-plus'
import { ref, onMounted, onBeforeUnmount } from 'vue'
import { api, user } from './api'
interface Duration {
  samples: number
  unknown: number
  averageMs: number | null
  maximumMs: number | null
}
interface Task {
  kind: string
  total: number
  states: Record<string, number>
  successRate: number | null
  queueWait: Duration
  lifecycle: Duration
  steps: Duration
  errors: Record<string, number>
}
interface Overview {
  observedAtMs: number
  tasks: Task[]
  calls: {
    operation: string
    status: string
    count: number
    averageMs: number | null
    promptTokens: number | null
    completionTokens: number | null
    unknownUsageCalls: number
    accountedCents: number
  }[]
  tools: { capability: string; status: string; count: number; averageMs: number | null }[]
  modelErrors: { code: string; count: number }[]
}
const result = ref<Overview | null>(null),
  error = ref(''),
  busy = ref(false)
const names: Record<string, string> = {
  PLANNING: '行程规划',
  COORDINATION: '助手协作',
  ANALYSIS: '分析报表',
  REMOTE_EXPENSE: '远程报销核对',
}
const states: Record<string, string> = {
  QUEUED: '排队',
  RUNNING: '执行中',
  SUCCEEDED: '成功',
  FAILED: '失败',
  CANCELLED: '取消',
  WAITING_USER: '待确认',
  WAITING_CONFIRMATION: '待确认',
  WAITING_RETRY: '待恢复',
  EXPIRED: '已过期',
  SUBMITTING: '委派中',
  REMOTE_RUNNING: '远端执行中',
  CANCEL_REQUESTED: '取消中',
}
const duration = (value: number | null) =>
  value === null
    ? '未记录'
    : value < 1000
      ? `${Math.round(value)} ms`
      : `${(value / 1000).toFixed(2)} s`
let active = true
async function load() {
  busy.value = true
  error.value = ''
  try {
    const value = await api<Overview>('/runtime/metrics')
    if (active) result.value = value
  } catch (e) {
    if (active) error.value = (e as Error).message
  } finally {
    if (active) busy.value = false
  }
}
onMounted(() => {
  if (user.value?.role === 'ADMIN') void load()
})
onBeforeUnmount(() => {
  active = false
})
</script>
<template>
  <section class="metrics-page">
    <RouterLink to="/runtime">← 返回运行治理</RouterLink>
    <header>
      <div>
        <p class="eyebrow teal">运行指标</p>
        <h1>从真实执行记录，定位等待与失败</h1>
        <p class="muted">统计本组织全部持久化记录，不使用最近50条估算总量。</p>
      </div>
      <el-button v-if="user?.role === 'ADMIN'" :disabled="busy" @click="load">刷新指标</el-button>
    </header>
    <el-alert
      v-if="user?.role !== 'ADMIN'"
      title="仅组织管理员可以查看运行指标。"
      type="info"
      :closable="false"
    />
    <template v-else
      ><el-alert v-if="error" :title="error" type="error" :closable="false" role="alert" />
      <p v-if="busy && !result" role="status">正在汇总本组织记录…</p>
      <template v-if="result"
        ><p class="muted">
          快照时间 {{ new Date(result.observedAtMs).toLocaleString() }} · 成功率 = 成功 /（成功 +
          失败），等待、取消与过期不计入分母。
        </p>
        <p class="muted">
          规划与协作按当前保留步骤计算等待，重试可能覆盖早期记录。旧分析和远程任务未记录首次执行时间时，显示未知。
        </p>
        <section v-for="task in result.tasks" :key="task.kind" class="metric-panel">
          <header>
            <h2>{{ names[task.kind] }}</h2>
            <strong
              >{{ task.total }} 个任务 ·
              {{
                task.successRate === null
                  ? '尚无已结算成功率'
                  : `${task.successRate.toFixed(1)}% 成功率`
              }}</strong
            >
          </header>
          <p v-if="task.total === 0" class="muted">暂无任务记录。</p>
          <template v-else
            ><p class="metric-states">
              <span v-for="(count, state) in task.states" :key="state"
                >{{ states[state] ?? state }} {{ count }}</span
              >
            </p>
            <div class="metric-durations">
              <div>
                <h3>开始执行前等待</h3>
                <strong>{{ duration(task.queueWait.averageMs) }}</strong>
                <p>
                  最大 {{ duration(task.queueWait.maximumMs) }}<br />{{
                    task.queueWait.samples
                  }}
                  个已记录 · {{ task.queueWait.unknown }} 个未知或未开始
                </p>
              </div>
              <div>
                <h3>终态任务生命周期</h3>
                <strong>{{ duration(task.lifecycle.averageMs) }}</strong>
                <p>
                  从创建至结束，包含人工等待和重试。<br />{{ task.lifecycle.samples }} 个已结束任务
                </p>
              </div>
              <div>
                <h3>已保留步骤耗时</h3>
                <strong>{{ duration(task.steps.averageMs) }}</strong>
                <p>
                  {{ task.steps.samples }} 个已完成步骤<br />{{ task.steps.unknown }}
                  个未完成或未记录
                </p>
              </div>
            </div>
            <p v-if="Object.keys(task.errors).length" class="metric-errors">
              错误分类：<span v-for="(count, code) in task.errors" :key="code"
                >{{ code }} × {{ count }}　</span
              >
            </p></template
          >
        </section>
        <section class="metric-panel">
          <h2>模型调用汇总</h2>
          <p class="muted">
            从预算审计开始记录。DEMO为零Token和零费用；缺失usage保持未知。金额包含未知调用预占，不是供应商账单。
          </p>
          <p v-if="!result.calls.length">暂无模型调用记录。</p>
          <div v-else class="metric-table" tabindex="0" aria-label="模型调用汇总表">
            <table>
              <thead>
                <tr>
                  <th>操作 / 状态</th>
                  <th>次数</th>
                  <th>平均耗时</th>
                  <th>输入 / 输出Token</th>
                  <th>未知用量</th>
                  <th>预算记账</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="row in result.calls" :key="row.operation + row.status">
                  <td>{{ row.operation }}<br />{{ states[row.status] ?? row.status }}</td>
                  <td>{{ row.count }}</td>
                  <td>{{ duration(row.averageMs) }}</td>
                  <td>{{ row.promptTokens ?? '未知' }} / {{ row.completionTokens ?? '未知' }}</td>
                  <td>{{ row.unknownUsageCalls }} 次</td>
                  <td>¥{{ (row.accountedCents / 100).toFixed(2) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-if="result.modelErrors.length">
            错误分类：<span v-for="item in result.modelErrors" :key="item.code"
              >{{ item.code }} × {{ item.count }}　</span
            >
          </p>
        </section>
        <section class="metric-panel">
          <h2>辅助能力调用汇总</h2>
          <p v-if="!result.tools.length">暂无辅助能力调用。</p>
          <div v-else class="metric-table" tabindex="0" aria-label="辅助能力调用汇总表">
            <table>
              <thead>
                <tr>
                  <th>能力</th>
                  <th>状态</th>
                  <th>次数</th>
                  <th>平均耗时</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="row in result.tools" :key="row.capability + row.status">
                  <td>{{ row.capability }}</td>
                  <td>{{ states[row.status] ?? row.status }}</td>
                  <td>{{ row.count }}</td>
                  <td>{{ duration(row.averageMs) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </section>
      </template></template
    >
  </section>
</template>
<style scoped>
.metrics-page > a {
  display: inline-flex;
  align-items: center;
  min-height: 44px;
}
.metrics-page {
  max-width: 1100px;
  margin: auto;
}
.metrics-page > header,
.metric-panel > header {
  display: flex;
  justify-content: space-between;
  align-items: start;
  gap: 20px;
  margin: 24px 0;
}
.metrics-page h1 {
  font-size: 25px;
  margin: 8px 0;
}
.metric-panel {
  background: white;
  border: 1px solid var(--line);
  border-radius: 8px;
  padding: 24px;
  margin: 20px 0;
}
.metric-panel > header {
  margin: 0 0 16px;
}
.metric-panel h2 {
  font-size: 18px;
  margin: 0;
}
.metric-panel h3 {
  font-size: 13px;
  font-weight: 500;
  color: var(--muted);
}
.metric-states {
  display: flex;
  flex-wrap: wrap;
  gap: 10px 20px;
  font-size: 13px;
}
.metric-durations {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  border-top: 1px solid var(--line);
  gap: 20px;
}
.metric-durations strong {
  font-size: 22px;
  color: #28644f;
}
.metric-durations p {
  font-size: 12px;
  color: var(--muted);
  line-height: 1.8;
}
.metric-errors {
  font-size: 13px;
  color: #9c4934;
  overflow-wrap: anywhere;
}
.metric-table {
  overflow: auto;
  max-width: 100%;
  margin-top: 18px;
}
table {
  width: 100%;
  border-collapse: collapse;
  font-size: 13px;
}
th,
td {
  text-align: left;
  white-space: nowrap;
  padding: 12px;
  border-bottom: 1px solid var(--line);
}
th {
  background: #edf3ef;
  color: #456458;
}
.metric-table:focus-visible {
  outline: 2px solid #23735b;
}
@media (max-width: 640px) {
  .metrics-page h1 {
    font-size: 22px;
  }
  .metric-panel {
    padding: 16px;
  }
  .metric-panel > header {
    flex-direction: column;
    gap: 10px;
  }
  .metric-durations {
    grid-template-columns: 1fr;
    gap: 0;
  }
  .metric-durations > div {
    border-bottom: 1px solid var(--line);
  }
  .metrics-page :deep(.el-button) {
    min-height: 44px;
  }
}
</style>
