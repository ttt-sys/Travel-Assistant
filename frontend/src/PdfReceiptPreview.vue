<script setup lang="ts">
import { nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { ElAlert, ElButton } from 'element-plus'
import {
  getDocument,
  GlobalWorkerOptions,
  type PDFDocumentLoadingTask,
  type PDFDocumentProxy,
  type RenderTask,
} from 'pdfjs-dist'
import workerUrl from 'pdfjs-dist/build/pdf.worker.min.mjs?url'

const props = defineProps<{ url: string }>()
const canvas = ref<HTMLCanvasElement | null>(null)
const page = ref(1),
  total = ref(0),
  loading = ref(false),
  error = ref('')
let document: PDFDocumentProxy | undefined
let task: PDFDocumentLoadingTask | undefined
let rendering: RenderTask | undefined
let generation = 0
GlobalWorkerOptions.workerSrc = workerUrl

/** 仅渲染当前页的静态画布，不执行PDF动作/脚本或创建可点击链接；关闭即销毁解析任务。 */
async function load() {
  const current = ++generation
  rendering?.cancel()
  if (task) await task.destroy()
  if (current !== generation) return
  loading.value = true
  error.value = ''
  page.value = 1
  total.value = 0
  document = undefined
  const assets = `${import.meta.env.BASE_URL}pdf-assets/`
  task = getDocument({
    url: props.url,
    cMapUrl: assets + 'cmaps/',
    cMapPacked: true,
    standardFontDataUrl: assets + 'standard_fonts/',
    wasmUrl: assets + 'wasm/',
    iccUrl: assets + 'iccs/',
    enableXfa: false,
    disableWorkerRendering: true,
  })
  try {
    const loaded = await task.promise
    if (current !== generation) return
    document = loaded
    total.value = loaded.numPages
    await draw(current)
  } catch (failure) {
    if (current === generation) {
      error.value =
        failure instanceof Error && failure.name === 'PasswordException'
          ? '该PDF已加密，请下载后在本机查看。'
          : 'PDF无法预览，请下载原文件查看。'
      loading.value = false
    }
  }
}

async function draw(current = generation) {
  if (!document) return
  loading.value = true
  error.value = ''
  try {
    const pdfPage = await document.getPage(page.value)
    await nextTick()
    if (current !== generation || !canvas.value) return
    const natural = pdfPage.getViewport({ scale: 1 })
    // 页面可以含异常尺寸；像素预算限制单页画布，保留纵横比并适配窄屏。
    const scale = Math.min(
      1.5,
      4096 / Math.max(natural.width, natural.height),
      Math.sqrt(4_000_000 / (natural.width * natural.height)),
    )
    const viewport = pdfPage.getViewport({ scale })
    canvas.value.width = Math.ceil(viewport.width)
    canvas.value.height = Math.ceil(viewport.height)
    rendering = pdfPage.render({ canvas: canvas.value, viewport })
    await rendering.promise
  } catch (failure) {
    if (
      current === generation &&
      !(failure instanceof Error && failure.name === 'RenderingCancelledException')
    )
      error.value = '该页无法显示，请下载原文件查看。'
  } finally {
    if (current === generation) loading.value = false
  }
}
async function change(delta: number) {
  if (loading.value || page.value + delta < 1 || page.value + delta > total.value) return
  page.value += delta
  await draw()
}
watch(() => props.url, load, { immediate: true })
onBeforeUnmount(() => {
  generation++
  rendering?.cancel()
  void task?.destroy()
})
</script>

<template>
  <div class="pdf-receipt" :aria-busy="loading">
    <div v-if="total" class="pdf-controls">
      <el-button :disabled="loading || page === 1" @click="change(-1)">上一页</el-button>
      <span aria-live="polite">第 {{ page }} / {{ total }} 页</span>
      <el-button :disabled="loading || page === total" @click="change(1)">下一页</el-button>
    </div>
    <p v-if="loading" role="status">正在渲染凭证…</p>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <div v-show="!error" class="pdf-page">
      <canvas ref="canvas" role="img" :aria-label="`PDF凭证第${page}页`" />
    </div>
  </div>
</template>

<style scoped>
.pdf-controls {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
}
.pdf-controls .el-button {
  min-height: 44px;
  margin-left: 0;
}
.pdf-page {
  max-height: 60vh;
  overflow: auto;
  background: #e9efec;
  padding: 8px;
  border: 1px solid var(--line);
}
canvas {
  display: block;
  width: 100%;
  height: auto;
  background: white;
}
</style>
