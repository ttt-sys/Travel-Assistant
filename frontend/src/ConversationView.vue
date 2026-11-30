<script setup lang="ts">
import { ElAlert, ElButton, ElDialog, ElIcon, ElInput, ElTag } from 'element-plus'
import { computed, nextTick, onMounted, onBeforeUnmount, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useTaskLocation } from './task-location'
import { ChatDotRound, Plus, Right, Refresh, Edit } from '@element-plus/icons-vue'
import { api, streamConversation, user } from './api'
import { dateTime, money, type Trip } from './types'
import {
  changeValue,
  departureNames,
  priceNames,
  type Conversation,
  type ConversationSummary,
  type Draft,
  type MessageInput,
} from './conversation'
import DraftEditor from './DraftEditor.vue'
import MemoryPanel from './MemoryPanel.vue'

const router = useRouter()
const location = useTaskLocation('conversation')
const conversation = ref<Conversation | null>(null)
const history = ref<ConversationSummary[]>([])
const page = ref(0)
const content = ref('')
const error = ref('')
const loading = ref(true)
const busy = ref(false)
const editing = ref(false)
const confirming = ref(false)
const stage = ref('')
const mode = ref('DEMO')
const timeline = ref<HTMLElement>()
let active = true
let selectionGeneration = 0
let controller: AbortController | undefined
let pending: MessageInput | undefined
const draft = computed(() => conversation.value?.draft)
const locked = computed(() => !!conversation.value?.tripId)
const lastTurn = computed(() => conversation.value?.turns.at(-1))
const sample = '明天从杭州到上海，出差三天，参加客户项目验收，预算2000元，会议地点在虹桥会议中心'

async function loadHistory() {
  const rows = await api<ConversationSummary[]>(`/conversations?page=${page.value}`)
  if (active) history.value = rows
}
async function select(id: string) {
  if (busy.value) return
  const generation = ++selectionGeneration
  loading.value = true
  error.value = ''
  editing.value = false
  try {
    const result = await api<Conversation>(`/conversations/${id}`)
    if (active && generation === selectionGeneration) {
      conversation.value = result
      location.remember(result.id)
      content.value = ''
      pending = undefined
      await scrollToEnd()
    }
  } catch (failure) {
    if (active && generation === selectionGeneration) error.value = (failure as Error).message
  } finally {
    if (active && generation === selectionGeneration) loading.value = false
  }
}
function newConversation() {
  selectionGeneration++
  loading.value = false
  conversation.value = null
  location.remember(null)
  content.value = ''
  error.value = ''
  editing.value = false
  pending = undefined
}
async function refresh() {
  if (conversation.value) await select(conversation.value.id)
  try {
    await loadHistory()
  } catch (failure) {
    error.value = (failure as Error).message
  }
}
async function historyPage(offset: number) {
  page.value += offset
  try {
    await loadHistory()
  } catch (failure) {
    page.value -= offset
    error.value = (failure as Error).message
  }
}
async function scrollToEnd() {
  await nextTick()
  timeline.value?.scrollTo({ top: timeline.value.scrollHeight, behavior: 'instant' })
}
async function send() {
  const message = content.value.trim()
  if (!message || busy.value || locked.value || editing.value) return
  busy.value = true
  error.value = ''
  stage.value = '正在连接差旅助手'
  controller = new AbortController()
  try {
    if (!conversation.value) conversation.value = await api<Conversation>('/conversations', 'POST')
    if (!active) return
    location.remember(conversation.value.id)
    if (!pending || pending.content !== message || pending.version !== conversation.value.version)
      pending = {
        version: conversation.value.version,
        requestId: crypto.randomUUID(),
        content: message,
      }
    const result = await streamConversation(
      conversation.value.id,
      pending,
      controller.signal,
      (value) => {
        if (active) stage.value = value
      },
    )
    if (!active) return
    conversation.value = result
    content.value = ''
    pending = undefined
    await scrollToEnd()
    await loadHistory()
  } catch (failure) {
    if (active) error.value = (failure as Error).message
  } finally {
    if (active) {
      busy.value = false
      stage.value = ''
    }
  }
}
async function saveDraft(value: Draft) {
  if (!conversation.value) return
  busy.value = true
  error.value = ''
  try {
    const result = await api<Conversation>(`/conversations/${conversation.value.id}/draft`, 'PUT', {
      version: conversation.value.version,
      draft: value,
    })
    if (!active) return
    conversation.value = result
    editing.value = false
    pending = undefined
    await loadHistory()
    await scrollToEnd()
  } catch (failure) {
    if (active) error.value = (failure as Error).message
  } finally {
    if (active) busy.value = false
  }
}
async function confirmDraft() {
  if (!conversation.value) return
  busy.value = true
  error.value = ''
  try {
    const trip = await api<Trip>(`/conversations/${conversation.value.id}/confirm`, 'POST', {
      version: conversation.value.version,
    })
    if (active) await router.push(`/trips/${trip.id}`)
  } catch (failure) {
    if (active) {
      error.value = (failure as Error).message
      confirming.value = false
    }
  } finally {
    if (active) busy.value = false
  }
}
watch(location.selectedId, (id) => {
  if (id && id !== conversation.value?.id && !busy.value) void select(id)
})
onMounted(async () => {
  if (user.value?.role !== 'EMPLOYEE') {
    loading.value = false
    return
  }
  try {
    const config = await api<{ aiMode: string }>('/config')
    if (!active) return
    mode.value = config.aiMode
    await loadHistory()
    if (active && (location.selectedId.value || history.value[0]))
      await select(location.selectedId.value || history.value[0]!.id)
  } catch (failure) {
    if (active) error.value = (failure as Error).message
  } finally {
    if (active) loading.value = false
  }
})
onBeforeUnmount(() => {
  active = false
  controller?.abort()
})
</script>

