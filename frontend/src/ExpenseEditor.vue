<script setup lang="ts">
import {
  ElAlert,
  ElButton,
  ElDatePicker,
  ElInput,
  ElInputNumber,
  ElOption,
  ElSelect,
} from 'element-plus'
import { computed, ref } from 'vue'
import { Plus, Delete } from '@element-plus/icons-vue'
import { money, type ExpenseLine, type Trip } from './types'
const props = defineProps<{ trip: Trip; busy: boolean }>()
const emit = defineEmits<{ submit: [items: ExpenseLine[]] }>()
const categories = [
  { id: 'TRANSPORT', name: '交通' },
  { id: 'HOTEL', name: '住宿' },
  { id: 'MEAL', name: '餐饮' },
  { id: 'OTHER', name: '其他' },
]
interface EditableLine {
  key: string
  category: string
  date: string
  receiptNo: string
  amountYuan: number
  description: string
}
const items = ref<EditableLine[]>(
  props.trip.expense?.items.map((item) => ({
    ...item,
    key: crypto.randomUUID(),
    amountYuan: item.amountCents / 100,
  })) ?? [
    {
      key: crypto.randomUUID(),
      category: 'TRANSPORT',
      date: props.trip.request.startDate,
      receiptNo: '',
      amountYuan: 0,
      description: '',
    },
  ],
)
const error = ref('')
const total = computed(() =>
  items.value.reduce((sum, item) => sum + Math.round((item.amountYuan || 0) * 100), 0),
)
function add() {
  items.value.push({
    key: crypto.randomUUID(),
    category: 'OTHER',
    date: props.trip.request.startDate,
    receiptNo: '',
    amountYuan: 0,
    description: '',
  })
}
/** 表单只做交互校验；后端独立核算总金额、校验日期与票据唯一性。 */
function submit() {
  error.value = ''
  if (
    items.value.some(
      (item) =>
        !item.date ||
        !item.receiptNo.trim() ||
        !item.description.trim() ||
        !item.amountYuan ||
        item.amountYuan <= 0,
    )
  ) {
    error.value = '请补全每条费用的日期、金额、票据编号和用途'
    return
  }
  if (total.value > props.trip.request.budgetCents) {
    error.value = '报销总额超过申请预算，请核对费用'
    return
  }
  emit(
    'submit',
    items.value.map(({ category, date, receiptNo, amountYuan, description }) => ({
      category,
      date,
      receiptNo: receiptNo.trim(),
      amountCents: Math.round(amountYuan * 100),
      description: description.trim(),
    })),
  )
}
</script>
<template>
  <form @submit.prevent="submit">
    <p class="muted">登记实际费用与票据编号。演示支持提前提交行程日期内的费用，不做发票验真。</p>
    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" class="mb" />
    <div v-for="(item, index) in items" :key="item.key" class="expense-item">
      <div class="expense-item-heading">
        <strong>费用 {{ String(index + 1).padStart(2, '0') }}</strong
        ><el-button
          text
          type="danger"
          :icon="Delete"
          :disabled="items.length === 1 || busy"
          :aria-label="`删除费用${index + 1}`"
          @click="items.splice(index, 1)"
          >删除</el-button
        >
      </div>
      <div class="expense-fields">
        <label
          >费用类型<el-select v-model="item.category" :aria-label="`费用${index + 1}类型`"
            ><el-option
              v-for="category in categories"
              :key="category.id"
              :value="category.id"
              :label="category.name" /></el-select></label
        ><label
          >发生日期<el-date-picker
            v-model="item.date"
            type="date"
            value-format="YYYY-MM-DD"
            :aria-label="`费用${index + 1}日期`"
            style="width: 100%" /></label
        ><label
          >金额（元）<el-input-number
            v-model="item.amountYuan"
            :min="0"
            :step="0.01"
            :max="100000"
            :precision="2"
            controls-position="right"
            :aria-label="`费用${index + 1}金额`" /></label
        ><label
          >票据编号<el-input
            v-model="item.receiptNo"
            :maxlength="80"
            placeholder="填写唯一票据编号"
            :aria-label="`费用${index + 1}票据编号`" /></label
        ><label class="wide"
          >费用用途<el-input
            v-model="item.description"
            :maxlength="200"
            placeholder="例如：杭州至上海往返高铁"
            :aria-label="`费用${index + 1}用途`"
        /></label>
      </div>
    </div>
    <el-button :icon="Plus" :disabled="items.length >= 30 || busy" @click="add">添加费用</el-button>
    <div class="expense-submit">
      <div>
        <span class="muted">报销合计</span><strong>{{ money(total) }}</strong
        ><small>申请预算 {{ money(trip.request.budgetCents) }}</small>
      </div>
      <el-button native-type="submit" type="primary" :loading="busy">提交报销审核</el-button>
    </div>
  </form>
</template>
