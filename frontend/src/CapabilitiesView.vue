<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElAlert, ElButton, ElInput, ElMessageBox, ElOption, ElSelect, ElTag } from 'element-plus'
import { api, user } from './api'
import type { Trip } from './types'
interface Skill {
  id: string
  name: string
  version: string
  purpose: string
  tools: string[]
  output: string
}
interface Setting {
  id: string
  enabled: boolean
  revision: number
}
interface Call {
  id: string
  capabilityId: string
  operation: string
  status: string
  errorCode: string | null
  startedAtMs: number
  elapsedMs: number | null
}
interface Overview {
  skills: Skill[]
  settings: Setting[]
  calls: Call[]
}
interface Citation {
  documentId: string
  title: string
  version: number
  paragraph: number
  quote: string
}
interface AuxiliaryResult {
  mode: string
  origin?: string
  destination?: string
  straightLineKilometers?: number
  city?: string
  date?: string
  condition?: string
  minCelsius?: number
  maxCelsius?: number
  notice?: string
  status?: string
  citations?: Citation[]
}
const overview = ref<Overview | null>(null),
  trips = ref<Trip[]>([]),
  tripId = ref(''),
  question = ref('酒店每晚限额是多少')
const loadedSkill = ref<{ manifest: Skill; instructions: string } | null>(null),
  results = ref<AuxiliaryResult | null>(null)
const probes = ref<Record<string, string>>({}),
  busy = ref(''),
  error = ref('')
let active = true,
  generation = 0
const isAdmin = computed(() => user.value?.role === 'ADMIN'),
  isEmployee = computed(() => user.value?.role === 'EMPLOYEE')
