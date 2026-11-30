<script setup lang="ts">
import { ElAlert, ElButton } from 'element-plus'
import { onMounted, onBeforeUnmount, ref } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import { api } from './api'
import { roleNames, type Role } from './types'
interface Organization {
  code: string
  name: string
  departments: { id: string; name: string }[]
  members: { id: string; username: string; name: string; role: Role; departmentName: string }[]
  total: number
  page: number
}
const organization = ref<Organization | null>(null)
const busy = ref(false)
const error = ref('')
const page = ref(0)
let active = true
const scopeNames: Record<Role, string> = {
  EMPLOYEE: '本人差旅申请',
  MANAGER: '本部门申请与审批',
  FINANCE: '本组织费用与审核',
  ADMIN: '本组织部门与成员（只读）',
}
async function load(nextPage = page.value) {
  busy.value = true
  error.value = ''
  try {
    const result = await api<Organization>(`/organization?page=${nextPage}`)
    if (active) {
      organization.value = result
      page.value = nextPage
    }
  } catch (e) {
    if (active) error.value = (e as Error).message
  } finally {
    if (active) busy.value = false
  }
}
onMounted(() => load())
onBeforeUnmount(() => {
  active = false
})
</script>
<template>
  <div class="page-heading">
    <div>
      <p class="eyebrow teal">ORGANIZATION</p>
      <h1>组织与访问范围</h1>
      <p class="muted">查看当前组织的部门、成员与角色权限。</p>
    </div>
    <el-button :icon="Refresh" :loading="busy" @click="load()">刷新成员</el-button>
  </div>
  <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" class="mb" />
  <div v-if="busy && !organization" class="empty-state" role="status">正在读取组织信息…</div>
  <template v-if="organization">
    <section class="surface organization-summary">
      <p class="eyebrow teal">当前组织 · {{ organization.code }}</p>
      <h2>{{ organization.name }}</h2>
      <p class="muted">
        部门：{{ organization.departments.map((item) => item.name).join('、') || '暂无部门' }}
      </p>
      <el-alert
        title="本阶段提供只读组织目录。管理员不具备差旅审批或报销审核权限。"
        type="info"
        :closable="false"
        show-icon
      />
    </section>
    <section class="surface organization-directory" :aria-busy="busy">
      <div class="organization-title">
        <h2>成员与角色</h2>
        <span class="muted">共 {{ organization.total }} 位成员</span>
      </div>
      <div v-if="!organization.members.length" class="empty-state">当前页暂无成员。</div>
      <ul v-else class="member-list">
        <li v-for="member in organization.members" :key="member.id">
          <div>
            <strong>{{ member.name }}</strong
            ><small>{{ member.username }} · {{ member.departmentName }}</small>
          </div>
          <div class="member-role">
            <strong>{{ roleNames[member.role] }}</strong
            ><small>{{ scopeNames[member.role] }}</small>
          </div>
        </li>
      </ul>
      <div class="pagination">
        <el-button :disabled="page === 0 || busy" @click="load(page - 1)">上一页</el-button>
        <span>第 {{ page + 1 }} 页</span>
        <el-button :disabled="(page + 1) * 50 >= organization.total || busy" @click="load(page + 1)"
          >下一页</el-button
        >
      </div>
    </section>
  </template>
</template>
<style scoped>
.organization-summary {
  padding: 24px;
  margin-bottom: 24px;
}
.organization-summary h2 {
  margin: 6px 0 12px;
}
.organization-title {
  padding: 24px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
}
.organization-title h2 {
  margin: 0;
  font-size: 18px;
}
.member-list {
  list-style: none;
  padding: 0;
  margin: 0;
}
.member-list li {
  display: flex;
  justify-content: space-between;
  gap: 20px;
  padding: 18px 24px;
  border-top: 1px solid var(--line);
}
.member-list small {
  display: block;
  margin-top: 6px;
  color: var(--muted);
  line-height: 1.6;
}
.member-role {
  text-align: right;
}
@media (max-width: 600px) {
  .organization-summary,
  .organization-title {
    padding: 18px;
  }
  .member-list li {
    padding: 18px;
    flex-direction: column;
    gap: 10px;
  }
  .member-role {
    text-align: left;
  }
}
</style>
