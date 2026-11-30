<script setup lang="ts">
import { computed, defineAsyncComponent, ref, watch } from 'vue'
import { ElAlert, ElButton, ElIcon, ElMessageBox, ElOption, ElSelect } from 'element-plus'
import { Check, Clock, Close, Connection, MagicStick, Refresh } from '@element-plus/icons-vue'
import { dateTime, money } from './types'
import { isRunActive, runStatusNames, toolNames } from './agent-run'
import { useAgentRun } from './useAgentRun'

const ToolResultViewer = defineAsyncComponent(() => import('./ToolResultViewer.vue'))
const selectedTool = ref('')

const props = defineProps<{
  tripId: string
  tripVersion: number
  canPlan: boolean
  disabled?: boolean
}>()
const emit = defineEmits<{ updated: []; busy: [value: boolean] }>()
const transportSkill = ref<'rail' | 'flight'>('rail')
const {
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
} = useAgentRun(props, () => emit('updated'))
const canCancel = computed(
  () => run.value && (isRunActive(run.value.status) || run.value.status === 'WAITING_USER'),
)
const canRetry = computed(
  () =>
    run.value &&
    ['FAILED', 'CANCELLED'].includes(run.value.status) &&
    run.value.attempt < 3 &&
    isCurrentVersion.value &&
    props.canPlan,
)
const existingTaskHint = computed(() => {
  const current = currentVersionRun.value
  if (!current) return ''
  if (['FAILED', 'CANCELLED'].includes(current.status))
    return current.attempt >= 3
      ? '当前版本的任务已达到执行次数上限，请编辑申请后重新规划。'
      : '当前版本已有任务，请在任务记录中选择它，并从检查点恢复。'
  return '当前版本已有规划任务，请继续查看进度或确认候选。'
})
const connectionNames = {
  connecting: '连接进度中',
  connected: '实时进度已连接',
  reconnecting: '正在重连并补发',
  paused: '进度连接已暂停',
  idle: '进度已同步',
}
const stepStatusNames = { RUNNING: '执行中', SUCCEEDED: '已完成', FAILED: '未完成' }
watch(
  () => run.value?.id,
  () => {
    selectedTool.value = ''
  },
)
watch(busy, (value) => emit('busy', !!value))

function changeRun(id: string) {
  const selected = runs.value.find((item) => item.id === id)
  if (selected) selectRun(selected)
}

async function confirmPlans() {
  try {
    await ElMessageBox.confirm(
      '保存后将更新本申请的候选方案，并清除原来的方案选择。随后仍需选择一套方案并提交经理审批。',
      '确认保存候选方案',
      { confirmButtonText: '确认保存', cancelButtonText: '继续查看', type: 'info' },
    )
  } catch {
    return // 用户关闭确认框，不提交写操作。
  }
  await act('confirm')
}
</script>

