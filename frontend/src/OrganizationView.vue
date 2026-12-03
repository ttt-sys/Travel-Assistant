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
      <h1>组织与访问范围</h1>
      <p class="muted">查看当前组织的部门、成员与角色权限。</p>
    </div>
    <el-button :icon="Refresh" :loading="busy" @click="load()">刷新成员</el-button>
  </div>
  <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" class="mb" />
  <div v-if="busy && !organization" class="empty-state" role="status">正在读取组织信息…</div>
  <div v-if="organization" class="organization-layout">
    <section class="organization-summary" aria-label="当前组织">
      <h2>{{ organization.name }}</h2>
      <dl class="organization-code">
        <dt>组织标识</dt>
        <dd>
          <code>{{ organization.code }}</code>
        </dd>
      </dl>
      <div class="department-summary">
        <h3>部门目录</h3>
        <ul v-if="organization.departments.length">
          <li v-for="department in organization.departments" :key="department.id">
            {{ department.name }}
          </li>
        </ul>
        <p v-else class="muted">暂无部门</p>
      </div>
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
      <div v-else class="member-table">
        <div class="member-columns" aria-hidden="true">
          <span>成员 / 账号</span><span>所属部门</span><span>角色与访问范围</span>
        </div>
        <ul class="member-list">
          <li v-for="member in organization.members" :key="member.id">
            <div class="member-identity">
              <span class="member-avatar" aria-hidden="true">{{ member.name.slice(-2) }}</span>
              <div>
                <strong>{{ member.name }}</strong
                ><small>{{ member.username }}</small>
              </div>
            </div>
            <span class="member-department">{{ member.departmentName }}</span>
            <div class="member-role">
              <strong>{{ roleNames[member.role] }}</strong
              ><small>{{ scopeNames[member.role] }}</small>
            </div>
          </li>
        </ul>
      </div>
      <div class="pagination">
        <el-button :disabled="page === 0 || busy" @click="load(page - 1)">上一页</el-button>
        <span>第 {{ page + 1 }} 页</span>
        <el-button :disabled="(page + 1) * 50 >= organization.total || busy" @click="load(page + 1)"
          >下一页</el-button
        >
      </div>
    </section>
  </div>
</template>
<style scoped>
.organization-layout {
  display: grid;
  grid-template-columns: 260px minmax(0, 1fr);
  gap: var(--space-xl);
  align-items: start;
}
.organization-summary {
  padding-top: var(--space-lg);
  min-width: 0;
}
.organization-summary h2 {
  font-size: var(--text-lg);
  line-height: 1.6;
  margin: 0 0 var(--space-md);
  overflow-wrap: break-word;
  min-width: 0;
}
.organization-code {
  display: flex;
  align-items: center;
  gap: var(--space-xs);
  font-size: var(--text-sm);
  color: var(--muted);
  margin: 0;
}
.organization-code dd {
  margin: 0;
}
.department-summary {
  border-top: 1px solid var(--line);
  margin-top: var(--space-lg);
  padding-top: var(--space-lg);
}
.department-summary h3 {
  font-size: var(--text-sm);
  margin-bottom: var(--space-md);
}
.department-summary ul {
  list-style: none;
  padding: 0;
  margin: 0 0 var(--space-lg);
}
.department-summary li {
  padding: var(--space-sm) 0;
  font-size: var(--text-sm);
}
.organization-summary :deep(.el-alert) {
  align-items: flex-start;
  background: transparent;
  padding: var(--space-md) 0;
  border-top: 1px solid var(--line);
  border-radius: 0;
}
.organization-summary :deep(.el-alert__title) {
  color: var(--muted);
  line-height: 1.8;
}
.organization-title {
  padding: var(--space-lg);
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: var(--space-sm);
}
.organization-title h2 {
  margin: 0;
  font-size: var(--text-lg);
}
.member-columns,
.member-list li {
  display: grid;
  grid-template-columns: minmax(0, 1.1fr) minmax(0, 0.7fr) minmax(0, 1.2fr);
  align-items: center;
  gap: var(--space-md);
  padding: var(--space-md) var(--space-lg);
}
.member-columns {
  background: var(--color-paper-2);
  color: var(--muted);
  font-size: var(--text-xs);
  border-top: 1px solid var(--line);
}
.member-list {
  list-style: none;
  padding: 0;
  margin: 0;
}
.member-list li {
  min-height: 92px;
  border-top: 1px solid var(--line);
  font-size: var(--text-sm);
}
.member-list small {
  display: block;
  margin-top: var(--space-2xs);
  color: var(--muted);
  line-height: 1.6;
  overflow-wrap: anywhere;
}
.member-identity {
  display: flex;
  align-items: center;
  gap: var(--space-sm);
  min-width: 0;
}
.member-avatar {
  display: grid;
  place-items: center;
  width: 36px;
  height: 36px;
  flex-shrink: 0;
  border-radius: 50%;
  background: var(--color-paper-3);
  color: var(--muted);
  font-size: var(--text-xs);
}
.member-identity strong,
.member-department,
.member-role {
  overflow-wrap: anywhere;
}
.member-department {
  color: var(--muted);
}
.member-role strong {
  font-weight: 500;
}
.pagination {
  border-top: 1px solid var(--line);
}
@media (max-width: 1200px) {
  .organization-layout {
    grid-template-columns: minmax(0, 1fr);
    gap: var(--space-lg);
  }
  .organization-summary {
    display: grid;
    grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
    column-gap: var(--space-lg);
    padding-top: 0;
  }
  .organization-code {
    grid-column: 1;
  }
  .department-summary {
    grid-column: 2;
    grid-row: 1 / 3;
    border: 0;
    padding: 0;
    margin: 0;
  }
  .organization-summary :deep(.el-alert) {
    grid-column: 1 / -1;
  }
}
@media (max-width: 600px) {
  .organization-summary {
    display: block;
  }
  .department-summary {
    margin-top: var(--space-lg);
  }
  .member-columns {
    display: none;
  }
  .member-list li {
    grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
    padding: var(--space-md);
  }
  .member-department {
    grid-column: 1;
    padding-left: 48px;
    font-size: var(--text-xs);
  }
  .member-role {
    grid-column: 2;
    grid-row: 1 / 3;
  }
  .organization-title {
    padding: var(--space-md);
  }
  .member-avatar {
    width: 32px;
    height: 32px;
  }
}
</style>
