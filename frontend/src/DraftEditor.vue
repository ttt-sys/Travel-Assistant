<script setup lang="ts">
import {
  ElButton,
  ElDatePicker,
  ElForm,
  ElFormItem,
  ElInput,
  ElInputNumber,
  ElOption,
  ElSelect,
} from 'element-plus'
import { reactive } from 'vue'
import type { Draft, DraftIssue } from './conversation'
import { departureNames, priceNames } from './conversation'
const props = defineProps<{ draft: Draft; issues: DraftIssue[]; busy: boolean }>()
const emit = defineEmits<{ save: [draft: Draft]; cancel: [] }>()
// 编辑器由父组件按草稿版本挂载；不覆盖用户正在修改的本地输入。
const form = reactive({
  ...props.draft,
  budgetYuan: props.draft.budgetCents == null ? undefined : props.draft.budgetCents / 100,
})
const cities = ['杭州', '上海', '北京', '广州', '深圳', '成都', '南京']
function save() {
  const { budgetYuan, ...draft } = form
  emit('save', { ...draft, budgetCents: budgetYuan == null ? null : Math.round(budgetYuan * 100) })
}
</script>
<template>
  <el-form label-position="top" @submit.prevent="save">
    <div class="draft-fields">
      <el-form-item
        v-for="field in ['origin', 'destination'] as const"
        :key="field"
        :label="field === 'origin' ? '出发城市' : '目的城市'"
      >
        <el-select
          v-model="form[field]"
          clearable
          :aria-label="field === 'origin' ? '草稿出发城市' : '草稿目的城市'"
        >
          <el-option v-for="city in cities" :key="city" :value="city" :label="city" />
        </el-select>
      </el-form-item>
      <el-form-item
        v-for="field in ['startDate', 'endDate'] as const"
        :key="field"
        :label="field === 'startDate' ? '出发日期' : '返程日期'"
      >
        <el-date-picker
          v-model="form[field]"
          type="date"
          value-format="YYYY-MM-DD"
          :aria-label="field === 'startDate' ? '草稿出发日期' : '草稿返程日期'"
          style="width: 100%"
        />
      </el-form-item>
    </div>
    <el-form-item label="出差事由"
      ><el-input
        v-model="form.purpose"
        aria-label="草稿出差事由"
        type="textarea"
        :maxlength="300"
        :rows="2"
    /></el-form-item>
    <el-form-item label="总预算（元）"
      ><el-input-number
        v-model="form.budgetYuan"
        aria-label="草稿预算（元）"
        :precision="2"
        :min="1"
        :max="100000"
        :step="0.01"
        controls-position="right"
    /></el-form-item>
    <el-form-item label="会议地点（选填）"
      ><el-input v-model="form.meetingLocation" aria-label="草稿会议地点" :maxlength="200"
    /></el-form-item>
    <div class="draft-fields">
      <el-form-item label="出发时段"
        ><el-select v-model="form.departurePeriod" aria-label="草稿出发时段"
          ><el-option
            v-for="(label, value) in departureNames"
            :key="value"
            :value="value"
            :label="label" /></el-select
      ></el-form-item>
      <el-form-item label="价格偏好"
        ><el-select v-model="form.pricePreference" aria-label="草稿价格偏好"
          ><el-option
            v-for="(label, value) in priceNames"
            :key="value"
            :value="value"
            :label="label" /></el-select
      ></el-form-item>
    </div>
    <el-form-item label="其他偏好（选填）"
      ><el-input
        v-model="form.preferences"
        aria-label="草稿其他偏好"
        type="textarea"
        :maxlength="600"
        :rows="2"
    /></el-form-item>
    <p class="muted">可先保存缺项草稿，补齐后再确认生成申请。</p>
    <div class="editor-actions">
      <el-button :disabled="busy" @click="emit('cancel')">取消编辑</el-button
      ><el-button native-type="submit" type="primary" :loading="busy">保存草稿修改</el-button>
    </div>
  </el-form>
</template>
<style scoped>
.draft-fields {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 0 14px;
}
.editor-actions {
  display: flex;
  justify-content: flex-end;
  margin-top: 16px;
  gap: 8px;
}
@media (max-width: 480px) {
  .draft-fields {
    grid-template-columns: 1fr;
  }
  .editor-actions {
    flex-wrap: wrap;
  }
}
</style>
