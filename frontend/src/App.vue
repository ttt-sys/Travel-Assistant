<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElAlert, ElButton, ElIcon, ElInput, ElMessage, ElOption, ElSelect } from 'element-plus'
import {
  Position,
  Tickets,
  SwitchButton,
  Right,
  CircleCheck,
  ChatDotRound,
  Reading,
  Grid,
  List,
  Setting,
} from '@element-plus/icons-vue'
import { api, login, logout, user } from './api'
import { roleNames, type Actor } from './types'

const router = useRouter()
const username = ref('employee')
const organizationCode = ref('demo')
const password = ref('Travel@2026')
const busy = ref(false)
const checking = ref(true)
const error = ref('')
const aiMode = ref('DEMO')
const roles = [
  { id: 'employee', label: '出行员工', text: '申请、规划与报销' },
  { id: 'manager', label: '审批经理', text: '审核行程与预算' },
  { id: 'finance', label: '财务审核', text: '核对费用与票据' },
  { id: 'admin', label: '组织管理员', text: '查看部门与成员' },
]
function demoUsername(id: string) {
  return organizationCode.value === 'partner' ? id + '_b' : id
}
function changeOrganization() {
  username.value = demoUsername('employee')
  error.value = ''
}
async function loadConfig() {
  const config = await api<{ aiMode: string }>('/config')
  aiMode.value = config.aiMode
}
async function signIn() {
  busy.value = true
  error.value = ''
  try {
    await login(username.value, password.value, organizationCode.value)
    await loadConfig()
    await router.push('/')
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function signOut() {
  try {
    await logout()
    await router.push('/')
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}
onMounted(async () => {
  try {
    if (sessionStorage.getItem('travel-token')) {
      user.value = await api<Actor>('/auth/me')
      await loadConfig()
    }
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    checking.value = false
  }
})
</script>

<template>
  <div v-if="checking" class="loading-screen" role="status">正在恢复工作台…</div>
  <div v-else-if="!user" class="login-layout">
    <section class="login-story">
      <div class="brand wordmark">
        <el-icon :size="25" aria-hidden="true"><Position /></el-icon
        ><span>行知差旅<small>Travel Copilot</small></span>
      </div>
      <div class="story-main">
        <h1>从出发的想法，<br />到费用的归档。</h1>
        <p>在一个工作台里，完成行程规划、<br />预算审批、模拟预订与报销审核。</p>
        <p class="story-caption">让每一次出行，有据可循</p>
        <div class="route-illustration">
          <span>申请出行</span><i></i><span>规划行程</span><i></i><span>完成归档</span>
        </div>
      </div>
      <p class="story-foot">Java + Vue / 本地演示项目</p>
    </section>
    <main class="login-main">
      <div class="login-box">
        <h2>进入差旅工作台</h2>
        <p class="muted">选择演示身份，体验完整业务流程。</p>
        <label class="field-label" for="organization">所属组织</label>
        <el-select
          id="organization"
          v-model="organizationCode"
          size="large"
          @change="changeOrganization"
          aria-label="所属组织"
        >
          <el-option label="行知科技（演示组织）" value="demo" />
          <el-option label="远川科技（隔离演示）" value="partner" />
        </el-select>
        <div class="role-picker organization-roles">
          <button
            v-for="role in roles"
            :key="role.id"
            type="button"
            :class="{ selected: username === demoUsername(role.id) }"
            @click="username = demoUsername(role.id)"
            :aria-pressed="username === demoUsername(role.id)"
          >
            <strong>{{ role.label }}</strong
            ><small>{{ role.text }}</small>
          </button>
        </div>
        <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon class="mb" />
        <form @submit.prevent="signIn">
          <label class="field-label" for="username">登录账号</label
          ><el-input id="username" v-model="username" autocomplete="username" size="large" />
          <label class="field-label" for="password">密码</label
          ><el-input
            id="password"
            v-model="password"
            type="password"
            show-password
            autocomplete="current-password"
            size="large"
          />
          <el-button
            native-type="submit"
            type="primary"
            size="large"
            :loading="busy"
            class="login-submit"
            >进入工作台<el-icon><Right /></el-icon
          ></el-button>
        </form>
        <p class="login-note">
          演示密码 <code>Travel@2026</code><br />预订仅生成模拟订单，不出票、不扣款。
        </p>
      </div>
    </main>
  </div>
  <div v-else class="app-shell">
    <aside class="sidebar" aria-label="主导航">
      <RouterLink to="/" class="brand wordmark"
        ><el-icon :size="24" aria-hidden="true"><Position /></el-icon
        ><span>行知差旅<small>Travel Copilot</small></span></RouterLink
      >
      <div class="nav-label">工作空间</div>
      <RouterLink to="/" class="nav-item"
        ><el-icon aria-hidden="true"><Tickets /></el-icon
        >{{
          user.role === 'ADMIN'
            ? '组织管理'
            : user.role === 'EMPLOYEE'
              ? '我的差旅'
              : user.role === 'MANAGER'
                ? '审批中心'
                : '报销审核'
        }}</RouterLink
      >
      <RouterLink v-if="user.role === 'EMPLOYEE'" to="/assistant" class="nav-item assistant-nav"
        ><el-icon aria-hidden="true"><ChatDotRound /></el-icon>对话式差旅助手</RouterLink
      >
      <RouterLink to="/knowledge" class="nav-item assistant-nav"
        ><el-icon aria-hidden="true"><Reading /></el-icon>差旅政策知识库</RouterLink
      >
      <RouterLink
        v-if="['EMPLOYEE', 'ADMIN'].includes(user.role)"
        to="/capabilities"
        class="nav-item assistant-nav"
        ><el-icon aria-hidden="true"><Grid /></el-icon>差旅能力与工具</RouterLink
      >
      <RouterLink v-if="user.role !== 'ADMIN'" to="/tasks" class="nav-item assistant-nav"
        ><el-icon aria-hidden="true"><List /></el-icon>任务中心</RouterLink
      >
      <RouterLink v-if="user.role === 'ADMIN'" to="/runtime" class="nav-item assistant-nav"
        ><el-icon aria-hidden="true"><Setting /></el-icon>运行治理</RouterLink
      >
      <div class="sidebar-guide">
        <el-icon><CircleCheck /></el-icon><strong>流程始终可追溯</strong>
        <p>行程、审批、预订与费用<br />共同保存在一张差旅单中。</p>
      </div>
      <div class="sidebar-bottom">
        <span class="avatar">{{ user.name.slice(-2) }}</span>
        <div>
          <strong>{{ user.name }}</strong
          ><small>{{ roleNames[user.role] }}</small>
        </div>
        <el-button text circle @click="signOut" aria-label="退出登录"
          ><el-icon><SwitchButton /></el-icon
        ></el-button>
      </div>
    </aside>
    <section class="workspace">
      <header class="topbar">
        <div class="organization-context">
          <strong>{{ user.organizationName }}</strong>
          <small>{{ user.departmentName }} / {{ roleNames[user.role] }}</small>
        </div>
        <div class="environment">
          <el-icon aria-hidden="true"><CircleCheck /></el-icon
          >{{ aiMode === 'LIVE' ? '真实模型模式' : '演示规划模式'
          }}<span class="divider">|</span>模拟供应商
        </div>
      </header>
      <nav class="mobile-workspace-nav" aria-label="工作空间">
        <RouterLink to="/">工作台</RouterLink
        ><RouterLink v-if="user.role === 'EMPLOYEE'" to="/assistant">差旅助手</RouterLink
        ><RouterLink to="/knowledge">政策知识库</RouterLink>
        <RouterLink v-if="['EMPLOYEE', 'ADMIN'].includes(user.role)" to="/capabilities"
          >能力与工具</RouterLink
        >
        <RouterLink v-if="user.role !== 'ADMIN'" to="/tasks">任务中心</RouterLink>
        <RouterLink v-if="user.role === 'ADMIN'" to="/runtime">运行治理</RouterLink>
      </nav>
      <main class="main-content"><RouterView :key="`${user.id}-${$route.path}`" /></main>
    </section>
  </div>
</template>

<style scoped>
.sidebar .nav-item {
  color: var(--ink);
  background: transparent;
}
.sidebar .nav-item:hover {
  background: var(--color-paper-3);
}
.sidebar .nav-item.router-link-active:not([href='#/']),
.sidebar .nav-item.router-link-exact-active {
  background: var(--color-selection);
  color: var(--accent);
  font-weight: 600;
}
.assistant-nav {
  margin-top: var(--space-xs);
}
.mobile-workspace-nav {
  display: none;
}
@media (max-width: 960px) {
  .mobile-workspace-nav {
    display: flex;
    flex-wrap: wrap;
    gap: var(--space-2xs);
    padding: var(--space-xs) var(--space-md);
    background: var(--color-paper);
    border-bottom: 1px solid var(--line);
  }
  .mobile-workspace-nav a {
    display: inline-flex;
    align-items: center;
    min-height: 44px;
    padding: 0 var(--space-sm);
    color: var(--muted);
    font-size: var(--text-sm);
    border-radius: var(--radius-control);
    white-space: nowrap;
  }
  .mobile-workspace-nav a.router-link-active:not([href='#/']),
  .mobile-workspace-nav a.router-link-exact-active {
    color: var(--accent);
    background: var(--color-selection);
  }
}
</style>
