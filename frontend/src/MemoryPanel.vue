<script setup lang="ts">
import { computed, ref, onMounted, onBeforeUnmount } from 'vue'
import { ElAlert, ElButton, ElMessageBox } from 'element-plus'
import { api } from './api'
import type { Conversation } from './conversation'
const props = defineProps<{ conversation: Conversation | null; disabled: boolean }>()
const emit = defineEmits<{ applied: [Conversation] }>()
interface Preference {
  version: number
  departurePeriod: string | null
  pricePreference: string | null
  hotelLimitCents: number | null
}
interface Hook {
  id: string
  operation: string
  status: string
  elapsedMs: number | null
  inputChars: number
  contextChars: number
  omittedTurns: number
  promptTokens: number | null
  completionTokens: number | null
}
const preference = ref<Preference>({
  version: 0,
  departurePeriod: null,
  pricePreference: null,
  hotelLimitCents: null,
})
const hotelAmount = computed({
  get: () =>
    preference.value.hotelLimitCents == null ? '' : preference.value.hotelLimitCents / 100,
  set: (value: number | string) => {
    preference.value.hotelLimitCents = value === '' ? null : Math.round(Number(value) * 100)
  },
})
const records = ref<Hook[]>([])
const busy = ref(false)
const loaded = ref(false)
const error = ref('')
const notice = ref('')
let active = true
async function load() {
  busy.value = true
  error.value = ''
  try {
    const [saved, hooks] = await Promise.all([
      api<Preference>('/memory'),
      api<Hook[]>('/memory/hooks'),
    ])
    if (active) {
      preference.value = saved
      records.value = hooks
      loaded.value = true
    }
  } catch (failure) {
    if (active) error.value = (failure as Error).message
  } finally {
    if (active) busy.value = false
  }
}
async function save(clear = false) {
  try {
    await ElMessageBox.confirm(
      clear
        ? '清空已保存偏好。已应用到草稿的内容保留，可在草稿中修改。'
        : '确认将这些偏好保存供以后手动应用？酒店意向价格不替代差标或总预算。',
      '确认偏好',
      { confirmButtonText: '确认', cancelButtonText: '返回' },
    )
  } catch {
    return
  }
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const fields = clear
      ? { departurePeriod: null, pricePreference: null, hotelLimitCents: null }
      : preference.value
    const result = await api<Preference>('/memory', 'PUT', {
      ...fields,
      version: preference.value.version,
      confirmed: true,
    })
    if (active) {
      preference.value = result
      notice.value = clear ? '已清空保存的偏好' : '偏好已保存；需要时再应用到当前草稿'
    }
  } catch (failure) {
    if (active) error.value = (failure as Error).message
  } finally {
    if (active) busy.value = false
  }
}
async function apply() {
  if (!props.conversation) return
  try {
    await ElMessageBox.confirm(
      '将已保存的时段和价格偏好应用到当前草稿；酒店意向价格会替换草稿偏好说明。日期和预算保持不变。',
      '应用已保存偏好',
      { confirmButtonText: '应用', cancelButtonText: '返回' },
    )
  } catch {
    return
  }
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const targetId = props.conversation.id
    const targetVersion = props.conversation.version
    const result = await api<Conversation>(`/memory/apply/${targetId}`, 'POST', {
      version: props.conversation.version,
    })
    if (active) {
      if (props.conversation?.id === targetId && props.conversation.version === targetVersion)
        emit('applied', result)
      notice.value = '已应用到草稿，请核对后再生成申请'
    }
  } catch (failure) {
    if (active) error.value = (failure as Error).message
  } finally {
    if (active) busy.value = false
  }
}
onMounted(load)
onBeforeUnmount(() => {
  active = false
})
</script>
<template>
  <details class="surface memory-panel">
    <summary>出行偏好与上下文记录 <span class="muted">由你决定记住什么</span></summary>
    <p class="muted">
      仅保存明确确认的偏好，不自动学习聊天。日期、预算、订单与授权以业务记录为准。
    </p>
    <p v-if="!loaded && busy" role="status">正在读取偏好…</p>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <el-alert v-if="notice" :title="notice" type="success" :closable="false" />
    <fieldset :disabled="busy || disabled || !loaded">
      <legend>长期偏好</legend>
      <div class="memory-fields">
        <label
          >出发时段<select v-model="preference.departurePeriod">
            <option :value="null">不保存</option>
            <option value="ANY">不限</option>
            <option value="MORNING">上午</option>
            <option value="AFTERNOON">下午</option>
          </select></label
        >
        <label
          >价格偏好<select v-model="preference.pricePreference">
            <option :value="null">不保存</option>
            <option value="BALANCED">均衡比较</option>
            <option value="LOWEST">优先最低价</option>
          </select></label
        >
        <label
          >酒店意向价格（元/晚）<input
            v-model.number="hotelAmount"
            type="number"
            min="1"
            max="10000"
            step="0.01"
            placeholder="不保存"
        /></label>
      </div>
      <div class="memory-actions">
        <el-button type="primary" :disabled="busy || disabled || !loaded" @click="save(false)"
          >确认保存偏好</el-button
        >
        <el-button :disabled="busy || disabled || !loaded" @click="save(true)">清空偏好</el-button>
        <el-button
          :disabled="busy || disabled || !conversation || !!conversation.tripId"
          @click="apply"
          >应用已保存偏好到草稿</el-button
        >
      </div>
    </fieldset>
    <div class="memory-actions">
      <h3>最近调用记录</h3>
      <el-button :disabled="busy || disabled" @click="load">刷新偏好与记录</el-button>
    </div>
    <p class="muted">
      历史按完整轮次压缩至最多 6000 字符；当前草稿单独提供。字符量不是 Token，DEMO 不调用模型。
    </p>
    <p v-if="loaded && !records.length">尚无调用记录，发送一次对话后刷新查看。</p>
    <ul class="hook-list">
      <li v-for="record in records" :key="record.id">
        <strong>{{
          record.operation === 'DRAFT_EXTRACT'
            ? '需求提取'
            : record.operation === 'TASK_SAVE'
              ? '任务确认保存'
              : '工具执行'
        }}</strong>
        ·
        {{
          record.status === 'SUCCEEDED'
            ? '调用完成'
            : record.status === 'FAILED'
              ? '调用失败'
              : '执行中 / 中断待核对'
        }}
        · {{ record.elapsedMs ?? '—' }} ms
        <span
          >历史 {{ record.inputChars }} → {{ record.contextChars }} 字符 · 压缩
          {{ record.omittedTurns }} 轮</span
        >
        <span
          >模型输入 / 输出 Token：{{ record.promptTokens ?? '未返回' }} /
          {{ record.completionTokens ?? '未返回' }}</span
        >
      </li>
    </ul>
  </details>
</template>
<style scoped>
.memory-panel {
  padding: 16px 20px;
  margin-bottom: 20px;
}
summary {
  cursor: pointer;
  min-height: 44px;
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
  font-weight: 600;
}
fieldset {
  border: 1px solid var(--line);
  padding: 16px;
  border-radius: 6px;
  min-width: 0;
}
.memory-fields {
  display: flex;
  gap: 16px;
  flex-wrap: wrap;
}
label {
  display: flex;
  flex-direction: column;
  gap: 8px;
  flex: 1;
  min-width: 180px;
}
select,
input {
  box-sizing: border-box;
  width: 100%;
  min-height: 44px;
  border: 1px solid var(--line);
  border-radius: 5px;
  padding: 8px;
  background: white;
  color: var(--ink);
}
.memory-actions {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  margin-top: 16px;
}
.memory-actions .el-button {
  min-height: 44px;
  margin-left: 0;
}
.hook-list {
  padding-left: 20px;
  max-height: 320px;
  overflow: auto;
}
.hook-list li {
  padding: 12px 0;
  border-bottom: 1px solid var(--line);
}
.hook-list span {
  display: block;
  color: var(--muted);
  line-height: 1.6;
}
</style>
