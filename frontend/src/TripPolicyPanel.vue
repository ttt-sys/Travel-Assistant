<script setup lang="ts">
import { ElAlert, ElButton } from 'element-plus'
import { onBeforeUnmount, ref, watch } from 'vue'
import { api } from './api'
import type { Citation } from './knowledge'
const props = defineProps<{
  tripId: string
  version: number
  plans: { id: string; title: string }[]
}>()
interface PolicyCheck {
  locked: boolean
  evaluations: {
    planId: string
    evaluation: { compliant: boolean; violations: string[]; sources: Citation[] }
  }[]
}
const result = ref<PolicyCheck | null>(null)
const error = ref('')
const busy = ref(false)
let sequence = 0
onBeforeUnmount(() => {
  sequence++
})
async function load() {
  const request = ++sequence
  busy.value = true
  error.value = ''
  try {
    const response = await api<PolicyCheck>(`/knowledge/trips/${props.tripId}/check`)
    if (request === sequence) result.value = response
  } catch (e) {
    if (request === sequence) error.value = (e as Error).message
  } finally {
    if (request === sequence) busy.value = false
  }
}
watch(() => [props.tripId, props.version], load, { immediate: true })
</script>
<template>
  <section class="trip-policy">
    <div class="policy-header">
      <h3>制度校验依据</h3>
      <el-button text :loading="busy" @click="load">刷新依据</el-button>
    </div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <p v-if="result" class="muted">
      {{
        result.locked
          ? '以下为提交审批时冻结的规则依据。制度后续更新不改写本次审批快照。'
          : '按申请出发日期和所属部门校验；选择及提交时，后端会再次检查最新制度。'
      }}
    </p>
    <p v-if="result && !result.evaluations.length" class="muted">
      {{
        result.locked
          ? '该历史申请在知识库上线前提交，没有制度引用快照。'
          : '生成方案后显示校验结果。'
      }}
    </p>
    <details v-for="check in result?.evaluations" :key="check.planId">
      <summary>
        {{ plans.find((plan) => plan.id === check.planId)?.title ?? '行程方案' }} ·
        {{ check.evaluation.compliant ? '校验通过' : '不符合差标' }}
      </summary>
      <p v-if="check.evaluation.violations.length">{{ check.evaluation.violations.join('；') }}</p>
      <p v-if="!check.evaluation.sources.length" class="muted">
        使用基础演示规则：酒店 400 元/晚、高铁二等座、总价不超过申请预算。
      </p>
      <blockquote
        v-for="source in check.evaluation.sources"
        :key="`${source.documentId}-${source.version}-${source.paragraph}`"
      >
        <strong>{{ source.title }} · v{{ source.version }} · 第 {{ source.paragraph }} 段</strong>
        <p>{{ source.quote }}</p>
      </blockquote>
    </details>
    <RouterLink to="/knowledge">查看制度或提问 →</RouterLink>
  </section>
</template>
<style scoped>
.trip-policy {
  margin: 16px 0;
  padding: 16px;
  border: 1px solid var(--line);
  border-radius: 8px;
}
.policy-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
}
.policy-header h3 {
  margin: 0;
}
.trip-policy p {
  font-size: 13px;
  line-height: 1.8;
}
.trip-policy summary {
  min-height: 44px;
  padding: 12px 0;
  box-sizing: border-box;
  cursor: pointer;
  overflow-wrap: anywhere;
}
.trip-policy blockquote {
  margin: 8px 0;
  padding: 8px 12px;
  border-left: 3px solid var(--line);
  font-size: 12px;
  overflow-wrap: anywhere;
}
.trip-policy blockquote p {
  white-space: pre-wrap;
}
.trip-policy a {
  display: inline-flex;
  align-items: center;
  min-height: 44px;
  color: var(--accent);
  font-size: 13px;
}
.trip-policy :deep(.el-button) {
  min-height: 44px;
}
</style>