<template>
  <section class="agent-run-panel" aria-labelledby="run-panel-title" :aria-busy="loading || !!busy">
    <div class="run-heading">
      <div>
        <p class="mini-label">可恢复的行程规划</p>
        <h2 id="run-panel-title">让每一步都有记录</h2>
        <p class="muted run-intro">演示决策 · 模拟报价 · 未调用大模型</p>
      </div>
      <el-select
        v-if="canPlan"
        v-model="transportSkill"
        aria-label="交通规划Skill"
        :disabled="!canStart"
        style="width: 155px"
      >
        <el-option label="高铁出行" value="rail" />
        <el-option label="机票出行 · 演示" value="flight" />
      </el-select>
      <el-button
        v-if="canPlan"
        type="primary"
        :icon="MagicStick"
        :disabled="!canStart"
        :loading="busy === 'create'"
        @click="startRun(transportSkill)"
      >
        {{ runs.length ? '新建规划任务' : '生成行程方案' }}
      </el-button>
    </div>
    <p v-if="canPlan && existingTaskHint" class="run-note">{{ existingTaskHint }}</p>

    <el-alert
      v-if="error"
      :title="error"
      type="error"
      :closable="false"
      show-icon
      class="run-alert"
    />
    <div v-if="loading && !run" class="run-empty" role="status">正在读取已保存的规划任务…</div>
    <div v-else-if="!run" class="run-empty">
      <p>
        {{
          error
            ? '任务记录暂时无法读取，请刷新确认已有进度。'
            : '尚无规划任务。开始后，交通、酒店和预算校验会逐步显示。'
        }}
      </p>
      <small>离开页面不会取消后台任务，返回后可继续查看。</small>
      <el-button v-if="error" :icon="Refresh" :loading="loading" @click="loadRuns"
        >刷新任务记录</el-button
      >
    </div>

    <template v-if="run">
      <div class="run-toolbar">
        <label class="run-history-label" for="run-history">任务记录</label>
        <el-select
          id="run-history"
          :model-value="run.id"
          :disabled="!!busy || disabled"
          aria-label="选择规划任务"
          @change="changeRun"
        >
          <el-option
            v-for="item in runs"
            :key="item.id"
            :value="item.id"
            :label="`${dateTime(item.createdAt)} · ${runStatusNames[item.status]} · ${item.id.slice(0, 6)}`"
          />
        </el-select>
        <el-button :icon="Refresh" :disabled="!!busy" :loading="loading" @click="loadRuns"
          >刷新</el-button
        >
      </div>
      <div class="run-state-row" aria-live="polite">
        <span :class="['run-status', run.status.toLowerCase()]">
          <el-icon
            ><Check v-if="run.status === 'SUCCEEDED'" /><Close
              v-else-if="run.status === 'FAILED'" /><Clock v-else
          /></el-icon>
          {{ runStatusNames[run.status] }}
        </span>
        <span class="run-checkpoint"
          >已完成 {{ run.completedSteps }} 个工具步骤 · 第 {{ run.attempt }} 次执行</span
        >
      </div>
      <p v-if="run.status === 'QUEUED'" class="run-note">
        任务已入队，等待后台执行。刷新页面会回到这条任务。
      </p>
      <p v-if="run.status === 'RUNNING'" class="run-note">
        正在调用工具，已完成的结果会保存为检查点。
      </p>
      <el-alert
        v-if="run.status === 'FAILED'"
        :title="run.errorMessage || '本次执行失败'"
        type="error"
        show-icon
        :closable="false"
        class="run-alert"
      >
        <template #default
          ><span v-if="run.errorCode">错误编号：{{ run.errorCode }}。 </span
          >已完成步骤仍可查看。</template
        >
      </el-alert>
      <p v-if="run.status === 'CANCELLED'" class="run-note">
        任务已取消。保留已有记录，未确认的候选不会写入申请。
      </p>
      <p v-if="run.status === 'SUCCEEDED'" class="run-note saved-note">
        候选已保存到申请。请在下方选择方案，再提交经理审批。
      </p>
      <p v-if="!isCurrentVersion && run.status !== 'SUCCEEDED'" class="run-note stale-note">
        申请已发生变化，这次任务基于旧版本，不能恢复或保存。可以按最新申请新建规划任务。
      </p>

      <ol v-if="run.steps.length" class="tool-steps" aria-label="工具执行记录">
        <li v-for="step in run.steps" :key="step.sequence" :class="step.status.toLowerCase()">
          <span class="tool-marker"
            ><el-icon v-if="step.status === 'SUCCEEDED'"><Check /></el-icon
            ><template v-else>{{ step.sequence }}</template></span
          >
          <div class="tool-content">
            <div class="tool-heading">
              <strong>{{ toolNames[step.toolName] || step.toolName }}</strong>
              <span>{{
                step.status === 'RUNNING' && !isRunActive(run.status)
                  ? '已停止'
                  : stepStatusNames[step.status]
              }}</span>
            </div>
            <el-button
              v-if="step.status === 'SUCCEEDED'"
              size="small"
              class="tool-result-button"
              @click="selectedTool = step.toolName"
              >查看返回结果</el-button
            >
            <p>{{ step.summary || '等待工具返回结果' }}</p>
            <small
              >{{ dateTime(step.startedAt)
              }}<template v-if="step.finishedAt">
                → {{ dateTime(step.finishedAt) }}</template
              ></small
            >
          </div>
        </li>
      </ol>

      <div v-if="run.status === 'WAITING_USER'" class="run-confirmation">
        <div>
          <h3>{{ run.plans.length }} 套候选，等待你确认保存</h3>
          <p>查询和预算校验已结束，候选还未写入申请。保存后可选择方案并提交审批。</p>
        </div>
        <details class="candidate-preview">
          <summary>查看候选报价与明细</summary>
          <ul class="candidate-list">
            <li v-for="plan in run.plans" :key="plan.id">
              <div class="candidate-title">
                <strong>{{ plan.title }}</strong
                ><strong>{{ money(plan.totalCents) }}</strong>
              </div>
              <p>{{ plan.offers.map((offer) => offer.name).join(' · ') }}</p>
              <p v-for="offer in plan.offers" :key="offer.id" class="candidate-offer">
                {{ offer.detail }} · {{ money(offer.totalCents) }}
              </p>
              <small :class="{ 'stale-note': !plan.compliant }">{{
                plan.compliant ? '符合预算与差标' : plan.violations.join('；')
              }}</small>
            </li>
          </ul>
        </details>
        <el-button
          type="primary"
          :disabled="!!busy || disabled || !isCurrentVersion || !canPlan"
          :loading="busy === 'confirm'"
          @click="confirmPlans"
          >确认保存候选方案</el-button
        >
      </div>

      <div class="run-actions">
        <el-button
          v-if="canCancel"
          :disabled="!!busy || disabled"
          :loading="busy === 'cancel'"
          @click="act('cancel')"
          >取消任务</el-button
        >
        <el-button
          v-if="canRetry"
          type="primary"
          plain
          :disabled="!!busy || disabled"
          :loading="busy === 'retry'"
          @click="act('retry')"
          >从检查点恢复</el-button
        >
        <small v-if="['FAILED', 'CANCELLED'].includes(run.status) && run.attempt >= 3"
          >本任务已达到 3 次执行上限。{{
            isCurrentVersion ? '请编辑申请后重新规划。' : '可按最新申请新建规划任务。'
          }}</small
        >
        <small v-if="hasUnfinishedRun && !canCancel">有任务尚未结束，请切换任务记录查看。</small>
      </div>
      <div class="run-connection" aria-live="polite">
        <el-icon><Connection /></el-icon><span>{{ connectionNames[connection] }}</span>
        <small>已收到 {{ events.length }} 条事件</small>
      </div>
      <div v-if="connectionError" class="connection-error">
        <p>{{ connectionError }}。连接恢复后会补发缺失事件，不会重新创建任务。</p>
        <el-button :disabled="!!busy" @click="reconnect">重新连接进度</el-button>
      </div>
      <details v-if="events.length" class="run-event-log">
        <summary>查看事件记录与执行限制</summary>
        <p class="run-limits">
          工具步骤上限 {{ run.maxSteps }} · 决策次数 {{ run.decisionCount }}/{{ run.maxDecisions }}
          <template v-if="run.deadlineAt"> · 本次执行截止 {{ dateTime(run.deadlineAt) }}</template>
        </p>
        <ol>
          <li v-for="event in events" :key="event.sequence">
            <span>#{{ event.sequence }}</span>
            <p>{{ event.message }}</p>
            <time :datetime="event.at">{{ dateTime(event.at) }}</time>
          </li>
        </ol>
      </details>
    </template>
    <ToolResultViewer
      v-if="run && selectedTool"
      :run-id="run.id"
      :tool-name="selectedTool"
      @close="selectedTool = ''"
    />
  </section>
