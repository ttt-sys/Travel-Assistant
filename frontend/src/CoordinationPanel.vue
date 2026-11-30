<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElAlert, ElButton, ElInput, ElMessageBox } from 'element-plus'
import { user } from './api'
import { type Trip, type TripInput, dateTime } from './types'
import { coordinationStates, isCoordinating, type CoordinationInput } from './coordination'
import { useCoordination } from './useCoordination'
import CoordinationResult from './CoordinationResult.vue'
const props = defineProps<{ trip: Trip; disabled?: boolean }>()
const emit = defineEmits<{ updated: [] }>()
const { runs, run, isLoading, isBusy, error, load, select, submit, act } = useCoordination(
  () => props.trip.id,
  () => emit('updated'),
)
const message = ref('')
const departure = ref<NonNullable<TripInput['departurePeriod']> | ''>('')
const price = ref<NonNullable<TripInput['pricePreference']> | ''>('')
const excluded = ref<string[]>([])
const linkPrevious = ref(false)
const employee = computed(() => user.value?.role === 'EMPLOYEE')
const hotelOffers = computed(() => [
  ...new Map(
    (run.value?.status === 'WAITING_USER' ? run.value.plans : props.trip.plans)
      .flatMap((plan) => plan.offers)
      .filter((offer) => offer.kind === 'HOTEL')
      .map((offer) => [offer.id, offer]),
  ).values(),
])
// 重规划或切换记录后清理已不可见的报价，避免再次提交旧选择。
watch(hotelOffers, (offers) => {
  const availableIds = new Set(offers.map((offer) => offer.id))
  excluded.value = excluded.value.filter((id) => availableIds.has(id))
})
const examples = computed(() =>
  employee.value
    ? ['查状态', '规划方案并核对差标', '改成上午出发便宜一点', '整理报销凭证']
    : user.value?.role === 'MANAGER'
      ? ['查状态', '核对审批材料']
      : ['查状态', '整理报销凭证'],
)
const hasActive = computed(() => runs.value.some((item) => isCoordinating(item.status)))
const canCancel = computed(
  () => run.value && !['SUCCEEDED', 'CANCELLED'].includes(run.value.status),
)
let pendingSignature = ''
let pendingRequestId = ''
async function start() {
  if (!message.value.trim() || isBusy.value || props.disabled) return
  const fields = {
    version: props.trip.version,
    message: message.value.trim(),
    parentRunId: linkPrevious.value ? (run.value?.id ?? null) : null,
    departurePeriod: departure.value || null,
    pricePreference: price.value || null,
    excludedOfferIds: [...excluded.value],
  }
  const signature = JSON.stringify(fields)
  if (signature !== pendingSignature) {
    pendingRequestId = crypto.randomUUID()
    pendingSignature = signature
  }
  const input: CoordinationInput = { ...fields, requestId: pendingRequestId }
  if (await submit(input)) {
    pendingSignature = ''
    pendingRequestId = ''
    linkPrevious.value = false
  }
}
async function confirm() {
  if (!run.value) return
  try {
    await ElMessageBox.confirm(
      run.value.status === 'WAITING_CONFIRMATION'
        ? '将按展示的变更创建新草稿，原审批和订单继续保留且不会自动取消。新方案需要重新选择和提交审批。'
        : '将把候选方案保存到申请。此操作不选定方案、不审批、不预订。',
      '确认本次操作',
      { confirmButtonText: '确认继续', cancelButtonText: '返回核对', type: 'info' },
    )
  } catch {
    return
  }
  await act('confirm')
}
</script>
<template>
  <section class="coordination-panel" aria-labelledby="coordination-heading" :aria-busy="isBusy">
    <div class="panel-heading">
      <div>
        <span class="eyebrow">协作助手 · DEMO</span>
        <h2 id="coordination-heading">把请求交给合适的助手</h2>
      </div>
      <el-button text :disabled="isBusy" :loading="isLoading" @click="load">刷新协作</el-button>
    </div>
    <p class="muted">
      查询直接返回；规划分步执行；审批与报销建议由你核对。所有业务批准仍由经理或财务完成。
    </p>
    <div class="examples">
      <el-button
        v-for="example in examples"
        :key="example"
        plain
        :disabled="isBusy"
        @click="message = example"
        >{{ example }}</el-button
      >
    </div>
    <form @submit.prevent="start">
      <label for="coordination-message">这张申请需要什么帮助？</label>
      <el-input
        id="coordination-message"
        v-model="message"
        type="textarea"
        :rows="2"
        maxlength="500"
        show-word-limit
        :disabled="isBusy"
        placeholder="例如：规划方案并核对差标"
      />
      <details v-if="employee" class="replan-options">
        <summary>重规划选项 · 仅支持出发时段、价格偏好与排除报价</summary>
        <div class="options-grid">
          <div>
            <label for="coordination-departure">出发时段</label
            ><select id="coordination-departure" v-model="departure" :disabled="isBusy">
              <option value="">沿用申请 / 按文本识别</option>
              <option value="ANY">不限时段</option>
              <option value="MORNING">上午</option>
              <option value="AFTERNOON">下午</option>
            </select>
          </div>
          <div>
            <label for="coordination-price">价格偏好</label
            ><select id="coordination-price" v-model="price" :disabled="isBusy">
              <option value="">沿用申请 / 按文本识别</option>
              <option value="BALANCED">均衡比较</option>
              <option value="LOWEST">优先最低价</option>
            </select>
          </div>
        </div>
        <fieldset v-if="hotelOffers.length">
          <legend>排除不可用酒店报价（最多 3 个）</legend>
          <label v-for="offer in hotelOffers" :key="offer.id" class="check-label"
            ><input v-model="excluded" type="checkbox" :value="offer.id" :disabled="isBusy" />{{
              offer.name
            }}</label
          >
        </fieldset>
        <label v-if="run" class="check-label"
          ><input
            v-model="linkPrevious"
            type="checkbox"
            :disabled="isBusy"
          />关联当前协作记录，保留重规划原因</label
        >
        <p class="muted">
          日期、路线、预算请先在申请表中明确修改。不能根据未指定的“明天”直接改行程。
        </p>
      </details>
      <div class="submit-row">
        <el-button
          type="primary"
          native-type="submit"
          :loading="isBusy"
          :disabled="!message.trim() || disabled || hasActive"
          >分派任务</el-button
        ><span v-if="hasActive" class="muted">当前任务执行中，可查看进度或取消。</span
        ><span v-else class="muted"
          >演示规则执行；配置独立报销服务后可跨服务核对，不调用外部大模型</span
        >
      </div>
    </form>
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
    <div v-if="runs.length" class="history">
      <label for="coordination-history">协作记录</label
      ><select
        id="coordination-history"
        :value="run?.id"
        :disabled="isBusy"
        @change="select(($event.target as HTMLSelectElement).value)"
      >
        <option v-for="item in runs" :key="item.id" :value="item.id">
          {{ dateTime(new Date(item.createdAtMs).toISOString()) }} ·
          {{ coordinationStates[item.status] }} · {{ item.route.tier }}
        </option>
      </select>
    </div>
    <p v-else-if="!isLoading" class="muted">尚无协作记录。可以先查状态，或开始一次规划。</p>
    <CoordinationResult v-if="run" :run="run" />
    <div v-if="run" class="actions">
      <el-button
        v-if="employee && ['WAITING_CONFIRMATION', 'WAITING_USER'].includes(run.status)"
        type="primary"
        :loading="isBusy"
        :disabled="disabled"
        @click="confirm"
        >{{
          run.status === 'WAITING_CONFIRMATION' ? '确认变更并创建新草稿' : '确认保存候选方案'
        }}</el-button
      ><el-button
        v-if="employee && run.status === 'WAITING_USER'"
        :disabled="isBusy || !excluded.length || !message.trim() || disabled"
        @click="act('replan', { excludedOfferIds: excluded, reason: message.trim() })"
        >排除所选报价并重新核对</el-button
      ><el-button v-if="canCancel" :disabled="isBusy" @click="act('cancel')">取消协作</el-button>
    </div>
  </section>