<template>
  <div v-if="user?.role !== 'EMPLOYEE'" class="surface empty-state">
    差旅助手仅供出行员工整理本人申请。<RouterLink to="/">返回工作台</RouterLink>
  </div>
  <template v-else>
    <div class="page-heading assistant-heading">
      <div>
        <p class="eyebrow teal">TRAVEL ASSISTANT</p>
        <h1>把出行安排，交给对话</h1>
        <p class="muted">说需求 · 补信息 · 核对草稿 · 生成申请</p>
      </div>
      <div class="assistant-controls">
        <el-button :icon="Refresh" :disabled="busy || loading" @click="refresh">刷新</el-button
        ><el-button :icon="Plus" :disabled="busy || loading" @click="newConversation"
          >新对话</el-button
        >
      </div>
    </div>
    <MemoryPanel
      :conversation="conversation"
      :disabled="busy || loading"
      @applied="conversation = $event"
    />
    <div class="assistant-mode">
      <el-icon><ChatDotRound /></el-icon
      ><span>{{
        mode === 'LIVE'
          ? '真实模型模式 · 字段经过服务端校验后保存'
          : '演示模式 · 使用有限中文句式解析，未调用大模型'
      }}</span>
    </div>
    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" class="mb" />
    <div v-if="loading" class="surface empty-state" role="status">正在加载对话和草稿…</div>
    <div v-else class="assistant-layout">
      <section class="surface conversation-pane" aria-label="差旅对话">
        <div class="conversation-toolbar">
          <h2>差旅对话</h2>
          <span class="muted">{{ conversation?.turns.length ?? 0 }} / 40 轮</span>
        </div>
        <div
          ref="timeline"
          class="conversation-timeline"
          role="log"
          aria-label="对话记录"
          aria-live="polite"
        >
          <div v-if="!conversation?.turns.length" class="conversation-welcome">
            <span class="assistant-mark"
              ><el-icon><ChatDotRound /></el-icon
            ></span>
            <h3>这次要去哪里出差？</h3>
            <p>告诉我路线、日期、事由和预算。<br />没想好的信息，可以稍后再补。</p>
            <button class="sample-message" :disabled="busy || editing" @click="content = sample">
              <span>试试这样说</span>{{ sample }}<small>点击填入输入框，发送后开始整理</small>
            </button>
            <p class="conversation-boundary">
              演示供应商支持杭州、上海、北京、广州、深圳、成都、南京。会议地点仅作备注。
            </p>
          </div>
          <article
            v-for="turn in conversation?.turns"
            :key="turn.sequence"
            class="conversation-turn"
          >
            <div class="user-message">
              <span
                >我 <small>{{ dateTime(turn.at) }}</small></span
              >
              <p>{{ turn.userContent }}</p>
            </div>
            <div class="assistant-message">
              <span
                >行知助手
                <small>{{
                  turn.mode === 'DEMO'
                    ? '演示解析'
                    : turn.mode === 'MANUAL'
                      ? '手动调整'
                      : turn.model
                }}</small></span
              >
              <p>{{ turn.reply }}</p>
              <details v-if="turn.changes.length">
                <summary>本轮变更 · {{ turn.changes.length }} 项</summary>
                <dl class="changes-list">
                  <template v-for="change in turn.changes" :key="change.field"
                    ><dt>{{ change.label.replace('（分）', '') }}</dt>
                    <dd>
                      <del>{{ changeValue(change, change.before) }}</del
                      ><span>→</span><strong>{{ changeValue(change, change.after) }}</strong>
                    </dd></template
                  >
                </dl>
              </details>
            </div>
          </article>
        </div>
        <div v-if="locked" class="confirmed-note">
          <p>这份草稿已生成申请，对话保留供回看。</p>
          <RouterLink :to="`/trips/${conversation?.tripId}`">查看差旅申请 →</RouterLink>
        </div>
        <form v-else class="conversation-composer" @submit.prevent="send">
          <label for="travel-message">{{
            editing ? '请先保存或取消草稿编辑' : '描述或修改出行需求'
          }}</label>
          <el-input
            id="travel-message"
            v-model="content"
            type="textarea"
            :rows="3"
            :maxlength="2000"
            :disabled="busy || editing"
            placeholder="例如：预算改为1500元，想更便宜一点，上午出发"
            aria-label="差旅需求"
            @keydown.ctrl.enter.prevent="send"
          />
          <div class="composer-actions">
            <span role="status">{{
              busy ? stage || '正在保存草稿' : 'Ctrl + Enter 发送 · 保存后可刷新继续'
            }}</span
            ><el-button
              native-type="submit"
              type="primary"
              :loading="busy"
              :disabled="!content.trim() || editing"
              >发送<el-icon class="el-icon--right"><Right /></el-icon
            ></el-button>
          </div>
        </form>
      </section>

      <aside class="assistant-inspector">
        <section class="surface draft-card" aria-label="当前申请草稿">
          <div class="draft-heading">
            <div>
              <p class="eyebrow teal">REQUEST DRAFT</p>
              <h2>当前申请草稿</h2>
            </div>
            <el-tag :type="locked ? 'info' : conversation?.ready ? 'success' : 'warning'">{{
              locked ? '已生成申请' : conversation?.ready ? '待你确认' : '待补充'
            }}</el-tag>
          </div>
          <template v-if="draft && conversation">
            <DraftEditor
              v-if="editing"
              :key="conversation.version"
              :draft="draft"
              :issues="conversation.issues"
              :busy="busy"
              @save="saveDraft"
              @cancel="editing = false"
            />
            <template v-else>
              <div class="draft-route">
                {{ draft.origin || '出发城市' }}<span>→</span>{{ draft.destination || '目的城市' }}
              </div>
              <p class="draft-dates">
                {{ draft.startDate || '出发日期待补充' }} 至 {{ draft.endDate || '返程日期待补充' }}
              </p>
              <dl class="draft-summary">
                <dt>出差事由</dt>
                <dd>{{ draft.purpose || '待补充' }}</dd>
                <dt>总预算</dt>
                <dd class="draft-budget">
                  {{ draft.budgetCents == null ? '待补充' : money(draft.budgetCents) }}
                </dd>
                <dt>会议地点</dt>
                <dd>{{ draft.meetingLocation || '未指定（选填）' }}</dd>
                <dt>出发时段</dt>
                <dd>{{ departureNames[draft.departurePeriod || 'ANY'] }}</dd>
                <dt>价格偏好</dt>
                <dd>{{ priceNames[draft.pricePreference || 'BALANCED'] }}</dd>
                <dt>其他偏好</dt>
                <dd>{{ draft.preferences || '未指定（选填）' }}</dd>
              </dl>
              <ul v-if="conversation.issues.length" class="draft-issues" aria-label="待补充信息">
                <li v-for="issue in conversation.issues" :key="issue.field + issue.message">
                  {{ issue.message }}
                </li>
              </ul>
              <p v-if="lastTurn?.changes.length" class="draft-version">
                第 {{ conversation.version }} 版 · 最近更新
                {{
                  lastTurn.changes.map((change) => change.label.replace('（分）', '')).join('、')
                }}
              </p>
              <div v-if="!locked" class="draft-actions">
                <el-button :icon="Edit" :disabled="busy" @click="editing = true">编辑草稿</el-button
                ><el-button
                  type="primary"
                  :disabled="!conversation.ready || busy"
                  @click="confirming = true"
                  >确认生成申请</el-button
                >
              </div>
              <p class="draft-hint">
                确认后生成“待完善”申请，继续规划行程、选择方案，再交经理审批。
              </p>
            </template>
          </template>
          <p v-else class="draft-placeholder">
            发送第一条需求后，路线、日期和预算会整理到这里。你可以随时核对和修改。
          </p>
        </section>
        <section class="surface history-card" aria-label="历史对话">
          <div class="conversation-toolbar">
            <h2>历史对话</h2>
            <span class="muted">仅本人可见</span>
          </div>
          <p v-if="!history.length" class="muted">还没有保存的对话。</p>
          <button
            v-for="item in history"
            :key="item.id"
            class="history-item"
            :class="{ selected: item.id === conversation?.id }"
            :disabled="busy"
            :aria-current="item.id === conversation?.id ? 'true' : undefined"
            @click="select(item.id)"
          >
            <span
              >{{ item.title }}<small>{{ item.tripId ? '已生成申请' : '草稿' }}</small></span
            ><time>{{ dateTime(item.updatedAt) }}</time>
          </button>
          <div class="history-pages">
            <el-button text :disabled="page === 0 || busy" @click="historyPage(-1)"
              >上一页</el-button
            ><span>{{ page + 1 }}</span
            ><el-button text :disabled="history.length < 30 || busy" @click="historyPage(1)"
              >下一页</el-button
            >
          </div>
        </section>
      </aside>
    </div>
    <el-dialog
      v-model="confirming"
      title="确认生成差旅申请"
      width="min(520px, calc(100vw - 32px))"
      :close-on-click-modal="false"
      :close-on-press-escape="!busy"
      :show-close="!busy"
    >
      <template v-if="draft"
        ><p class="confirm-route">{{ draft.origin }} → {{ draft.destination }}</p>
        <p>{{ draft.startDate }} 至 {{ draft.endDate }}</p>
        <p>事由：{{ draft.purpose }}</p>
        <p>预算：{{ money(draft.budgetCents ?? 0) }}</p>
        <p>会议地点：{{ draft.meetingLocation || '未指定' }}</p>
        <p>
          {{ departureNames[draft.departurePeriod || 'ANY'] }} ·
          {{ priceNames[draft.pricePreference || 'BALANCED'] }}
        </p>
        <p v-if="draft.preferences">其他偏好：{{ draft.preferences }}</p>
        <el-alert
          title="仅创建你的申请草稿。审批、预订和报销仍按原流程办理。"
          type="info"
          :closable="false"
      /></template>
      <template #footer
        ><el-button :disabled="busy" @click="confirming = false">返回核对</el-button
        ><el-button type="primary" :loading="busy" @click="confirmDraft"
          >确认创建申请</el-button
        ></template
      >
    </el-dialog>
  </template>
