<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElAlert, ElButton, ElIcon, ElInput, ElMessage, ElTabPane, ElTabs } from 'element-plus'
import {
  ArrowLeft,
  MagicStick,
  Refresh,
  Edit,
  Check,
  Clock,
  CircleCheck,
  DocumentChecked,
  Ticket,
} from '@element-plus/icons-vue'
import { api, user } from './api'
import { money, dateTime, statusNames, type Trip, type ExpenseLine } from './types'
import { departureNames, priceNames } from './conversation'
import PlanCard from './PlanCard.vue'
import TripPolicyPanel from './TripPolicyPanel.vue'
import CoordinationPanel from './CoordinationPanel.vue'
import ExpenseEditor from './ExpenseEditor.vue'
import AgentRunPanel from './AgentRunPanel.vue'
import FulfillmentPanel from './FulfillmentPanel.vue'
import AttachmentPanel from './AttachmentPanel.vue'
import AnalysisPanel from './AnalysisPanel.vue'
import RemoteExpensePanel from './RemoteExpensePanel.vue'
import { fulfillmentNames, fulfillmentMessage, type Fulfillment } from './fulfillment'
const route = useRoute()
const router = useRouter()
const trip = ref<Trip | null>(null)
const loading = ref(true)
const busy = ref('')
const agentBusy = ref(false)
const error = ref('')
const tab = computed({
  get: () =>
    ['itinerary', 'expense', 'analysis'].includes(String(route.query.tab))
      ? String(route.query.tab)
      : 'itinerary',
  set: (value: string) => {
    void router.replace({ query: { ...route.query, tab: value } })
  },
})
const approvalNote = ref('')
const financeNote = ref('')
const fulfillment = ref<Fulfillment | null>(null)
const employee = computed(() => user.value?.role === 'EMPLOYEE')
const editable = computed(
  () =>
    trip.value &&
    ['DRAFT', 'REJECTED', 'APPROVED'].includes(trip.value.status) &&
    !trip.value.booking,
)
const canPlan = computed(
  () => !!trip.value && ['DRAFT', 'REJECTED'].includes(trip.value.status) && employee.value,
)
const canExpense = computed(
  () => trip.value && ['BOOKED', 'EXPENSE_REJECTED'].includes(trip.value.status) && employee.value,
)
const steps = ['差旅申请', '行程规划', '经理审批', '模拟预订', '费用报销']
const step = computed(() => {
  const t = trip.value
  if (!t) return 0
  if (['BOOKED', 'EXPENSE_SUBMITTED', 'EXPENSE_REJECTED', 'COMPLETED'].includes(t.status)) return 4
  if (['APPROVED', 'BOOKING_UNKNOWN', 'BOOKING_FAILED'].includes(t.status)) return 3
  if (['SUBMITTED', 'REJECTED'].includes(t.status)) return 2
  return t.plans.length ? 2 : 1
})
const nextAction = computed(() => {
  if (!trip.value) return ''
  if (fulfillment.value && ['SUBMITTED', 'APPROVED', 'BOOKING_UNKNOWN'].includes(trip.value.status))
    return fulfillmentMessage(fulfillment.value.message)
  return {
    DRAFT: trip.value.selectedPlanId
      ? '方案已选定，可以提交经理审批。'
      : '生成并选择一套行程方案，之后提交审批。',
    SUBMITTED:
      user.value?.role === 'MANAGER'
        ? '请核对所选方案与预算，填写意见后审批。'
        : '申请已提交，请使用经理账号审核行程与预算。',
    REJECTED: '经理已退回申请。查看时间线中的意见，修改后重新提交。',
    APPROVED: '审批已通过，可以使用当前方案发起模拟预订。',
    BOOKING_UNKNOWN: '预订响应超时，请查询原订单结果，避免重复下单。',
    BOOKING_FAILED: '本次预订失败，已撤销成功项。可新建申请重新规划，原订单与补偿记录继续保留。',
    BOOKED: '预订已完成。登记费用并提交财务审核。',
    EXPENSE_SUBMITTED:
      user.value?.role === 'FINANCE'
        ? '请核对订单、费用及票据编号后填写审核意见。'
        : '报销已提交，请使用财务账号核对明细。',
    EXPENSE_REJECTED: '财务已退回报销。请根据审核意见修改明细后重提。',
    COMPLETED: '本次差旅已完成归档，全部处理记录均可查看。',
  }[trip.value.status]
})
async function load() {
  loading.value = true
  error.value = ''
  try {
    trip.value = await api<Trip>(`/trips/${route.params.id}`)
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    loading.value = false
  }
}
/** 操作后以服务端最新聚合更新页面；失败保留输入并允许刷新处理版本冲突。 */
async function act(action: string, body?: unknown, success = '操作已完成') {
  if (!trip.value || busy.value) return
  busy.value = action
  error.value = ''
  try {
    trip.value = await api<Trip>(
      `/trips/${trip.value.id}/${action}`,
      'POST',
      body ?? { version: trip.value.version },
    )
    ElMessage.success(success)
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = ''
  }
}
function decision(finance: boolean, approved: boolean) {
  const note = (finance ? financeNote.value : approvalNote.value).trim()
  if (!note) {
    error.value = '请填写审核意见，说明通过或退回原因'
    return
  }
  void act(
    finance ? 'expense/review' : 'approval',
    { version: trip.value!.version, approved, note },
    approved ? '审核已通过' : '已退回，请申请人修改',
  )
}
function submitExpense(items: ExpenseLine[]) {
  void act('expense', { version: trip.value!.version, items }, '报销已提交财务审核')
}
onMounted(load)
</script>
<template>
  <el-button text :icon="ArrowLeft" @click="router.push('/')" class="back-button"
    >返回申请列表</el-button
  >
  <div v-if="loading && !trip" class="surface empty-state" role="status">正在读取差旅详情…</div>
  <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" class="mb"
    ><template #default
      ><el-button text type="primary" :disabled="!!busy" @click="load"
        >刷新最新状态</el-button
      ></template
    ></el-alert
  >
  <template v-if="trip"
    ><div class="page-heading detail-heading">
      <div>
        <p class="eyebrow teal">TRIP / {{ trip.id.slice(0, 8).toUpperCase() }}</p>
        <h1>
          {{ trip.request.origin }} <span class="route-arrow">→</span>
          {{ trip.request.destination }}
          <span :class="['status-badge', trip.status.toLowerCase()]">{{
            trip.status === 'BOOKING_UNKNOWN' && fulfillment
              ? fulfillmentNames[fulfillment.status]
              : statusNames[trip.status]
          }}</span>
        </h1>
        <p class="muted">
          {{ trip.request.startDate }} 至 {{ trip.request.endDate }} <span class="slash">/</span>
          {{ trip.ownerName }}
        </p>
      </div>
      <div class="heading-actions">
        <el-button
          v-if="editable && employee"
          :icon="Edit"
          :disabled="!!busy || agentBusy"
          @click="router.push(`/trips/${trip.id}/edit`)"
          >修改申请</el-button
        ><el-button
          :icon="Refresh"
          :loading="loading"
          :disabled="!!busy"
          aria-label="刷新详情"
          @click="load"
        />
      </div>
    </div>
    <div class="flow-stepper">
      <div
        v-for="(label, index) in steps"
        :key="label"
        :class="[
          'flow-step',
          {
            done: index < step || trip.status === 'COMPLETED',
            current: index === step && trip.status !== 'COMPLETED',
          },
        ]"
      >
        <span
          ><el-icon v-if="index < step || trip.status === 'COMPLETED'"><Check /></el-icon
          ><template v-else>{{ index + 1 }}</template></span
        ><strong>{{ label }}</strong>
      </div>
    </div>
    <div class="detail-layout">
      <div class="detail-main">
        <section class="surface request-summary">
          <div>
            <span class="mini-label">出差事由</span>
            <p>{{ trip.request.purpose }}</p>
            <p v-if="trip.request.meetingLocation" class="muted">
              会议地点 · {{ trip.request.meetingLocation }}
            </p>
            <p v-if="trip.request.departurePeriod || trip.request.pricePreference" class="muted">
              {{ departureNames[trip.request.departurePeriod || 'ANY'] }} ·
              {{ priceNames[trip.request.pricePreference || 'BALANCED'] }}
            </p>
            <span v-if="trip.request.preferences" class="preference"
              >偏好 · {{ trip.request.preferences }}</span
            >
          </div>
          <div class="budget-summary">
            <span class="mini-label">申请预算</span
            ><strong>{{ money(trip.request.budgetCents) }}</strong
            ><small>交通、住宿及其他费用</small>
          </div>
        </section>
        <FulfillmentPanel
          :trip="trip"
          :disabled="!!busy || agentBusy"
          @updated="load"
          @changed="(task) => (fulfillment = task)"
        />
        <CoordinationPanel :trip="trip" :disabled="!!busy || agentBusy" @updated="load" />
        <section class="surface detail-panel">
          <el-tabs v-model="tab"
            ><el-tab-pane label="行程方案" name="itinerary"
              ><AgentRunPanel
                v-if="employee"
                :trip-id="trip.id"
                :trip-version="trip.version"
                :can-plan="canPlan"
                :disabled="!!busy"
                @busy="(value) => (agentBusy = value)"
                @updated="load"
              />
              <div class="panel-title">
                <div>
                  <h2>已保存的行程方案</h2>
                  <p class="muted">
                    {{
                      trip.planning?.mode === 'LIVE'
                        ? '真实模型推荐 · 模拟供应商报价'
                        : '演示规则规划 · 未调用大模型'
                    }}
                  </p>
                </div>
              </div>
              <el-alert
                v-if="trip.planning?.status === 'FAILED'"
                :title="trip.planning.error || '规划失败，请重试'"
                type="error"
                :closable="false"
                class="mb"
              />
              <div v-if="trip.plans.length" class="plans-grid">
                <PlanCard
                  v-for="plan in trip.plans"
                  :key="plan.id"
                  :plan="plan"
                  :selected="trip.selectedPlanId === plan.id"
                  :selectable="canPlan && trip.status === 'DRAFT'"
                  :busy="!!busy || agentBusy"
                  @select="
                    (id) => act('select', { version: trip!.version, planId: id }, '已选定行程方案')
                  "
                />
              </div>
              <div v-else-if="!busy" class="empty-state plan-empty">
                <el-icon :size="32"><MagicStick /></el-icon>
                <h3>将出行需求，变成可执行的安排</h3>
                <p>
                  在规划任务中生成并确认保存候选，再选择适合的方案。<br />经理审批后，才能进入模拟预订。
                </p>
              </div>
              <TripPolicyPanel :trip-id="trip.id" :version="trip.version" :plans="trip.plans" />
              <div v-if="trip.planning?.steps" class="planning-record">
                <span>规划记录</span
                ><span v-for="item in trip.planning.steps" :key="item"
                  ><el-icon><Check /></el-icon>{{ item }}</span
                >
              </div>
              <div
                v-if="employee && trip.status === 'DRAFT' && trip.selectedPlanId"
                class="submit-approval"
              >
                <p>所选方案将作为审批和预订的价格快照。</p>
                <el-button
                  type="primary"
                  :loading="busy === 'submit'"
                  :disabled="agentBusy || (!!busy && busy !== 'submit')"
                  @click="act('submit', undefined, '申请已提交经理审批')"
                  >提交经理审批</el-button
                >
              </div>
            </el-tab-pane>
            <el-tab-pane label="预订与费用" name="expense"
              ><div class="panel-title">
                <div>
                  <h2>预订与费用</h2>
                  <p class="muted">模拟订单与报销明细随差旅单归档。</p>
                </div>
              </div>
              <div v-if="trip.booking && !fulfillment" class="booking-receipt">
                <el-icon :size="26"><Ticket /></el-icon>
                <div>
                  <strong>{{
                    trip.booking.status === 'CONFIRMED'
                      ? '模拟预订已确认'
                      : trip.booking.status === 'UNKNOWN'
                        ? '预订结果待确认'
                        : '模拟预订失败'
                  }}</strong>
                  <p>{{ trip.booking.orderNo || '尚未获得确认订单号' }}</p>
                  <small
                    >预订金额 {{ money(trip.booking.amountCents) }} · 不产生真实出票或扣款</small
                  >
                </div>
              </div>
              <el-alert
                v-else-if="!trip.booking && !fulfillment"
                title="提交审批后，可在上方授权分项预订。"
                type="info"
                :closable="false"
                show-icon
                class="mb"
              />
              <div class="section-divider">
                <h3>报销明细</h3>
                <ExpenseEditor
                  v-if="canExpense"
                  :key="trip.status"
                  :trip="trip"
                  :busy="!!busy"
                  @submit="submitExpense"
                /><template v-else-if="trip.expense"
                  ><div class="expense-read-list">
                    <div v-for="(item, index) in trip.expense.items" :key="index">
                      <div>
                        <strong>{{ item.description }}</strong>
                        <p>
                          {{ item.date }} ·
                          {{
                            { TRANSPORT: '交通', HOTEL: '住宿', MEAL: '餐饮', OTHER: '其他' }[
                              item.category
                            ]
                          }}
                          · 票据 {{ item.receiptNo }}
                        </p>
                      </div>
                      <strong>{{ money(item.amountCents) }}</strong>
                    </div>
                  </div>
                  <div class="expense-total">
                    报销合计<strong>{{ money(trip.expense.totalCents) }}</strong>
                  </div></template
                >
                <p v-else class="muted">预订确认后，员工可在此登记费用并提交报销。</p>
              </div>
              <AttachmentPanel
                :trip-id="trip.id"
                :editable="!!canExpense"
                :disabled="!!busy"
                @updated="load"
              />
              <RemoteExpensePanel
                v-if="employee || user?.role === 'FINANCE'"
                :key="trip.id"
                :trip="trip"
                :active="tab === 'expense'"
              />
            </el-tab-pane>
            <el-tab-pane v-if="employee" label="分析报表" name="analysis">
              <AnalysisPanel :key="trip.id" :trip="trip" />
            </el-tab-pane>
          </el-tabs>
        </section>
      </div>
      <aside class="detail-aside">
        <section class="surface action-panel">
          <div class="aside-heading">
            <el-icon><CircleCheck v-if="trip.status === 'COMPLETED'" /><Clock v-else /></el-icon>
            <h3>{{ trip.status === 'COMPLETED' ? '流程已完成' : '下一步' }}</h3>
          </div>
          <p>{{ nextAction }}</p>
          <template v-if="user?.role === 'MANAGER' && trip.status === 'SUBMITTED'"
            ><div class="approval-amount">
              待审批方案<strong>{{ money(trip.approvedPlan?.totalCents || 0) }}</strong>
            </div>
            <label class="field-label" for="approval-note">审批意见</label
            ><el-input
              id="approval-note"
              v-model="approvalNote"
              type="textarea"
              :rows="3"
              :maxlength="300"
              placeholder="请说明审批通过或退回的原因"
            />
            <div class="review-buttons">
              <el-button :disabled="!!busy" @click="decision(false, false)">退回申请</el-button
              ><el-button
                type="primary"
                :loading="busy === 'approval'"
                @click="decision(false, true)"
                >通过审批</el-button
              >
            </div></template
          >
          <el-button
            v-if="employee && trip.status === 'BOOKING_UNKNOWN' && !fulfillment"
            type="primary"
            class="full-button"
            :loading="busy === 'booking/reconcile'"
            @click="act('booking/reconcile', {}, '已查询并确认原模拟订单')"
            >查询预订结果</el-button
          >
          <el-button
            v-if="canExpense && tab !== 'expense'"
            type="primary"
            class="full-button"
            @click="tab = 'expense'"
            >{{ trip.status === 'EXPENSE_REJECTED' ? '修改报销明细' : '填写报销明细' }}</el-button
          >
          <template v-if="user?.role === 'FINANCE' && trip.status === 'EXPENSE_SUBMITTED'"
            ><div class="approval-amount">
              待审核费用<strong>{{ money(trip.expense?.totalCents || 0) }}</strong>
            </div>
            <el-button text type="primary" @click="tab = 'expense'">查看报销明细</el-button
            ><label class="field-label" for="finance-note">审核意见</label
            ><el-input
              id="finance-note"
              v-model="financeNote"
              type="textarea"
              :rows="3"
              :maxlength="300"
              placeholder="请核对票据与费用后填写意见"
            />
            <div class="review-buttons">
              <el-button :disabled="!!busy" @click="decision(true, false)">退回报销</el-button
              ><el-button
                type="primary"
                :loading="busy === 'expense/review'"
                @click="decision(true, true)"
                >审核通过</el-button
              >
            </div></template
          >
          <div v-if="trip.status === 'COMPLETED'" class="completion-note">
            <el-icon><DocumentChecked /></el-icon>审核已完成，演示不触发打款。
          </div>
        </section>
        <section class="surface timeline-panel">
          <h3>
            处理时间线 <span>{{ trip.events.length }}</span>
          </h3>
          <ol class="timeline">
            <li v-for="event in [...trip.events].reverse()" :key="event.id">
              <strong>{{ event.action }}</strong>
              <p>{{ event.detail }}</p>
              <small>{{ event.actor }} · {{ dateTime(event.at) }}</small>
            </li>
          </ol>
        </section>
      </aside>
    </div>
  </template>
</template>
