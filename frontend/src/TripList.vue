<script setup lang="ts">
import { ElAlert, ElButton, ElIcon, ElInput } from 'element-plus'
import { onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Plus, Search, ArrowRight, Refresh, Suitcase } from '@element-plus/icons-vue'
import { api, user } from './api'
import { money, statusNames, dateTime, type Trip } from './types'
const router = useRouter()
const route = useRoute()
const rows = ref<Trip[]>([])
const busy = ref(false)
const error = ref('')
const search = ref(typeof route.query.query === 'string' ? route.query.query : '')
const filter = ref('ALL')
const page = ref(0)
const total = ref(0)
let generation = 0
let disposed = false
/** 查询与计数均来自服务端；旧响应不会覆盖新筛选或卸载后的状态。 */
async function load() {
  const requestGeneration = ++generation
  busy.value = true
  error.value = ''
  try {
    const params = new URLSearchParams({
      page: String(page.value),
      state: filter.value,
      query: search.value,
    })
    const result = await api<{ items: Trip[]; total: number }>(`/workspace/trips?${params}`)
    if (disposed || requestGeneration !== generation) return
    rows.value = result.items
    total.value = result.total
  } catch (failure) {
    if (!disposed && requestGeneration === generation) error.value = (failure as Error).message
  } finally {
    if (!disposed && requestGeneration === generation) busy.value = false
  }
}
function navigate(nextPage = 0, state = filter.value) {
  const target = { path: '/', query: { page: String(nextPage), state, query: search.value.trim() } }
  if (router.resolve(target).fullPath === route.fullPath) void load()
  else void router.push(target)
}
watch(
  () => route.fullPath,
  () => {
    const value = Number(route.query.page ?? 0)
    page.value = Number.isInteger(value) && value >= 0 && value <= 1000 ? value : 0
    filter.value = ['ALL', 'PENDING', 'COMPLETED'].includes(String(route.query.state))
      ? String(route.query.state)
      : 'ALL'
    search.value = typeof route.query.query === 'string' ? route.query.query : ''
    void load()
  },
  { immediate: true },
)
onBeforeUnmount(() => {
  disposed = true
  generation++
})
</script>
<template>
  <div class="page-heading">
    <div>
      <p class="eyebrow teal">
        {{ user?.role === 'EMPLOYEE' ? 'MY JOURNEYS' : 'REVIEW WORKSPACE' }}
      </p>
      <h1>
        {{
          user?.role === 'EMPLOYEE'
            ? '我的差旅'
            : user?.role === 'MANAGER'
              ? '行程审批'
              : '报销审核'
        }}
      </h1>
      <p class="muted">
        {{
          user?.role === 'EMPLOYEE'
            ? '规划下一程，让每一步进展都清晰可见。'
            : '核对申请与费用，在完整上下文中做出审核决定。'
        }}
      </p>
    </div>
    <el-button
      v-if="user?.role === 'EMPLOYEE'"
      type="primary"
      :icon="Plus"
      @click="router.push('/new')"
      >新建差旅申请</el-button
    >
  </div>
  <div class="overview-line">
    <span
      >符合条件的申请 <strong>{{ total }}</strong></span
    >
    <small>在当前权限范围内查询全部记录 · 每页最多 50 条</small>
  </div>
  <section class="surface">
    <div class="list-toolbar">
      <div class="filter-tabs" aria-label="申请状态">
        <button
          v-for="item in [
            { key: 'ALL', label: '全部申请' },
            { key: 'PENDING', label: '待我处理' },
            { key: 'COMPLETED', label: '已完成' },
          ]"
          :key="item.key"
          :class="{ active: filter === item.key }"
          @click="navigate(0, item.key)"
          :aria-pressed="filter === item.key"
        >
          {{ item.label }}
        </button>
      </div>
      <form class="search-group" @submit.prevent="navigate()">
        <el-input
          v-model="search"
          placeholder="搜索城市、事由或申请人"
          :prefix-icon="Search"
          clearable
          aria-label="搜索全部可见申请"
          maxlength="100"
        /><el-button native-type="submit" :disabled="busy">搜索</el-button
        ><el-button :icon="Refresh" aria-label="刷新申请" :loading="busy" @click="load" />
      </form>
    </div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon class="inset" />
    <div v-if="busy" class="empty-state" role="status">正在读取差旅申请…</div>
    <div v-else-if="!error && !rows.length" class="empty-state">
      <div class="empty-icon">
        <el-icon :size="34"><Suitcase /></el-icon>
      </div>
      <h2>{{ search || filter !== 'ALL' ? '没有符合条件的申请' : '你的下一程，从这里开始' }}</h2>
      <p>
        {{
          search || filter !== 'ALL'
            ? '调整搜索内容或切换状态筛选。'
            : '创建一张差旅申请，即可生成行程方案并发起审批。'
        }}
      </p>
      <el-button
        v-if="user?.role === 'EMPLOYEE' && !search && filter === 'ALL'"
        type="primary"
        :icon="Plus"
        @click="router.push('/new')"
        >创建第一张申请</el-button
      >
    </div>
    <div v-else-if="!error" class="trip-list">
      <div class="table-heading">
        <span>行程 / 出行事由</span><span>出行日期</span><span>申请预算</span><span>处理状态</span
        ><span></span>
      </div>
      <button
        v-for="trip in rows"
        :key="trip.id"
        class="trip-row"
        @click="router.push(`/trips/${trip.id}`)"
      >
        <div>
          <strong
            >{{ trip.request.origin }} <span class="route-arrow">→</span>
            {{ trip.request.destination }}</strong
          >
          <p>{{ trip.request.purpose }}</p>
          <small>{{ trip.ownerName }} · {{ dateTime(trip.createdAt) }} 创建</small>
        </div>
        <div class="row-date">
          {{ trip.request.startDate }}<small>至 {{ trip.request.endDate }}</small>
        </div>
        <strong class="amount">{{ money(trip.request.budgetCents) }}</strong
        ><span :class="['status-badge', trip.status.toLowerCase()]">{{
          statusNames[trip.status]
        }}</span
        ><el-icon><ArrowRight /></el-icon>
      </button>
    </div>
    <div class="pagination">
      <el-button :disabled="page === 0 || busy" @click="navigate(page - 1)">上一页</el-button
      ><span>第 {{ page + 1 }} 页</span
      ><el-button
        :disabled="(page + 1) * 50 >= total || page >= 1000 || busy"
        @click="navigate(page + 1)"
        >下一页</el-button
      >
    </div>
  </section>
  <div class="policy-strip">
    <strong>基础差标（未配置制度时）</strong><span>高铁二等座</span><span>酒店 ≤ ¥400 / 晚</span
    ><span>总费用不超申请预算</span><span>预订与报销不产生真实资金流转</span>
  </div>
</template>
