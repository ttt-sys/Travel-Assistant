<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ArrowLeft, Right, InfoFilled } from '@element-plus/icons-vue'
import {
  ElAlert,
  ElButton,
  ElDatePicker,
  ElForm,
  ElFormItem,
  ElIcon,
  ElInput,
  ElInputNumber,
  ElMessage,
  ElOption,
  ElSelect,
  type FormInstance,
  type FormRules,
} from 'element-plus'
import { api, user } from './api'
import type { Trip, TripInput } from './types'
import { departureNames, priceNames } from './conversation'
const route = useRoute()
const router = useRouter()
const formRef = ref<FormInstance>()
const busy = ref(false)
const loading = ref(true)
const error = ref('')
const version = ref(0)
const cities = ref<string[]>([])
const editing = computed(() => !!route.params.id)
const nextDate = (days: number) => {
  const d = new Date()
  d.setDate(d.getDate() + days)
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}
const form = reactive({
  origin: '杭州',
  destination: '上海',
  startDate: nextDate(3),
  endDate: nextDate(5),
  purpose: '',
  budgetYuan: 2000,
  preferences: '',
  meetingLocation: '',
  departurePeriod: 'ANY' as TripInput['departurePeriod'],
  pricePreference: 'BALANCED' as TripInput['pricePreference'],
})
const rules: FormRules = {
  origin: [{ required: true, message: '请选择出发城市', trigger: 'change' }],
  destination: [{ required: true, message: '请选择目的城市', trigger: 'change' }],
  startDate: [{ required: true, message: '请选择出发日期', trigger: 'change' }],
  endDate: [{ required: true, message: '请选择返程日期', trigger: 'change' }],
  purpose: [
    { required: true, min: 4, max: 300, message: '请填写 4–300 字的出差事由', trigger: 'blur' },
  ],
  budgetYuan: [
    {
      required: true,
      type: 'number',
      min: 1,
      max: 100000,
      message: '预算范围为 1–100000 元',
      trigger: 'change',
    },
  ],
}
async function save() {
  if (!(await formRef.value?.validate().catch(() => false))) return
  if (form.origin === form.destination) {
    error.value = '出发地和目的地不能相同'
    return
  }
  if (form.endDate < form.startDate) {
    error.value = '返程日期不能早于出发日期'
    return
  }
  busy.value = true
  error.value = ''
  const input: TripInput = {
    origin: form.origin,
    destination: form.destination,
    startDate: form.startDate,
    endDate: form.endDate,
    purpose: form.purpose.trim(),
    budgetCents: Math.round(form.budgetYuan * 100),
    preferences: (form.preferences || '').trim(),
    meetingLocation: form.meetingLocation?.trim(),
    departurePeriod: form.departurePeriod,
    pricePreference: form.pricePreference,
  }
  try {
    const result = await api<Trip>(
      editing.value ? `/trips/${route.params.id}?version=${version.value}` : '/trips',
      editing.value ? 'PUT' : 'POST',
      input,
    )
    ElMessage.success(editing.value ? '申请已修改，请重新规划行程' : '申请已保存，下一步规划行程')
    await router.push(`/trips/${result.id}`)
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
onMounted(async () => {
  try {
    const config = await api<{ cities: string[] }>('/config')
    cities.value = config.cities
    if (editing.value) {
      const trip = await api<Trip>(`/trips/${route.params.id}`)
      version.value = trip.version
      Object.assign(form, trip.request, {
        budgetYuan: trip.request.budgetCents / 100,
        preferences: trip.request.preferences ?? '',
        meetingLocation: trip.request.meetingLocation ?? '',
        departurePeriod: trip.request.departurePeriod ?? 'ANY',
        pricePreference: trip.request.pricePreference ?? 'BALANCED',
      })
    }
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    loading.value = false
  }
})
</script>
<template>
  <el-button
    text
    :icon="ArrowLeft"
    @click="router.push(editing ? `/trips/${route.params.id}` : '/')"
    class="back-button"
    >{{ editing ? '返回差旅详情' : '返回我的差旅' }}</el-button
  >
  <div class="page-heading">
    <div>
      <p class="eyebrow teal">TRAVEL REQUEST</p>
      <h1>{{ editing ? '修改差旅申请' : '新建差旅申请' }}</h1>
      <p class="muted">先明确出行需求，再由规划助手为你推荐合规行程。</p>
    </div>
  </div>
  <div v-if="loading" class="surface empty-state" role="status">正在加载申请表…</div>
  <div v-else class="form-layout">
    <section class="surface form-surface">
      <div class="section-heading">
        <span class="section-number">01</span>
        <div>
          <h2>出行信息</h2>
          <p>请填写本次出差的基本安排</p>
        </div>
      </div>
      <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" class="mb" />
      <el-alert
        v-if="editing"
        title="保存修改会使原方案与审批失效，需要重新规划和提交。"
        type="warning"
        show-icon
        :closable="false"
        class="mb"
      />
      <el-form
        ref="formRef"
        :model="form"
        :rules="rules"
        label-position="top"
        size="large"
        @submit.prevent="save"
      >
        <div class="form-grid">
          <el-form-item label="出发城市" prop="origin"
            ><el-select v-model="form.origin" aria-label="出发城市"
              ><el-option
                v-for="city in cities"
                :key="city"
                :value="city"
                :label="city" /></el-select></el-form-item
          ><el-form-item label="目的城市" prop="destination"
            ><el-select v-model="form.destination" aria-label="目的城市"
              ><el-option
                v-for="city in cities"
                :key="city"
                :value="city"
                :label="city" /></el-select
          ></el-form-item>
          <el-form-item label="出发日期" prop="startDate"
            ><el-date-picker
              v-model="form.startDate"
              type="date"
              value-format="YYYY-MM-DD"
              format="YYYY-MM-DD"
              aria-label="出发日期"
              style="width: 100%" /></el-form-item
          ><el-form-item label="返程日期" prop="endDate"
            ><el-date-picker
              v-model="form.endDate"
              type="date"
              value-format="YYYY-MM-DD"
              format="YYYY-MM-DD"
              aria-label="返程日期"
              style="width: 100%"
          /></el-form-item>
        </div>
        <el-form-item label="出差事由" prop="purpose"
          ><el-input
            v-model="form.purpose"
            type="textarea"
            :rows="3"
            :maxlength="300"
            show-word-limit
            placeholder="例如：赴上海参加客户项目验收，与交付团队确认上线计划。"
            aria-label="出差事由"
        /></el-form-item>
        <div class="section-heading section-divider">
          <span class="section-number">02</span>
          <div>
            <h2>预算与行程偏好</h2>
            <p>预算涵盖交通、住宿及其他报销费用</p>
          </div>
        </div>
        <el-form-item label="申请预算（元）" prop="budgetYuan"
          ><el-input-number
            v-model="form.budgetYuan"
            :precision="2"
            :min="1"
            :max="100000"
            :step="0.01"
            controls-position="right"
            aria-label="申请预算（元）"
        /></el-form-item>
        <el-form-item label="会议地点（选填）"
          ><el-input
            v-model="form.meetingLocation"
            aria-label="会议地点"
            :maxlength="200"
            placeholder="仅作申请备注，不提供距离计算"
        /></el-form-item>
        <div class="form-grid">
          <el-form-item label="出发时段"
            ><el-select v-model="form.departurePeriod" aria-label="出发时段"
              ><el-option
                v-for="(label, value) in departureNames"
                :key="value"
                :label="label"
                :value="value" /></el-select
          ></el-form-item>
          <el-form-item label="价格偏好"
            ><el-select v-model="form.pricePreference" aria-label="价格偏好"
              ><el-option
                v-for="(label, value) in priceNames"
                :key="value"
                :label="label"
                :value="value" /></el-select
          ></el-form-item>
        </div>
        <el-form-item label="行程偏好（选填）"
          ><el-input
            v-model="form.preferences"
            type="textarea"
            :rows="3"
            :maxlength="600"
            show-word-limit
            placeholder="例如：住宿优先控制成本，希望保留市内交通与餐饮预算。"
            aria-label="行程偏好"
        /></el-form-item>
        <div class="form-actions">
          <span class="muted">申请人 · {{ user?.name }}</span
          ><el-button native-type="submit" type="primary" :loading="busy"
            >{{ editing ? '保存修改' : '保存并规划行程'
            }}<el-icon class="el-icon--right"><Right /></el-icon
          ></el-button>
        </div>
      </el-form>
    </section>
    <aside class="form-aside">
      <div class="aside-heading">
        <el-icon><InfoFilled /></el-icon>
        <h3>申请前，了解这些规则</h3>
      </div>
      <dl>
        <dt>行程范围</dt>
        <dd>支持 7 个演示城市，出发日期在未来一年内，行程跨度最多 14 天。</dd>
        <dt>差旅标准</dt>
        <dd>高铁二等座，酒店每晚不超过 ¥400，方案总价不超过申请预算。</dd>
        <dt>审批顺序</dt>
        <dd>员工选定方案 → 经理审批 → 模拟预订 → 员工报销 → 财务审核。</dd>
        <dt>演示边界</dt>
        <dd>交通和酒店报价来自模拟目录。报销只登记票据编号，不做发票验真和真实打款。</dd>
      </dl>
    </aside>
  </div>
</template>
