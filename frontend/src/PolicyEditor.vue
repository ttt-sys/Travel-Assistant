<script setup lang="ts">
import { ElAlert, ElButton, ElInput, ElOption, ElSelect } from 'element-plus'
import { onBeforeUnmount, ref } from 'vue'
import { attachmentRequest } from './api'
import { today, type PolicyDetail } from './knowledge'
const props = defineProps<{ detail?: PolicyDetail; departments: { id: string; name: string }[] }>()
const emit = defineEmits<{ saved: [detail: PolicyDetail]; cancel: [] }>()
const latest = props.detail?.versions[0]
const title = ref(props.detail?.document.title || '')
const departmentId = ref(props.detail?.document.departmentId || '')
const effectiveFrom = ref(latest?.effectiveFrom || today())
const effectiveTo = ref(latest?.effectiveTo || `${Number(today().slice(0, 4)) + 1}-12-31`)
const hotel = ref(latest?.rules.hotelLimitCents ? String(latest.rules.hotelLimitCents / 100) : '')
const budget = ref(
  latest?.rules.maxTripBudgetCents ? String(latest.rules.maxTripBudgetCents / 100) : '',
)
const rail = ref(latest?.rules.railClass || '')
const file = ref<File | null>(null)
const busy = ref(false)
const error = ref('')
let active = true
onBeforeUnmount(() => {
  active = false
})
function selectFile(event: Event) {
  file.value = (event.target as HTMLInputElement).files?.[0] || null
}
function cents(value: string) {
  if (!value) return null
  if (!/^\d+(\.\d{1,2})?$/.test(value) || Number(value) < 1 || Number(value) > 100000)
    throw new Error('规则金额须为 1–100000 元，最多两位小数')
  return Math.round(Number(value) * 100)
}
async function save() {
  if (busy.value) return
  error.value = ''
  try {
    if (!title.value.trim() || !file.value) throw new Error('请填写标题并选择制度文件')
    if (file.value.size > 131072) throw new Error('文件不能超过 128KiB')
    if (!effectiveFrom.value || !effectiveTo.value || effectiveFrom.value > effectiveTo.value)
      throw new Error('请填写有效的生效日期范围')
    const form = new FormData()
    form.append(
      'metadata',
      new Blob(
        [
          JSON.stringify({
            title: title.value.trim(),
            departmentId: departmentId.value || null,
            effectiveFrom: effectiveFrom.value,
            effectiveTo: effectiveTo.value,
            revision: props.detail?.document.revision || 0,
            rules: {
              hotelLimitCents: cents(hotel.value),
              maxTripBudgetCents: cents(budget.value),
              railClass: rail.value || null,
            },
          }),
        ],
        { type: 'application/json' },
      ),
    )
    form.append('file', file.value)
    busy.value = true
    const path = props.detail
      ? `/knowledge/documents/${props.detail.document.id}/versions`
      : '/knowledge/documents'
    const response = await attachmentRequest(path, form)
    const detail: PolicyDetail = await response.json()
    if (active) emit('saved', detail)
  } catch (e) {
    if (active) error.value = (e as Error).message
  } finally {
    if (active) busy.value = false
  }
}
</script>
<template>
  <form class="policy-editor" @submit.prevent="save" :aria-busy="busy">
    <h2>{{ detail ? '上传新版本' : '新建差旅制度' }}</h2>
    <p class="muted">上传后完成分段与索引，再由你确认发布。不会直接替换现行制度。</p>
    <label for="policy-title">制度标题</label
    ><el-input id="policy-title" v-model="title" maxlength="100" :disabled="!!detail || busy" />
    <label for="policy-scope">适用范围</label>
    <el-select
      id="policy-scope"
      placeholder="本组织全员"
      v-model="departmentId"
      :disabled="!!detail || busy"
      aria-label="适用范围"
    >
      <el-option label="本组织全员" value="" /><el-option
        v-for="department in departments"
        :key="department.id"
        :label="department.name"
        :value="department.id"
      />
    </el-select>
    <div class="policy-fields">
      <div>
        <label for="policy-from">生效日期（含）</label
        ><input id="policy-from" v-model="effectiveFrom" type="date" required :disabled="busy" />
      </div>
      <div>
        <label for="policy-to">失效日期（含）</label
        ><input id="policy-to" v-model="effectiveTo" type="date" required :disabled="busy" />
      </div>
    </div>
    <label for="policy-file">制度原文 · UTF-8 TXT / Markdown</label>
    <input id="policy-file" type="file" accept=".txt,.md" :disabled="busy" @change="selectFile" />
    <p class="muted">最多 128KiB、20000 字符、100 段。空行划分段落；原文件可授权下载。</p>
    <fieldset>
      <legend>确定性规则（选填）</legend>
      <p class="muted">
        规则与本版本一起发布。金额须在原文出现，例如“酒店每晚不超过300元”。留空表示本文件不配置该项。
      </p>
      <div class="policy-fields">
        <div>
          <label for="policy-hotel">酒店上限 / 元每晚</label
          ><el-input id="policy-hotel" v-model="hotel" inputmode="decimal" :disabled="busy" />
        </div>
        <div>
          <label for="policy-budget">申请预算上限 / 元</label
          ><el-input id="policy-budget" v-model="budget" inputmode="decimal" :disabled="busy" />
        </div>
      </div>
      <label for="policy-rail">高铁最高席别</label
      ><el-select
        id="policy-rail"
        v-model="rail"
        :disabled="busy"
        aria-label="高铁最高席别"
        placeholder="本文件不配置"
        ><el-option label="本文件不配置" value="" /><el-option
          label="二等座"
          value="SECOND_CLASS" /><el-option label="一等座（含二等座）" value="FIRST_CLASS"
      /></el-select>
    </fieldset>
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
    <div class="policy-actions">
      <el-button native-type="submit" type="primary" :loading="busy">上传并建立索引</el-button
      ><el-button :disabled="busy" @click="emit('cancel')">取消</el-button>
    </div>
  </form>
</template>
<style scoped>
.policy-editor {
  display: grid;
  gap: 12px;
  max-width: 760px;
}
.policy-editor h2,
.policy-editor p {
  margin: 0;
}
.policy-editor label {
  display: block;
  font-size: 13px;
  font-weight: 600;
  margin-bottom: 4px;
}
.policy-fields {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 16px;
}
.policy-fields > div {
  min-width: 0;
}
input {
  width: 100%;
  min-height: 44px;
  padding: 8px;
  border: 1px solid var(--line);
  border-radius: 6px;
  box-sizing: border-box;
  font: inherit;
  background: #fff;
}
fieldset {
  margin: 6px 0;
  border: 1px solid var(--line);
  border-radius: 8px;
  padding: 16px;
  display: grid;
  gap: 12px;
  min-width: 0;
}
.policy-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
.policy-actions .el-button {
  min-height: 44px;
  margin: 0;
}
@media (max-width: 600px) {
  .policy-fields {
    grid-template-columns: 1fr;
  }
}
</style>