</template>

<style scoped>
.assistant-heading h1 {
  font-size: 28px;
  letter-spacing: -0.025em;
}
.assistant-controls {
  display: flex;
  gap: 4px;
}
.assistant-mode {
  display: flex;
  align-items: center;
  gap: 9px;
  color: var(--muted);
  font-size: 13px;
  margin: -6px 0 20px;
}
.assistant-mode .el-icon {
  color: var(--accent);
}
.assistant-layout {
  display: grid;
  grid-template-columns: minmax(0, 1.35fr) minmax(330px, 1fr);
  gap: 22px;
  align-items: start;
}
.conversation-pane {
  overflow: hidden;
  min-width: 0;
}
.conversation-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  padding: 19px 22px;
  border-bottom: 1px solid var(--line);
}
.conversation-toolbar h2,
.draft-heading h2 {
  font-size: 16px;
  margin: 0;
}
.conversation-toolbar .muted {
  font-size: 12px;
}
.conversation-timeline {
  height: clamp(280px, calc(100dvh - 550px), 560px);
  overflow-y: auto;
  padding: 24px;
  scrollbar-gutter: stable;
}
.conversation-welcome {
  padding: 15px 0;
}
.assistant-mark {
  display: grid;
  place-items: center;
  width: 44px;
  height: 44px;
  border-radius: 9px;
  background: #e8f2ef;
  color: var(--accent);
  font-size: 24px;
}
.conversation-welcome h3 {
  font-size: 23px;
  margin: 20px 0 12px;
  letter-spacing: -0.02em;
}
.conversation-welcome p {
  color: var(--muted);
  line-height: 1.8;
  font-size: 14px;
}
.sample-message {
  display: block;
  width: 100%;
  padding: 16px;
  text-align: left;
  background: #f3f7f5;
  border: 1px solid #d6e4df;
  border-radius: 8px;
  font: inherit;
  line-height: 1.8;
  color: var(--ink);
  cursor: pointer;
  margin-top: 24px;
}
.sample-message span,
.sample-message small {
  display: block;
  font-size: 12px;
  color: var(--accent);
}
.sample-message span {
  font-weight: 600;
  margin-bottom: 6px;
}
.sample-message small {
  margin-top: 8px;
  color: var(--muted);
}
.conversation-welcome .conversation-boundary {
  font-size: 12px;
  margin-top: 18px;
}
.conversation-turn {
  margin-bottom: 25px;
}
.user-message {
  margin-left: 14%;
  padding: 14px 16px;
  background: #eaf2ef;
  border-radius: 8px 8px 0 8px;
}
.user-message > span,
.assistant-message > span {
  font-weight: 600;
  font-size: 12px;
}
.user-message small,
.assistant-message small {
  font-weight: 400;
  color: var(--muted);
  margin-left: 8px;
}
.user-message p,
.assistant-message p {
  margin: 7px 0 0;
  font-size: 14px;
  line-height: 1.8;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.assistant-message {
  margin-top: 20px;
  padding-left: 13px;
  border-left: 2px solid #aacac0;
}
.assistant-message details {
  margin-top: 12px;
  color: var(--muted);
  font-size: 12px;
}
.assistant-message summary {
  cursor: pointer;
  min-height: 32px;
  line-height: 32px;
}
.changes-list {
  margin: 4px 0 0;
}
.changes-list dt {
  font-weight: 600;
  margin-top: 8px;
}
.changes-list dd {
  margin: 3px 0 0;
  display: flex;
  flex-wrap: wrap;
  gap: 7px;
  overflow-wrap: anywhere;
}
.changes-list strong {
  color: var(--ink);
  font-weight: 500;
}
.conversation-composer {
  padding: 18px 22px;
  border-top: 1px solid var(--line);
  background: #fafcfb;
}
.conversation-composer label {
  display: block;
  font-size: 13px;
  font-weight: 600;
  margin-bottom: 10px;
}
.composer-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-top: 12px;
}
.composer-actions > span {
  font-size: 11px;
  color: var(--muted);
}
.confirmed-note {
  padding: 20px 24px;
  border-top: 1px solid var(--line);
  font-size: 14px;
}
.confirmed-note a {
  color: var(--accent);
  font-weight: 600;
}
.assistant-inspector {
  display: grid;
  gap: 20px;
  min-width: 0;
}
.draft-card {
  padding: 23px;
}
.draft-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 22px;
}
.draft-heading .eyebrow {
  font-size: 10px;
  margin: 0 0 7px;
  letter-spacing: 0.15em;
}
.draft-route {
  font-size: 23px;
  font-weight: 650;
  display: flex;
  align-items: center;
  gap: 18px;
  flex-wrap: wrap;
}
.draft-route span {
  font-weight: 400;
  color: #9caea6;
}
.draft-dates {
  color: var(--muted);
  font-size: 12px;
  margin: 10px 0 20px;
}
.draft-summary {
  display: grid;
  grid-template-columns: 72px minmax(0, 1fr);
  gap: 15px 12px;
  padding-top: 20px;
  border-top: 1px solid var(--line);
  font-size: 13px;
  line-height: 1.6;
}
.draft-summary dt {
  color: var(--muted);
}
.draft-summary dd {
  margin: 0;
  overflow-wrap: anywhere;
}
.draft-summary .draft-budget {
  font-size: 18px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  line-height: 1.2;
}
.draft-issues {
  padding: 13px 14px 13px 28px;
  background: #fcf7ed;
  border: 1px solid #eee1c7;
  border-radius: 6px;
  color: #835a23;
  font-size: 12px;
  line-height: 1.8;
}
.draft-version,
.draft-hint {
  font-size: 11px;
  color: var(--muted);
  line-height: 1.7;
}
.draft-version {
  margin: 16px 0;
}
.draft-actions {
  display: flex;
  gap: 8px;
  padding-top: 15px;
  border-top: 1px solid var(--line);
  flex-wrap: wrap;
}
.draft-actions .el-button {
  margin: 0;
}
.draft-hint {
  margin: 12px 0 0;
}
.draft-placeholder {
  font-size: 14px;
  line-height: 1.8;
  color: var(--muted);
  margin: 0;
}
.history-card {
  overflow: hidden;
}
.history-card > p {
  padding: 0 22px;
  font-size: 13px;
}
.history-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  width: 100%;
  padding: 14px 22px;
  gap: 12px;
  border: 0;
  border-bottom: 1px solid var(--line);
  background: transparent;
  text-align: left;
  font: inherit;
  color: var(--ink);
  cursor: pointer;
}
.history-item span {
  font-size: 13px;
}
.history-item small {
  display: block;
  font-size: 11px;
  margin-top: 4px;
  color: var(--muted);
}
.history-item time {
  font-size: 11px;
  color: var(--muted);
  white-space: nowrap;
}
.history-item.selected {
  background: #edf5f1;
  box-shadow: inset 3px 0 var(--accent);
}
.history-pages {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 7px 12px;
  font-size: 12px;
  color: var(--muted);
}
.confirm-route {
  font-size: 22px;
  font-weight: 600;
}
.history-item:focus-visible,
.sample-message:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: -3px;
}
.history-item:active,
.sample-message:active {
  background: #e3efea;
}
.history-item:disabled,
.sample-message:disabled {
  opacity: 0.6;
  cursor: default;
}
@media (hover: hover) {
  .history-item:hover,
  .sample-message:hover {
    background: #edf5f1;
  }
}
@media (max-width: 1050px) {
  .assistant-layout {
    grid-template-columns: minmax(0, 1fr);
  }
  .conversation-timeline {
    height: 430px;
  }
  .assistant-inspector {
    grid-template-columns: minmax(0, 1.3fr) minmax(260px, 1fr);
    align-items: start;
  }
}
@media (max-width: 640px) {
  .assistant-heading {
    display: block;
  }
  .assistant-heading h1 {
    font-size: 24px;
  }
  .assistant-controls {
    margin-top: 16px;
  }
  .assistant-layout {
    gap: 16px;
  }
  .assistant-inspector {
    grid-template-columns: 1fr;
  }
  .conversation-timeline {
    height: 400px;
    padding: 18px;
  }
  .conversation-toolbar,
  .conversation-composer {
    padding: 16px;
  }
  .draft-card {
    padding: 19px;
  }
  .composer-actions {
    align-items: flex-end;
  }
  .composer-actions > span {
    max-width: 65%;
    line-height: 1.7;
  }
  .user-message {
    margin-left: 7%;
  }
  .conversation-welcome h3 {
    font-size: 21px;
  }
  .assistant-mode {
    font-size: 12px;
    align-items: flex-start;
    line-height: 1.6;
  }
  .assistant-mode .el-icon {
    margin-top: 3px;
  }
  .history-item,
  .sample-message {
    min-height: 44px;
  }
  .assistant-message summary {
    min-height: 44px;
    line-height: 44px;
  }
  :deep(.el-button) {
    min-height: 44px;
  }
  .history-item {
    padding: 14px 19px;
  }
}
</style>
