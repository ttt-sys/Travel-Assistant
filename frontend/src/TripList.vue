<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { Plus, Search, ArrowRight, Refresh, Suitcase } from '@element-plus/icons-vue'
import { api, user } from './api'
import { money, statusNames, dateTime, type Trip } from './types'
const router = useRouter()
const rows = ref<Trip[]>([])
const busy = ref(false)
const error = ref('')
const search = ref('')
const filter = ref('ALL')
const page = ref(0)
const pending = computed(() =>
  user.value?.role === 'MANAGER'
    ? ['SUBMITTED']
    : user.value?.role === 'FINANCE'
      ? ['EXPENSE_SUBMITTED']
      : ['DRAFT', 'REJECTED', 'APPROVED', 'BOOKING_UNKNOWN', 'BOOKED', 'EXPENSE_REJECTED'],
)
const filtered = computed(() =>
  rows.value.filter(
    (t) =>
      (filter.value === 'ALL' ||
        (filter.value === 'PENDING'
          ? pending.value.includes(t.status)
          : t.status === 'COMPLETED')) &&
      `${t.request.origin}${t.request.destination}${t.request.purpose}${t.ownerName}`.includes(
        search.value,
      ),
  ),
)
const pendingCount = computed(
  () => rows.value.filter((t) => pending.value.includes(t.status)).length,
)
async function load() {
  busy.value = true
  error.value = ''
  try {
    rows.value = await api<Trip[]>(`/trips?page=${page.value}`)
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function changePage(delta: number) {
  page.value += delta
  await load()
}
onMounted(load)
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
      >本页申请 <strong>{{ rows.length }}</strong></span
    ><span
      >需要你处理 <strong class="teal">{{ pendingCount }}</strong></span
    ><span
      >已完成 <strong>{{ rows.filter((t) => t.status === 'COMPLETED').length }}</strong></span
    ><small>每页最多 50 条</small>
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
          @click="filter = item.key"
        >
          {{ item.label }}
        </button>
      </div>
      <div class="search-group">
        <el-input
          v-model="search"
          placeholder="搜索城市、事由或申请人"
          :prefix-icon="Search"
          clearable
          aria-label="搜索本页申请"
        /><el-button :icon="Refresh" aria-label="刷新申请" :loading="busy" @click="load" />
      </div>
    </div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon class="inset" />
    <div v-if="busy" class="empty-state" role="status">正在读取差旅申请…</div>
    <div v-else-if="!filtered.length" class="empty-state">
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
    <div v-else class="trip-list">
      <div class="table-heading">
        <span>行程 / 出行事由</span><span>出行日期</span><span>申请预算</span><span>处理状态</span
        ><span></span>
      </div>
      <button
        v-for="trip in filtered"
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
      <el-button :disabled="page === 0 || busy" @click="changePage(-1)">上一页</el-button
      ><span>第 {{ page + 1 }} 页</span
      ><el-button :disabled="rows.length < 50 || busy" @click="changePage(1)">下一页</el-button>
    </div>
  </section>
  <div class="policy-strip">
    <strong>基础差标（未配置制度时）</strong><span>高铁二等座</span><span>酒店 ≤ ¥400 / 晚</span
    ><span>总费用不超申请预算</span><span>预订与报销不产生真实资金流转</span>
  </div>
</template>
