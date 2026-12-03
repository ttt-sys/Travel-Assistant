<script setup lang="ts">
import { ElAlert, ElButton, ElInputNumber, ElTabPane, ElTabs, ElTag } from 'element-plus'
import { onMounted, onBeforeUnmount, ref } from 'vue'
import { api, user } from './api'
import { dateTime } from './types'

interface Limits {
  perUser: number
  perOrganization: number
}
interface Config {
  planning: Limits
  coordination: Limits
  analysis: Limits
  remoteExpense: Limits
  dailyBudgetCents: number
  pricedModel: string
  inputCentsPerMillion: number
  outputCentsPerMillion: number
  maxOutputTokens: number
}
interface Revision {
  revision: number
  config: Config
  reason: string
  createdAtMs: number
}
interface Admission {
  id: string
  kind: string
  runId: string
  resourceId: string
  traceId: string
  configRevision: number
  admittedAtMs: number
}
interface Call {
  id: string
  operation: string
  resourceId: string
  traceId: string
  configRevision: number
  status: string
  reservedCents: number
  chargedCents: number | null
  promptTokens: number | null
  completionTokens: number | null
  errorCode: string | null
  elapsedMs: number | null
}
interface Overview {
  current: Revision
  history: Revision[]
  admissions: Admission[]
  calls: Call[]
  budget: { day: string; limitCents: number; accountedCents: number; unknownCalls: number }
}
const result = ref<Overview | null>(null),
  draft = ref<Config | null>(null)
const reason = ref(''),
  error = ref(''),
  success = ref(''),
  busy = ref(false)
const tab = ref('settings'),
  rollbackTarget = ref<number | null>(null)
