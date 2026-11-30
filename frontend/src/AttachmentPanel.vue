<script setup lang="ts">
import { defineAsyncComponent, onMounted, onUnmounted, ref } from 'vue'
import { ElAlert, ElButton, ElDialog, ElInput, ElMessageBox } from 'element-plus'
import { api, attachmentRequest } from './api'
import type { Attachment } from './fulfillment'
const PdfReceiptPreview = defineAsyncComponent(() => import('./PdfReceiptPreview.vue'))
const props = defineProps<{ tripId: string; editable: boolean; disabled: boolean }>()
const emit = defineEmits<{ updated: [] }>()
const attachments = ref<Attachment[]>([])
const receiptNo = ref('')
const selected = ref<File | null>(null)
const fileInput = ref<HTMLInputElement | null>(null)
const busy = ref(false)
const error = ref('')
const previewUrl = ref('')
const previewName = ref('')
const previewType = ref<'image' | 'pdf'>('image')
const previewError = ref('')
const previewOpen = ref(false)
let disposed = false
async function load() {
  try {
    const result = await api<Attachment[]>(`/trips/${props.tripId}/attachments`)
    if (!disposed) attachments.value = result
  } catch (e) {
    if (!disposed) error.value = (e as Error).message
  }
}
function choose(event: Event) {
  selected.value = (event.target as HTMLInputElement).files?.[0] || null
}
async function upload() {
  if (busy.value || props.disabled) return
  error.value = ''
  if (!selected.value || !receiptNo.value.trim()) {
    error.value = '请填写与报销明细一致的票据编号，并选择凭证文件'
    return
  }
  if (selected.value.size > 1048576) {
    error.value = '文件不能超过 1 MB'
    return
  }
  busy.value = true
  try {
    const form = new FormData()
    form.append('receiptNo', receiptNo.value.trim())
    form.append('file', selected.value)
    await attachmentRequest(`/trips/${props.tripId}/attachments`, form)
    selected.value = null
    if (fileInput.value) fileInput.value.value = ''
    await load()
    emit('updated')
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
/** 下载通过授权接口取得 Blob；图片与PDF预览关闭后释放 URL，不将令牌放入查询串。 */
async function open(item: Attachment, preview = false) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    const response = await attachmentRequest(`/trips/${props.tripId}/attachments/${item.id}`)
    const url = URL.createObjectURL(await response.blob())
    if (disposed) {
      URL.revokeObjectURL(url)
      return
    }
    if (preview && ['image/png', 'image/jpeg', 'application/pdf'].includes(item.contentType)) {
      releasePreview()
      previewType.value = item.contentType === 'application/pdf' ? 'pdf' : 'image'
      previewError.value = ''
      previewUrl.value = url
      previewName.value = item.fileName
      previewOpen.value = true
    } else {
      const link = document.createElement('a')
      link.href = url
      link.download = item.fileName
      link.click()
      window.setTimeout(() => URL.revokeObjectURL(url), 1000)
    }
  } catch (e) {
    if (!disposed) error.value = (e as Error).message
  } finally {
    if (!disposed) busy.value = false
  }
}
async function remove(item: Attachment) {
  if (busy.value || props.disabled) return
  try {
    await ElMessageBox.confirm(`删除凭证“${item.fileName}”？`, '删除凭证', { type: 'warning' })
  } catch {
    return
  }
  busy.value = true
  try {
    await api(`/trips/${props.tripId}/attachments/${item.id}`, 'DELETE')
    await load()
    emit('updated')
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
function releasePreview() {
  if (previewUrl.value) URL.revokeObjectURL(previewUrl.value)
  previewUrl.value = ''
}
onMounted(load)
onUnmounted(() => {
  disposed = true
  releasePreview()
})
</script>
<template>
  <section class="attachment-panel" aria-label="报销凭证">
    <h3>
      报销凭证 <small>{{ attachments.length }} / 16</small>
    </h3>
    <p class="muted">
      按票据编号关联费用明细。支持 PDF、PNG、JPEG，单份不超过 1 MB；审核期间冻结，财务可授权查看。
    </p>
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon class="mb" />
    <div v-if="editable" class="attachment-form">
      <label
        >凭证对应的票据编号<el-input
          v-model="receiptNo"
          maxlength="80"
          aria-label="凭证对应的票据编号"
          :disabled="busy || disabled"
      /></label>
      <label
        >选择凭证文件<input
          ref="fileInput"
          type="file"
          accept="application/pdf,image/png,image/jpeg"
          :disabled="busy || disabled"
          @change="choose"
      /></label>
      <el-button
        type="primary"
        :loading="busy"
        :disabled="disabled || attachments.length >= 16"
        @click="upload"
        >上传凭证</el-button
      >
    </div>
    <p v-if="!attachments.length" class="muted">尚未上传凭证。</p>
    <ul class="attachment-list">
      <li v-for="item in attachments" :key="item.id">
        <div>
          <strong>{{ item.fileName }}</strong
          ><small>票据 {{ item.receiptNo }} · {{ Math.ceil(item.sizeBytes / 1024) }} KB</small>
        </div>
        <div>
          <el-button
            v-if="['image/png', 'image/jpeg', 'application/pdf'].includes(item.contentType)"
            text
            :disabled="busy"
            @click="open(item, true)"
            >预览</el-button
          ><el-button text :disabled="busy" @click="open(item)">下载</el-button
          ><el-button
            v-if="editable"
            text
            type="danger"
            :disabled="busy || disabled"
            @click="remove(item)"
            >删除</el-button
          >
        </div>
      </li>
    </ul>
    <el-dialog
      v-model="previewOpen"
      :title="previewName"
      width="min(720px, 92vw)"
      @close="releasePreview"
    >
      <el-alert v-if="previewError" :title="previewError" type="error" :closable="false" />
      <img
        v-if="previewUrl && previewType === 'image'"
        :src="previewUrl"
        :alt="previewName"
        class="receipt-preview"
        @error="previewError = '图片无法显示，请关闭后重新打开，或下载查看。'"
      />
      <template v-if="previewUrl && previewType === 'pdf'">
        <p class="muted">逐页查看凭证；需要原文件时可关闭预览后下载。</p>
        <PdfReceiptPreview :url="previewUrl" />
      </template>
    </el-dialog>
  </section>
</template>
<style scoped>
.attachment-panel {
  margin-top: 24px;
  padding-top: 20px;
  border-top: 1px solid var(--line);
}
.attachment-panel h3 small {
  font-weight: normal;
  color: var(--muted);
  margin-left: 8px;
}
.attachment-form {
  display: flex;
  align-items: flex-end;
  gap: 12px;
  flex-wrap: wrap;
}
.attachment-form label {
  display: grid;
  gap: 8px;
  flex: 1;
  min-width: 180px;
}
.attachment-form input[type='file'] {
  padding: 10px 0;
  width: 100%;
}
.attachment-list {
  list-style: none;
  padding: 0;
}
.attachment-list li {
  display: flex;
  justify-content: space-between;
  gap: 10px;
  padding: 12px 0;
  border-bottom: 1px solid var(--line);
}
.attachment-list strong {
  overflow-wrap: anywhere;
}
.attachment-list small {
  display: block;
  margin-top: 5px;
  color: var(--muted);
}

.receipt-preview {
  display: block;
  width: 100%;
  max-height: 65vh;
  object-fit: contain;
}
@media (max-width: 600px) {
  .attachment-form .el-button {
    width: 100%;
    min-height: 44px;
  }
  .attachment-list li {
    flex-direction: column;
  }
  .attachment-list .el-button {
    min-height: 44px;
  }
}
</style>