const selectedTrip = computed(() => trips.value.find((trip) => trip.id === tripId.value))
const setting = (id: string) => overview.value?.settings.find((item) => item.id === id)
const enabled = (id: string) => setting(id)?.enabled === true
async function refresh() {
  const current = ++generation
  busy.value = 'load'
  error.value = ''
  try {
    const [catalog, records] = await Promise.all([
      api<Overview>('/capabilities'),
      isEmployee.value ? api<Trip[]>('/trips') : Promise.resolve([]),
    ])
    if (!active || current !== generation) return
    overview.value = catalog
    trips.value = records
    if (!records.some((trip) => trip.id === tripId.value)) tripId.value = records[0]?.id ?? ''
    loadedSkill.value = null
    results.value = null
    probes.value = {}
  } catch (failure) {
    if (active && current === generation) error.value = (failure as Error).message
  } finally {
    if (active && current === generation) busy.value = ''
  }
}
async function updateCalls() {
  try {
    const result = await api<Overview>('/capabilities')
    if (active) overview.value = result
  } catch (failure) {
    if (active && !error.value) error.value = `调用记录刷新失败：${(failure as Error).message}`
  }
}
async function toggle(id: string, name: string) {
  const current = setting(id)
  if (!current || busy.value) return
  try {
    await ElMessageBox.confirm(
      `${current.enabled ? '禁用' : '启用'}「${name}」将影响本组织后续调用和进行中的任务。`,
      '确认能力配置',
      { confirmButtonText: '确认修改', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  if (!active) return
  busy.value = id
  error.value = ''
  try {
    await api(`/capabilities/${id}`, 'PUT', {
      enabled: !current.enabled,
      revision: current.revision,
    })
    if (active) await refresh()
  } catch (failure) {
    if (active) error.value = (failure as Error).message
  } finally {
    if (active) busy.value = ''
  }
}
async function inspect(id: string) {
  busy.value = id
  error.value = ''
  loadedSkill.value = null
  try {
    const result = await api<{ manifest: Skill; instructions: string }>(`/skills/${id}/context`)
    if (active) loadedSkill.value = result
  } catch (failure) {
    if (active) error.value = (failure as Error).message
  } finally {
    if (active) busy.value = ''
  }
}
async function probe(namespace: string) {
  busy.value = namespace
  error.value = ''
  try {
    const tool = await api<{ name: string }>(`/capabilities/mcp/${namespace}/probe`, 'POST', {})
    if (active) probes.value[namespace] = `连接成功 · ${namespace}.${tool.name}`
  } catch (failure) {
    if (active) {
      probes.value[namespace] = '连接失败'
      error.value = (failure as Error).message
    }
  } finally {
    if (active) {
      await updateCalls()
      if (active) busy.value = ''
    }
  }
}
async function call(skill: string, tool: string) {
  const trip = selectedTrip.value
  if (!trip || busy.value) return
  busy.value = tool
  error.value = ''
  results.value = null
  try {
    const result = await api<AuxiliaryResult>(`/trips/${trip.id}/skills/${skill}/call`, 'POST', {
      version: trip.version,
      tool,
      ...(tool === 'policy.search' ? { question: question.value } : {}),
    })
    if (active && tripId.value === trip.id) results.value = result
  } catch (failure) {
    if (active) error.value = (failure as Error).message
  } finally {
    if (active) {
      await updateCalls()
      if (active) busy.value = ''
    }
  }
}
onMounted(refresh)
onBeforeUnmount(() => {
  active = false
  generation++
})
</script>
<template>
  <div class="capabilities-page">
    <div class="page-heading">
      <div>
        <p class="eyebrow teal">CAPABILITIES</p>
        <h1>差旅能力与工具</h1>
        <p class="muted">
          {{
            isAdmin
              ? '管理本组织能力开关，查看连接与调用结果。'
              : '按出行任务加载能力，辅助结果保留清晰来源。'
          }}
        </p>
      </div>
      <el-button :loading="busy === 'load'" :disabled="!!busy && busy !== 'load'" @click="refresh"
        >刷新状态</el-button
      >
    </div>
    <el-alert
      v-if="error"
      :title="error"
      type="error"
      :closable="false"
      show-icon
      class="mb"
      role="alert"
    />
    <div v-if="!overview && busy" class="surface empty-state" role="status">正在读取能力清单…</div>
    <template v-if="overview">
      <section class="surface capability-section">
        <div class="section-title">
          <div>
            <h2>按任务加载的 Skill</h2>
            <p class="muted">仅查询和规划；候选保存、审批与财务审核仍需本人操作。</p>
          </div>
          <span class="demo-label">DEMO</span>
        </div>
        <ul class="skill-list">
          <li v-for="skill in overview.skills" :key="skill.id">
            <div class="skill-copy">
              <div class="skill-title">
                <h3>{{ skill.name }}</h3>
                <span class="muted">v{{ skill.version }}</span
                ><el-tag :type="enabled(`skill.${skill.id}`) ? 'success' : 'info'">{{
                  enabled(`skill.${skill.id}`) ? '已启用' : '已禁用'
                }}</el-tag>
              </div>
              <p>{{ skill.purpose }}</p>
              <small class="muted">权限：员工本人申请 · {{ skill.output }}</small>
            </div>
            <el-button
              v-if="isAdmin"
              :disabled="!!busy"
              @click="toggle(`skill.${skill.id}`, skill.name)"
              >{{ enabled(`skill.${skill.id}`) ? '禁用' : '启用' }} {{ skill.name }}</el-button
            ><el-button
              v-else-if="isEmployee"
              :disabled="!!busy || !enabled(`skill.${skill.id}`)"
              @click="inspect(skill.id)"
              >查看 {{ skill.name }}</el-button
            >
          </li>
        </ul>
        <div v-if="loadedSkill" class="loaded-skill" role="status">
          <h3>已加载：{{ loadedSkill.manifest.name }}</h3>
          <p class="instructions">{{ loadedSkill.instructions }}</p>
          <p class="muted">允许工具：{{ loadedSkill.manifest.tools.join('、') }}</p>
        </div>
      </section>
      <section class="surface capability-section">
        <h2>独立 MCP 服务</h2>
        <p class="muted">主动检测协议连接。天气为演示数据，制度只检索本次授权片段。</p>
        <div
          v-for="service in [
            { id: 'weather', name: '天气查询' },
            { id: 'policy', name: '制度检索' },
          ]"
          :key="service.id"
          class="service-row"
        >
          <div>
            <h3>{{ service.name }}</h3>
            <p class="muted" role="status">
              {{
                enabled(`mcp.${service.id}`) ? probes[service.id] || '尚未检测连接' : '本组织已停用'
              }}
            </p>
          </div>
          <div class="actions">
            <el-button
              :disabled="!!busy || !enabled(`mcp.${service.id}`) || !(isAdmin || isEmployee)"
              @click="probe(service.id)"
              >检测 {{ service.name }}</el-button
            ><el-button
              v-if="isAdmin"
              :disabled="!!busy"
              @click="toggle(`mcp.${service.id}`, service.name)"
              >{{ enabled(`mcp.${service.id}`) ? '停用' : '启用' }}服务</el-button
            >
          </div>
        </div>
      </section>
      <section v-if="isEmployee" class="surface capability-section">
        <h2>在我的差旅中使用</h2>
        <p class="muted">
          机票 / 高铁在申请详情的「生成行程方案」处选择。这里查询路线、天气与制度依据。
        </p>
        <div v-if="!trips.length" class="empty-state">
          还没有申请。<RouterLink to="/new">新建差旅申请</RouterLink>
        </div>
        <template v-else>
          <label for="capability-trip" class="field-label">选择本人申请（最近一页）</label
          ><el-select
            id="capability-trip"
            v-model="tripId"
            :disabled="!!busy"
            @change="results = null"
            aria-label="选择本人申请"
            ><el-option
              v-for="trip in trips"
              :key="trip.id"
              :value="trip.id"
              :label="`${trip.request.origin} → ${trip.request.destination} · ${trip.request.startDate} · ${trip.request.purpose}`"
          /></el-select>
          <div class="actions auxiliary-actions">
            <el-button :disabled="!!busy || !enabled('skill.map')" @click="call('map', 'map.route')"
              >查看示意路线</el-button
            ><el-button
              :disabled="!!busy || !enabled('skill.map') || !enabled('mcp.weather')"
              @click="call('map', 'weather.forecast')"
              >查询演示天气</el-button
            ><RouterLink v-if="selectedTrip" :to="`/trips/${selectedTrip.id}`"
              >打开申请与规划</RouterLink
            >
          </div>
          <label for="policy-question" class="field-label">制度问题</label
          ><el-input
            id="policy-question"
            v-model="question"
            :disabled="!!busy"
            maxlength="500"
            placeholder="例如：酒店每晚限额是多少"
          /><el-button
            class="query-button"
            :disabled="
              !!busy ||
              question.trim().length < 2 ||
              !enabled('skill.hotel') ||
              !enabled('mcp.policy')
            "
            @click="call('hotel', 'policy.search')"
            >检索制度依据</el-button
          >
          <p v-if="busy.includes('.')" role="status">正在执行只读查询…</p>
          <div v-if="results" class="tool-result" role="status">
            <span class="demo-label">{{ results.mode }} · 辅助结果</span>
            <h3 v-if="results.straightLineKilometers !== undefined">
              {{ results.origin }} → {{ results.destination }} · 直线约
              {{ results.straightLineKilometers }} 公里
            </h3>
            <h3 v-if="results.condition">
              {{ results.city }} · {{ results.date }} · {{ results.condition }}，{{
                results.minCelsius
              }}–{{ results.maxCelsius }}℃
            </h3>
            <p v-if="results.notice">{{ results.notice }}</p>
            <p v-if="results.status === 'NO_EVIDENCE'">
              未找到相关制度依据，请调整问题或联系管理员发布制度。
            </p>
            <blockquote
              v-for="citation in results.citations"
              :key="`${citation.documentId}:${citation.version}:${citation.paragraph}`"
            >
              <strong
                >{{ citation.title }} · v{{ citation.version }} · 第{{
                  citation.paragraph
                }}段</strong
              >
              <p>{{ citation.quote }}</p>
            </blockquote>
          </div>
        </template>
      </section>
      <section class="surface capability-section">
        <h2>{{ isAdmin ? '本组织' : '本人' }}最近调用</h2>
        <p class="muted">仅保留操作、状态与耗时，不记录查询原文或凭据。</p>
        <p v-if="!overview.calls.length" class="empty-state">尚无能力调用记录。</p>
        <ul v-else class="call-list">
          <li v-for="entry in overview.calls" :key="entry.id">
            <div>
              <strong>{{ entry.operation }}</strong
              ><small
                >{{ entry.capabilityId }} ·
                {{ new Date(entry.startedAtMs).toLocaleString('zh-CN') }}</small
              >
            </div>
            <div>
              <strong>{{
                entry.status === 'SUCCEEDED'
                  ? '已完成'
                  : entry.status === 'FAILED'
                    ? '失败'
                    : '执行中 / 待核对'
              }}</strong
              ><small>{{
                entry.errorCode || (entry.elapsedMs === null ? '尚无耗时' : `${entry.elapsedMs} ms`)
              }}</small>
            </div>
          </li>
        </ul>
      </section>
    </template>
  </div>
</template>
<style scoped>
.capability-section {
  padding: 24px;
  margin-bottom: 20px;
}
.section-title,
.skill-title,
.service-row,
.actions,
.call-list li {
  display: flex;
  align-items: center;
  gap: 12px;
}
.section-title,
.service-row,
.call-list li {
  justify-content: space-between;
}
.skill-title {
  flex-wrap: wrap;
}
h2 {
  margin: 0 0 10px;
  font-size: 20px;
}
h3 {
  margin: 0;
  font-size: 16px;
}
p {
  line-height: 1.65;
}
.skill-list,
.call-list {
  list-style: none;
  padding: 0;
  margin: 0;
}
.skill-list li {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
  padding: 20px 0;
  border-top: 1px solid var(--line);
}
.skill-copy {
  min-width: 0;
}
.skill-copy p {
  margin: 8px 0;
}
.service-row {
  padding: 18px 0;
  border-top: 1px solid var(--line);
}
.service-row p {
  margin: 7px 0 0;
}
.actions {
  flex-wrap: wrap;
}
.auxiliary-actions {
  margin: 16px 0;
}
.query-button {
  margin-top: 14px;
}
.loaded-skill,
.tool-result {
  background: #eef6f3;
  border-left: 3px solid var(--accent);
  padding: 18px;
  margin-top: 18px;
  overflow-wrap: anywhere;
}
.instructions {
  white-space: pre-line;
}
.demo-label {
  font-size: 12px;
  font-weight: 700;
  color: var(--accent);
}
.tool-result h3 {
  margin-top: 10px;
}
blockquote {
  margin: 16px 0 0;
  padding-left: 14px;
  border-left: 2px solid var(--line);
}
.call-list li {
  border-top: 1px solid var(--line);
  padding: 14px 0;
  gap: 20px;
}
.call-list small {
  display: block;
  color: var(--muted);
  margin-top: 6px;
  overflow-wrap: anywhere;
}
.capabilities-page :deep(.el-button),
.capabilities-page a {
  min-height: 44px;
}
.capabilities-page a {
  display: inline-flex;
  align-items: center;
}
.capabilities-page :deep(.el-select) {
  width: 100%;
}
.capabilities-page :deep(.el-select__wrapper) {
  min-height: 44px;
}
@media (max-width: 600px) {
  .capability-section {
    padding: 18px;
  }
  .skill-list li,
  .service-row {
    align-items: flex-start;
    flex-direction: column;
  }
  .actions {
    width: 100%;
  }
  .actions :deep(.el-button) {
    margin-left: 0;
  }
  .section-title {
    align-items: flex-start;
  }
  .call-list li {
    align-items: flex-start;
  }
  .call-list li > div {
    min-width: 0;
  }
  .page-heading {
    flex-wrap: wrap;
  }
}
</style>