</template>
<style scoped>
.coordination-panel {
  padding: 24px;
  background: #fff;
  border: 1px solid var(--line);
  border-radius: 8px;
  margin-bottom: 20px;
  min-width: 0;
}
.panel-heading {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  align-items: center;
}
h2 {
  margin: 8px 0;
  font-size: 20px;
}
.eyebrow {
  color: var(--accent);
  font-size: 12px;
  letter-spacing: 1px;
}
p {
  font-size: 13px;
  line-height: 1.8;
}
.examples,
.submit-row,
.actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  align-items: center;
  margin: 16px 0;
}
.examples :deep(.el-button),
.actions :deep(.el-button) {
  margin-left: 0;
}
label {
  display: block;
  font-size: 13px;
  margin: 10px 0 6px;
}
select {
  min-height: 44px;
  padding: 8px;
  width: 100%;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: #fff;
  color: var(--ink);
}
summary {
  display: flex;
  min-height: 44px;
  align-items: center;
  cursor: pointer;
  color: var(--accent);
  font-size: 13px;
}
summary::before {
  content: '▸';
  margin-right: 8px;
}
details[open] > summary::before {
  content: '▾';
}
.options-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}
.check-label {
  display: flex;
  align-items: center;
  gap: 8px;
  min-height: 44px;
}
.check-label input {
  width: 20px;
  height: 20px;
  flex-shrink: 0;
}
fieldset {
  border: 1px solid var(--line);
  margin: 12px 0;
}
legend {
  font-size: 12px;
}
.coordination-panel :deep(.el-button) {
  min-height: 44px;
  white-space: normal;
}
.history {
  margin-top: 16px;
}
@media (max-width: 760px) {
  .coordination-panel {
    padding: 16px;
  }
  .panel-heading {
    align-items: flex-start;
  }
  .options-grid {
    grid-template-columns: 1fr;
  }
  .submit-row > span {
    width: 100%;
  }
}
</style>