</template>

<style scoped>
.tool-result-button {
  min-height: 44px;
  margin-top: 8px;
}
.agent-run-panel {
  padding: 22px;
  margin-bottom: 24px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: #f7faf9;
  min-width: 0;
}
.run-heading,
.run-toolbar,
.run-state-row,
.tool-heading,
.candidate-title,
.run-actions,
.run-connection {
  display: flex;
  align-items: center;
  gap: 12px;
}
.run-heading {
  justify-content: space-between;
  align-items: flex-start;
  flex-wrap: wrap;
}
.run-heading h2 {
  font-size: 19px;
  margin: 6px 0 4px;
}
.run-heading .mini-label {
  margin-bottom: 0;
}
.run-intro {
  margin-bottom: 0;
}
.run-empty {
  padding-top: 22px;
  color: var(--muted);
}
.run-empty p {
  margin-bottom: 6px;
}
.run-empty small {
  display: block;
  margin-bottom: 12px;
}
.run-alert {
  margin-top: 16px;
}
.run-toolbar {
  padding-top: 20px;
}
.run-history-label {
  flex-shrink: 0;
  font-size: 13px;
  color: var(--muted);
}
.run-toolbar .el-select {
  flex: 1;
  min-width: 0;
}
.run-state-row {
  margin-top: 20px;
  flex-wrap: wrap;
}
.run-status {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 13px;
  padding: 5px 9px;
  border-radius: 5px;
  background: #e6eeec;
  font-weight: 600;
}
.run-status.succeeded {
  color: var(--accent);
  background: #dfefe9;
}
.run-status.waiting_user {
  color: #815413;
  background: #f8edda;
}
.run-status.failed {
  color: #a83e39;
  background: #fae9e6;
}
.run-checkpoint {
  color: var(--muted);
  font-size: 12px;
}
.run-note {
  font-size: 13px;
  margin: 12px 0 0;
  color: var(--muted);
}
.saved-note {
  color: var(--accent);
}
.stale-note {
  color: #925120;
}
.tool-steps {
  list-style: none;
  padding: 0;
  margin: 18px 0 0;
}
.tool-steps li {
  display: flex;
  gap: 12px;
  padding: 14px 0;
  border-bottom: 1px solid var(--line);
}
.tool-steps li:last-child {
  border-bottom: 0;
}
.tool-marker {
  display: grid;
  place-items: center;
  flex: 0 0 28px;
  height: 28px;
  border: 1px solid var(--line);
  background: #fff;
  border-radius: 50%;
  font-size: 12px;
}
.succeeded .tool-marker {
  background: #e6f1ed;
  color: var(--accent);
  border-color: #bbd7ce;
}
.failed .tool-marker {
  background: #fae9e6;
  color: #a83e39;
}
.tool-content {
  flex: 1;
  min-width: 0;
}
.tool-heading {
  justify-content: space-between;
  align-items: baseline;
}
.tool-heading strong {
  font-size: 14px;
}
.tool-heading span,
.tool-content small {
  font-size: 12px;
  color: var(--muted);
}
.tool-heading span {
  flex-shrink: 0;
}
.tool-content p {
  margin: 5px 0 3px;
  font-size: 13px;
  overflow-wrap: anywhere;
}
.run-confirmation {
  margin-top: 16px;
  padding: 18px;
  border: 1px solid #c0d9d1;
  border-radius: 7px;
  background: #eef6f3;
}
.run-confirmation h3 {
  font-size: 16px;
  margin: 0 0 6px;
}
.run-confirmation p {
  font-size: 13px;
  margin: 0 0 12px;
}
summary {
  cursor: pointer;
  font-size: 13px;
  font-weight: 600;
  line-height: 1.6;
  padding: 10px 0;
}
summary:focus-visible {
  outline: 3px solid #2d8bca;
  outline-offset: 3px;
}
.candidate-preview {
  margin-bottom: 12px;
}
.candidate-list {
  margin: 0;
  padding: 0;
  list-style: none;
}
.candidate-list li {
  padding: 13px 0;
  border-top: 1px solid #d0e3dc;
}
.candidate-title {
  justify-content: space-between;
  align-items: baseline;
  font-size: 13px;
}
.candidate-title strong:last-child {
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}
.candidate-list p {
  margin: 5px 0;
}
.candidate-list .candidate-offer {
  color: var(--muted);
  font-size: 12px;
}
.run-actions {
  flex-wrap: wrap;
  margin-top: 14px;
}
.run-actions small {
  color: var(--muted);
}
.run-actions:empty {
  display: none;
}
.run-connection {
  flex-wrap: wrap;
  gap: 6px;
  color: var(--muted);
  font-size: 12px;
  padding-top: 18px;
}
.run-connection small {
  margin-left: auto;
}
.connection-error {
  margin-top: 10px;
  font-size: 13px;
  color: #925120;
}
.connection-error p {
  margin-bottom: 8px;
}
.run-event-log {
  margin-top: 10px;
  border-top: 1px solid var(--line);
}
.run-event-log ol {
  list-style: none;
  max-height: 260px;
  overflow-y: auto;
  padding: 0 8px 0 0;
  margin: 0;
}
.run-event-log li {
  display: grid;
  grid-template-columns: 30px 1fr auto;
  gap: 8px;
  padding: 8px 0;
  font-size: 12px;
  border-bottom: 1px solid var(--line);
}
.run-event-log li span,
.run-event-log time,
.run-limits {
  color: var(--muted);
  font-size: 12px;
}
.run-event-log li p {
  margin: 0;
  overflow-wrap: anywhere;
}
.run-limits {
  margin: 0 0 8px;
}
.agent-run-panel :deep(.el-button + .el-button) {
  margin-left: 0;
}
@media (max-width: 640px) {
  .agent-run-panel {
    padding: 16px;
  }
  .run-heading {
    gap: 16px;
  }
  .run-heading > .el-button {
    width: 100%;
  }
  .run-toolbar {
    flex-wrap: wrap;
    gap: 8px;
  }
  .run-history-label {
    width: 100%;
  }
  .run-confirmation {
    padding: 14px;
  }
  .run-confirmation > .el-button {
    width: 100%;
  }
  .agent-run-panel :deep(.el-button),
  .agent-run-panel :deep(.el-select__wrapper),
  summary {
    min-height: 44px;
  }
  .agent-run-panel :deep(.el-button) {
    min-width: 44px;
  }
  .run-event-log li {
    grid-template-columns: 26px 1fr;
  }
  .run-event-log time {
    grid-column: 2;
  }
  .candidate-title {
    align-items: flex-start;
    flex-wrap: wrap;
    gap: 4px;
  }
}
</style>