let active = true
const kinds = [
  { key: 'planning', label: '行程规划', max: 100 },
  { key: 'coordination', label: '助手协作', max: 100 },
  { key: 'analysis', label: '分析报表', max: 5 },
  { key: 'remoteExpense', label: '远程报销核对', max: 3 },
] as const
const money = (value: number) => `¥${(value / 100).toFixed(2)}`
function selectRollback(item: Revision) {
  success.value = ''
  error.value = ''
  rollbackTarget.value = item.revision
  draft.value = JSON.parse(JSON.stringify(item.config)) as Config
  tab.value = 'settings'
  document.querySelector('.runtime-form')?.scrollIntoView({ behavior: 'smooth', block: 'start' })
}
function cancelRollback() {
  rollbackTarget.value = null
  if (result.value) draft.value = JSON.parse(JSON.stringify(result.value.current.config)) as Config
}
async function reload() {
  const value = await api<Overview>('/runtime')
  if (!active) return
  result.value = value
  draft.value = structuredClone(value.current.config)
  rollbackTarget.value = null
}
async function load() {
  busy.value = true
  error.value = ''
  success.value = ''
  try {
    await reload()
  } catch (e) {
    if (active) error.value = (e as Error).message
  } finally {
    if (active) busy.value = false
  }
}
async function save() {
  if (!result.value || !draft.value || !reason.value.trim()) {
    error.value = '请填写变更原因'
    return
  }
  busy.value = true
  error.value = ''
  success.value = ''
  try {
    if (rollbackTarget.value !== null) {
      await api('/runtime/rollback', 'POST', {
        expectedRevision: result.value.current.revision,
        targetRevision: rollbackTarget.value,
        reason: reason.value.trim(),
      })
    } else {
      await api('/runtime', 'PUT', {
        expectedRevision: result.value.current.revision,
        config: draft.value,
        reason: reason.value.trim(),
      })
    }
    if (!active) return
    success.value = '配置已发布；新任务使用新版本，历史任务记录保留。'
    rollbackTarget.value = null
    reason.value = ''
    await reload()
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
  <section class="runtime-page">
    <header class="runtime-heading">
      <div>
        <h1>运行治理</h1>
        <p class="muted">组织限额、模型预算与运行配置历史</p>
      </div>
      <el-button v-if="user?.role === 'ADMIN'" :disabled="busy" @click="load">刷新</el-button>
    </header>
    <nav v-if="user?.role === 'ADMIN'" class="runtime-actions" aria-label="运行治理功能">
      <RouterLink to="/runtime/releases">统一发布包与回滚</RouterLink>
      <RouterLink to="/runtime/metrics">查看全量运行指标</RouterLink>
    </nav>
    <el-alert
      v-if="user?.role !== 'ADMIN'"
      title="此页面仅供组织管理员使用，请返回工作台。"
      type="info"
      :closable="false"
    />
    <template v-else>
      <el-alert v-if="error" :title="error" type="error" :closable="false" role="alert" />
      <el-alert v-if="success" :title="success" type="success" :closable="false" role="status" />
      <p v-if="busy && !result" role="status">正在读取运行配置…</p>
      <template v-if="result && draft">
        <section class="runtime-budget">
          <div>
            <span class="muted"
              >组织模型额度 <time>{{ result.budget.day }}</time></span
            >
            <p>
              <strong>{{ money(result.budget.accountedCents) }}</strong> /
              {{ money(result.budget.limitCents) }}
            </p>
          </div>
          <p>
            已计入估算费用及未知调用的预占。<br />{{ result.budget.unknownCalls }}
            次用量未确认；演示调用费用为零。
          </p>
          <el-tag type="info">当前配置 v{{ result.current.revision }}</el-tag>
        </section>
        <el-tabs v-model="tab">
          <el-tab-pane label="限额与版本" name="settings">
            <form class="runtime-form panel" @submit.prevent="save">
              <div class="runtime-settings-grid">
                <section class="runtime-settings-section">
                  <h2>未结束任务上限</h2>
                  <p class="muted">
                    包含排队、执行和人工等待。调低限额不会终止已有任务；达到上限后拒绝新任务。
                  </p>
                  <div class="runtime-limit-head">
                    <span>任务类型</span><span>每人</span><span>每组织</span>
                  </div>
                  <div v-for="kind in kinds" :key="kind.key" class="runtime-limit-row">
                    <strong>{{ kind.label }}</strong
                    ><el-input-number
                      v-model="draft[kind.key].perUser"
                      :min="1"
                      :max="kind.max"
                      :aria-label="`${kind.label}每人上限`"
                      :disabled="busy || rollbackTarget !== null"
                      controls-position="right"
                    /><el-input-number
                      v-model="draft[kind.key].perOrganization"
                      :min="1"
                      :max="1000"
                      :aria-label="`${kind.label}组织上限`"
                      :disabled="busy || rollbackTarget !== null"
                      controls-position="right"
                    />
                  </div>
                </section>
                <section class="runtime-settings-section">
                  <h2>模型预算</h2>
                  <p class="muted">
                    真实模型启用前需填写匹配的模型名称和供应商单价。预算为零会阻止真实模型调用。此处为估算控制，不是供应商账单。
                  </p>
                  <fieldset :disabled="busy || rollbackTarget !== null" class="runtime-fields">
                    <label
                      >模型名称<input
                        v-model="draft.pricedModel"
                        maxlength="100"
                        placeholder="稍后配置真实模型"
                    /></label>
                    <label
                      >每日预算（分）<input
                        v-model.number="draft.dailyBudgetCents"
                        type="number"
                        min="0"
                        max="1000000"
                        step="1"
                        required
                    /></label>
                    <label
                      >输入单价（分 / 百万 Token）<input
                        v-model.number="draft.inputCentsPerMillion"
                        type="number"
                        min="0"
                        max="1000000"
                        step="1"
                        required
                    /></label>
                    <label
                      >输出单价（分 / 百万 Token）<input
                        v-model.number="draft.outputCentsPerMillion"
                        type="number"
                        min="0"
                        max="1000000"
                        step="1"
                        required
                    /></label>
                    <label
                      >单次输出 Token 上限<input
                        v-model.number="draft.maxOutputTokens"
                        type="number"
                        min="128"
                        max="4096"
                        step="1"
                        required
                    /></label>
                  </fieldset>
                </section>
              </div>
              <el-alert
                v-if="rollbackTarget !== null"
                :title="`将复制 v${rollbackTarget} 的配置发布为新版本。当前表单修改不会提交。`"
                type="warning"
                :closable="false"
              />
              <label class="runtime-reason"
                >变更原因<input
                  v-model="reason"
                  maxlength="200"
                  required
                  placeholder="说明调整或回滚的原因"
                  :disabled="busy"
              /></label>
              <div class="runtime-actions">
                <el-button type="primary" native-type="submit" :loading="busy">{{
                  rollbackTarget === null ? '发布新版本' : `确认回滚至 v${rollbackTarget}`
                }}</el-button
                ><el-button v-if="rollbackTarget !== null" :disabled="busy" @click="cancelRollback"
                  >取消回滚</el-button
                >
              </div>
            </form>
            <section class="panel runtime-history">
              <h2>配置历史（最近 30 次）</h2>
              <p v-if="!result.history.length" class="muted">尚未发布变更，正在使用初始配置。</p>
              <article v-for="item in result.history" :key="item.revision">
                <div>
                  <strong>v{{ item.revision }}</strong> /
                  {{
                    item.createdAtMs
                      ? dateTime(new Date(item.createdAtMs).toISOString())
                      : '系统初始版本'
                  }}
                  <p>{{ item.reason }}</p>
                  <small
                    >规划 {{ item.config.planning.perUser }}/{{
                      item.config.planning.perOrganization
                    }}
                    / 协作 {{ item.config.coordination.perUser }}/{{
                      item.config.coordination.perOrganization
                    }}
                    / 日预算 {{ money(item.config.dailyBudgetCents) }}</small
                  >
                </div>
                <el-button
                  :disabled="busy || item.revision === result.current.revision"
                  @click="selectRollback(item)"
                  >选择回滚</el-button
                >
              </article>
            </section>
          </el-tab-pane>
          <el-tab-pane label="任务准入记录" name="tasks"
            ><section class="panel runtime-records">
              <h2>最近 50 次任务准入</h2>
              <p class="muted">
                包含创建与人工恢复；这里仅显示本组织脱敏编号。重复请求不新增记录。
              </p>
              <p v-if="!result.admissions.length">暂无准入记录。新建任务后会显示在这里。</p>
              <article v-for="item in result.admissions" :key="item.id">
                <strong>{{ item.kind }} / 配置 v{{ item.configRevision }}</strong
                ><span>{{ dateTime(new Date(item.admittedAtMs).toISOString()) }}</span>
                <dl>
                  <dt>任务</dt>
                  <dd>{{ item.runId }}</dd>
                  <dt>申请</dt>
                  <dd>{{ item.resourceId }}</dd>
                  <dt>追踪号</dt>
                  <dd>{{ item.traceId }}</dd>
                </dl>
              </article>
            </section></el-tab-pane
          >
          <el-tab-pane label="模型调用记录" name="calls"
            ><section class="panel runtime-records">
              <h2>最近 50 次模型调用</h2>
              <p class="muted">
                “未知”表示未取得供应商用量，仍占用预留额度。运行中断的记录不会自动标为成功。
              </p>
              <p v-if="!result.calls.length">暂无模型调用记录。</p>
              <article v-for="item in result.calls" :key="item.id">
                <strong>{{ item.operation }} / {{ item.status }}</strong>
                <p>
                  预占 {{ money(item.reservedCents) }} / 估算
                  {{ item.chargedCents === null ? '未知' : money(item.chargedCents) }} / 用量
                  {{ item.promptTokens ?? '未知' }} / {{ item.completionTokens ?? '未知' }} Token /
                  {{ item.elapsedMs === null ? '耗时未知' : `${item.elapsedMs} ms` }}
                </p>
                <p v-if="item.errorCode" class="runtime-error">{{ item.errorCode }}</p>
                <dl>
                  <dt>业务编号</dt>
                  <dd>{{ item.resourceId }}</dd>
                  <dt>追踪号</dt>
                  <dd>{{ item.traceId }}</dd>
                  <dt>配置</dt>
                  <dd>v{{ item.configRevision }}</dd>
                </dl>
              </article>
            </section></el-tab-pane
          >
        </el-tabs>
      </template>
    </template>
  </section>
</template>

<style scoped>
.runtime-page {
  max-width: 100%;
  margin: 0 auto;
}
.runtime-heading,
.runtime-budget,
.runtime-history article {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-ml);
}
.runtime-heading {
  margin-bottom: var(--space-lg);
}
.runtime-heading h1 {
  font-size: 26px;
  margin: var(--space-xs) 0;
}
.runtime-page :deep(.el-alert) {
  margin-bottom: var(--space-md);
}
.runtime-budget {
  padding: var(--space-ml) var(--space-lg);
  background: var(--color-paper-3);
  border: 0;
  border-radius: 8px;
  margin: var(--space-ml) 0;
}
.runtime-budget p {
  margin: var(--space-xs) 0;
  font-size: 13px;
  line-height: 1.7;
}
.runtime-budget strong {
  font-size: 26px;
}
.runtime-form,
.runtime-history,
.runtime-records {
  padding: var(--space-lg) 0;
  margin-bottom: var(--space-lg);
}
h2 {
  font-size: 18px;
  margin: 0 0 var(--space-sm);
}
.runtime-form h2:not(:first-child) {
  margin-top: var(--space-lg);
}
.runtime-limit-head,
.runtime-limit-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 100px 100px;
  gap: var(--space-md);
  align-items: center;
  padding: var(--space-sm) 0;
  border-bottom: 1px solid var(--color-selection);
}
.runtime-limit-head {
  color: var(--color-muted);
  font-size: 13px;
}
.runtime-limit-row :deep(.el-input-number) {
  width: 100%;
}
.runtime-fields {
  border: 0;
  padding: 0;
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: var(--space-md);
}
label {
  display: flex;
  flex-direction: column;
  gap: var(--space-xs);
  font-size: 13px;
  color: var(--color-ink-2);
}
input {
  min-width: 0;
  width: 100%;
  box-sizing: border-box;
  border: 1px solid var(--color-field-border);
  border-radius: 6px;
  padding: var(--space-sm) var(--space-sm);
  font: inherit;
  color: var(--color-ink);
  background: var(--color-paper);
}
input:focus-visible {
  outline: 2px solid var(--color-accent);
  outline-offset: 2px;
}
.runtime-reason {
  margin: var(--space-lg) 0 var(--space-md);
}
.runtime-actions > a {
  display: inline-flex;
  align-items: center;
  min-height: 44px;
}
.runtime-actions {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-xs);
}
.runtime-history article,
.runtime-records article {
  padding: var(--space-md) 0;
  border-bottom: 1px solid var(--color-selection);
}
.runtime-history p {
  margin: var(--space-xs) 0;
  overflow-wrap: anywhere;
}
.runtime-history small {
  color: var(--color-muted);
}
.runtime-history > .el-button {
  margin-top: var(--space-md);
}
.runtime-records article > span {
  display: block;
  margin-top: var(--space-xs);
  color: var(--color-muted);
  font-size: 12px;
}
dl {
  display: grid;
  grid-template-columns: 70px 1fr;
  gap: var(--space-xs);
  font-size: 12px;
}
dt {
  color: var(--color-muted);
}
dd {
  margin: 0;
  overflow-wrap: anywhere;
  font-family: var(--font-outlier);
}
.runtime-error {
  color: var(--color-error);
}
@media (max-width: 640px) {
  .runtime-heading {
    align-items: flex-start;
  }
  .runtime-heading h1 {
    font-size: 22px;
  }
  .runtime-budget {
    flex-wrap: wrap;
    padding: var(--space-md);
    gap: var(--space-xs);
  }
  .runtime-budget p {
    margin: 0;
  }
  .runtime-form,
  .runtime-history,
  .runtime-records {
    padding: var(--space-md);
  }
  .runtime-fields {
    grid-template-columns: 1fr;
  }
  .runtime-limit-head,
  .runtime-limit-row {
    grid-template-columns: minmax(0, 1fr) 76px 76px;
    gap: var(--space-xs);
    font-size: 12px;
  }
  .runtime-limit-row :deep(.el-input__wrapper) {
    padding-left: var(--space-2xs);
  }
  .runtime-limit-row :deep(.el-input-number) {
    height: 46px;
  }
  .runtime-limit-row :deep(.el-input__inner) {
    height: 44px;
  }
  .runtime-history article {
    align-items: flex-start;
    flex-wrap: wrap;
  }
  .runtime-page :deep(.el-button) {
    min-height: 44px;
  }
  .runtime-page :deep(.el-tabs__item) {
    padding: 0 var(--space-sm);
  }
}
.runtime-settings-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: var(--space-xl);
}
.runtime-settings-section {
  min-width: 0;
}
.runtime-form {
  border-top: 1px solid var(--line);
}
.runtime-budget time {
  margin-left: var(--space-sm);
  font-size: var(--text-xs);
}
.runtime-budget strong {
  font-variant-numeric: tabular-nums;
}
.runtime-actions > a {
  padding: 0 var(--space-md);
  border: 1px solid var(--line);
  border-radius: var(--radius-control);
  background: var(--color-paper);
  color: var(--accent);
  font-size: var(--text-sm);
  white-space: nowrap;
}
.runtime-actions > a:hover {
  background: var(--color-selection);
}
.runtime-form .runtime-reason {
  border-top: 1px solid var(--line);
  padding-top: var(--space-lg);
}
.runtime-limit-head {
  font-size: var(--text-xs);
}
.runtime-history {
  border-top: 1px solid var(--line);
}
.runtime-history h2 {
  margin-top: var(--space-sm);
}
@media (max-width: 1200px) {
  .runtime-settings-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
@media (max-width: 640px) {
  .runtime-form,
  .runtime-history,
  .runtime-records {
    padding: var(--space-md) 0;
  }
  .runtime-limit-head,
  .runtime-limit-row {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: var(--space-sm);
  }
  .runtime-limit-head > span:first-child {
    display: none;
  }
  .runtime-limit-row > strong {
    grid-column: 1 / -1;
  }
  .runtime-limit-row :deep(.el-input-number) {
    height: 44px;
  }
  .runtime-limit-row :deep(.el-input__wrapper) {
    padding: 0 44px;
  }
  .runtime-limit-row :deep(.el-input-number__decrease),
  .runtime-limit-row :deep(.el-input-number__increase) {
    top: 0;
    bottom: 0;
    width: 44px;
    height: 44px;
    border: 1px solid var(--color-field-border);
  }
  .runtime-limit-row :deep(.el-input-number__decrease) {
    left: 0;
    right: auto;
    border-radius: var(--radius-control) 0 0 var(--radius-control);
  }
  .runtime-limit-row :deep(.el-input-number__increase) {
    right: 0;
    border-radius: 0 var(--radius-control) var(--radius-control) 0;
  }
}
</style>
