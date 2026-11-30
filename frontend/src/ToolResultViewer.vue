<script setup lang="ts">
import { ElAlert, ElButton, ElDialog } from 'element-plus'
import { computed, onUnmounted, ref, watch } from 'vue'
import { api } from './api'
import { toolNames } from './agent-run'

const props = defineProps<{ runId: string; toolName: string }>()
const emit = defineEmits<{ close: [] }>()
const loading = ref(false)
const error = ref('')
const content = ref('')
const page = ref(0)
const pageSize = 6000
const pages = computed(() => Math.max(1, Math.ceil(content.value.length / pageSize)))
const visible = computed(() =>
  content.value.slice(page.value * pageSize, (page.value + 1) * pageSize),
)
let generation = 0

/** 每次只渲染一段文本；切换任务或关闭后丢弃迟到响应，原文不作为HTML执行。 */
async function load() {
  const current = ++generation
  loading.value = true
  error.value = ''
  content.value = ''
  page.value = 0
  try {
    const result = await api<unknown>(
      `/agent-runs/${encodeURIComponent(props.runId)}/results/${encodeURIComponent(props.toolName)}`,
    )
    if (current === generation) content.value = JSON.stringify(result, null, 2)
  } catch (failure) {
    if (current === generation)
      error.value = failure instanceof Error ? failure.message : '结果读取失败'
  } finally {
    if (current === generation) loading.value = false
  }
}
watch(() => [props.runId, props.toolName], load, { immediate: true })
onUnmounted(() => generation++)
</script>

<template>
  <el-dialog
    :model-value="true"
    :title="`${toolNames[toolName] || toolName} · 实际返回结果`"
    width="min(900px, 94vw)"
    @close="emit('close')"
  >
    <p v-if="loading" role="status">正在读取已保存结果…</p>
    <template v-else-if="error"
      ><el-alert :title="error" type="error" :closable="false" /><el-button
        class="retry-result"
        @click="load"
        >重新读取</el-button
      ></template
    >
    <template v-else>
      <p class="muted">这是该步骤已保存的原始结果。长内容分段显示，不截断已保存数据。</p>
      <div class="result-pages">
        <el-button :disabled="page === 0" @click="page--">上一段</el-button>
        <span aria-live="polite"
          >第 {{ page + 1 }} / {{ pages }} 段 · {{ content.length.toLocaleString() }} 字符</span
        >
        <el-button :disabled="page + 1 >= pages" @click="page++">下一段</el-button>
      </div>
      <pre class="result-text" tabindex="0" aria-label="工具结果正文">{{ visible }}</pre>
    </template>
    <template #footer><el-button @click="emit('close')">关闭</el-button></template>
  </el-dialog>
</template>

<style scoped>
.retry-result {
  margin-top: 16px;
  min-height: 44px;
}
.result-pages {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  align-items: center;
  margin: 16px 0;
}
.result-pages .el-button {
  margin-left: 0;
  min-height: 44px;
}
.result-text {
  max-height: 55vh;
  overflow: auto;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  background: var(--canvas);
  padding: 16px;
  border: 1px solid var(--line);
  border-radius: 8px;
  line-height: 1.6;
}
</style>
