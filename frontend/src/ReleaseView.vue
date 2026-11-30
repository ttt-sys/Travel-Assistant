<script setup lang="ts">
import { ElAlert, ElButton, ElDialog } from 'element-plus'
import { onMounted, onBeforeUnmount, ref, computed } from 'vue'
import { api, user } from './api'

interface Assets {
  draftPrompt: string
  rankingPrompt: string
  skills: Record<string, string>
}
interface Snapshot {
  limits: {
    planning: { perUser: number; perOrganization: number }
    coordination: { perUser: number; perOrganization: number }
    analysis: { perUser: number; perOrganization: number }
    remoteExpense: { perUser: number; perOrganization: number }
    dailyBudgetCents: number
    pricedModel: string
    maxOutputTokens: number
  }
  assets: Assets
  tools: Record<string, boolean>
  policies: {
    documentId: string
    title: string
    version: number
    contentHash: string
    effectiveFrom: string
    effectiveTo: string
  }[]
}
interface Revision {
  revision: number
  contentHash: string
  reason: string
  createdAtMs: number
}
interface Binding {
  kind: string
  runId: string
  resourceId: string
  releaseRevision: number
  contentHash: string
  drifted: boolean
}
interface Overview {
  revision: number
  fingerprint: string
  drifted: boolean
  working: Snapshot
  history: Revision[]
  bindings: Binding[]
}
const state = ref<Overview | null>(null),
  draft = ref<Assets | null>(null),
  target = ref<Snapshot | null>(null)
const targetRevision = ref<number | null>(null),
  busy = ref(false),
  error = ref(''),
  notice = ref(''),
  reason = ref('')
const manifest = ref<Snapshot | null>(null),
  manifestOpen = ref(false)
const snapshot = computed(() => target.value ?? state.value?.working)
const names: Record<string, string> = { rail: '高铁', flight: '机票', hotel: '酒店', map: '地图' }
const limitNames = {
  planning: '规划',
  coordination: '协作',
  analysis: '分析',
  remoteExpense: '远程核对',
} as const
const removedPolicies = computed(() =>
  target.value
    ? (state.value?.working.policies.filter(
        (item) => !target.value?.policies.some((old) => old.documentId === item.documentId),
      ) ?? [])
    : [],
)
let active = true
const clone = <T,>(value: T): T => JSON.parse(JSON.stringify(value)) as T
async function read() {
  const result = await api<Overview>('/runtime/releases')
  if (!active) return
  state.value = result
  draft.value = clone(result.working.assets)
  target.value = null
  targetRevision.value = null
}
async function load() {
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    await read()
  } catch (e) {
    if (active) error.value = (e as Error).message
  } finally {
    if (active) busy.value = false
  }
}
async function choose(item: Revision) {
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const value = await api<Snapshot>(`/runtime/releases/${item.revision}`)
    if (!active) return
    target.value = value
    targetRevision.value = item.revision
    draft.value = clone(value.assets)
  } catch (e) {
    if (active) error.value = (e as Error).message
  } finally {
    if (active) busy.value = false
  }
}
function cancel() {
  target.value = null
  targetRevision.value = null
  if (state.value) draft.value = clone(state.value.working.assets)
}
async function save() {
  if (!state.value || !draft.value || !reason.value.trim()) {
    error.value = '请填写发布或回滚原因'
    return
  }
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const base = {
      expectedRevision: state.value.revision,
      fingerprint: state.value.fingerprint,
      reason: reason.value.trim(),
    }
    if (targetRevision.value !== null)
      await api('/runtime/releases/rollback', 'POST', {
        ...base,
        targetRevision: targetRevision.value,
      })
    else await api('/runtime/releases', 'POST', { ...base, assets: draft.value })
    if (!active) return
    notice.value = '发布成功。新执行使用新内容，历史任务与审批保持原记录。'
    reason.value = ''
    await read()
  } catch (e) {
    if (active) error.value = (e as Error).message
  } finally {
    if (active) busy.value = false
  }
}
async function showManifest(hash: string) {
  busy.value = true
  error.value = ''
  try {
    const value = await api<Snapshot>(`/runtime/manifests/${hash}`)
    if (active) {
      manifest.value = value
      manifestOpen.value = true
    }
  } catch (e) {
    if (active) error.value = (e as Error).message
  } finally {
    if (active) busy.value = false
  }
}
onMounted(() => {
  if (user.value?.role === 'ADMIN') void load()
})
onBeforeUnmount(() => {
  active = false
})
</script>
<template>
  <section class="release-page">
    <RouterLink to="/runtime">← 返回运行治理</RouterLink>
    <header>
      <div>
        <p class="eyebrow teal">统一发布包</p>
        <h1>把可运行的配置，留成可恢复的版本</h1>
        <p class="muted">提示词、Skill正文、制度版本、工具开关与运行限额共同保存。</p>
      </div>
      <el-button v-if="user?.role === 'ADMIN'" :disabled="busy" @click="load">刷新</el-button>
    </header>
    <el-alert
      v-if="user?.role !== 'ADMIN'"
      title="仅组织管理员可以管理发布包。"
      type="info"
      :closable="false"
    />
    <template v-else>
      <el-alert v-if="error" :title="error" type="error" :closable="false" role="alert" />
      <el-alert v-if="notice" :title="notice" type="success" :closable="false" role="status" />
      <p v-if="busy && !state" role="status">正在读取发布内容…</p>
      <template v-if="state && snapshot && draft">
        <p class="release-state">
          {{ state.revision ? `当前发布 r${state.revision}` : '尚未创建发布包' }} ·
          {{ state.drifted ? '存在未纳入发布包的配置' : '配置与当前发布一致' }}
        </p>
        <form @submit.prevent="save" class="panel release-editor">
          <h2>
            {{ targetRevision === null ? '核对本次发布内容' : `核对回滚目标 r${targetRevision}` }}
          </h2>
          <p class="muted">
            制度、工具和限额先在对应页面调整，再刷新此页打包。提示词仅供真实模型使用；演示模式仍运行确定性规则。正文不会赋予工具额外权限。
          </p>
          <nav class="release-links">
            <RouterLink to="/knowledge">制度管理</RouterLink
            ><RouterLink to="/capabilities">工具开关</RouterLink
            ><RouterLink to="/runtime">限额与预算</RouterLink>
          </nav>
          <dl class="release-limits">
            <template v-for="(label, key) in limitNames" :key="key"
              ><dt>{{ label }}上限（人/组织）</dt>
              <dd>
                {{ snapshot.limits[key].perUser }} / {{ snapshot.limits[key].perOrganization }}
              </dd></template
            >
            <dt>每日模型预算</dt>
            <dd>¥{{ (snapshot.limits.dailyBudgetCents / 100).toFixed(2) }}</dd>
            <dt>计价模型 / 输出上限</dt>
            <dd>
              {{ snapshot.limits.pricedModel || '尚未配置' }} /
              {{ snapshot.limits.maxOutputTokens }} Token
            </dd>
          </dl>
          <details>
            <summary>查看工具开关（{{ Object.keys(snapshot.tools).length }}项）</summary>
            <ul>
              <li v-for="(enabled, id) in snapshot.tools" :key="id">
                {{ id }}：{{ enabled ? '启用' : '停用' }}
              </li>
            </ul>
          </details>
          <details open>
            <summary>已发布制度（{{ snapshot.policies.length }}份）</summary>
            <p v-if="!snapshot.policies.length" class="muted">
              当前没有发布制度，沿用基础演示规则。
            </p>
            <ul>
              <li v-for="policy in snapshot.policies" :key="policy.documentId">
                {{ policy.title }} · v{{ policy.version }} · {{ policy.effectiveFrom }} 至
                {{ policy.effectiveTo }}
              </li>
            </ul>
          </details>
          <el-alert
            v-if="removedPolicies.length"
            :title="`回滚会撤回这些后来发布的制度：${removedPolicies.map((item) => item.title).join('、')}。文件与历史审批引用仍保留。`"
            type="warning"
            :closable="false"
          />
          <details>
            <summary>需求提取提示词</summary>
            <p class="muted">保留 ${today} 和 ${draft} 占位符；不填写密钥或个人数据。</p>
            <textarea
              v-model="draft.draftPrompt"
              aria-label="需求提取提示词"
              rows="9"
              maxlength="8000"
              :disabled="busy || targetRevision !== null"
              required
            />
          </details>
          <details>
            <summary>行程推荐提示词</summary>
            <textarea
              v-model="draft.rankingPrompt"
              aria-label="行程推荐提示词"
              rows="7"
              maxlength="8000"
              :disabled="busy || targetRevision !== null"
              required
            />
          </details>
          <details v-for="(name, id) in names" :key="id">
            <summary>{{ name }} Skill 正文</summary>
            <textarea
              v-model="draft.skills[id]"
              :aria-label="`${name} Skill 正文`"
              rows="8"
              maxlength="8192"
              :disabled="busy || targetRevision !== null"
              required
            />
          </details>
          <details>
            <summary>查看完整配置快照</summary>
            <pre class="release-manifest" tabindex="0">{{
              JSON.stringify({ ...snapshot, assets: draft }, null, 2)
            }}</pre>
          </details>
          <label class="release-reason"
            >变更原因<input
              v-model="reason"
              aria-label="发布原因"
              maxlength="180"
              required
              :disabled="busy"
              placeholder="说明本次发布或回滚的原因"
          /></label>
          <div class="release-actions">
            <el-button type="primary" native-type="submit" :loading="busy">{{
              targetRevision === null ? '确认发布新包' : `确认回滚至 r${targetRevision}`
            }}</el-button
            ><el-button v-if="targetRevision !== null" :disabled="busy" @click="cancel"
              >取消回滚</el-button
            >
          </div>
        </form>
        <section class="panel release-history">
          <h2>发布历史 · 最近30次</h2>
          <p v-if="!state.history.length" class="muted">
            发布后会保留完整内容和哈希，后续可以选择旧版本恢复。
          </p>
          <article v-for="item in state.history" :key="item.revision">
            <div>
              <strong>r{{ item.revision }}</strong> ·
              {{ new Date(item.createdAtMs).toLocaleString() }}
              <p>{{ item.reason }}</p>
              <code>{{ item.contentHash }}</code>
            </div>
            <el-button :disabled="busy" @click="choose(item)">查看并回滚</el-button>
          </article>
        </section>
        <section class="panel release-history">
          <h2>执行绑定 · 最近50次</h2>
          <p class="muted">
            每次任务准入或模型调用保存配置来源。后续执行仍复查工具权限与制度；历史快照不跟随回滚变化。
          </p>
          <p v-if="!state.bindings.length">暂无执行绑定。</p>
          <article v-for="(item, index) in state.bindings" :key="`${item.runId}-${index}`">
            <div>
              <strong
                >{{ item.kind }} ·
                {{ item.releaseRevision ? `r${item.releaseRevision}` : '未发布基线'
                }}{{ item.drifted ? ' · 含未发布配置' : '' }}</strong
              >
              <p>
                执行编号 <code>{{ item.runId }}</code>
              </p>
            </div>
            <el-button :disabled="busy" @click="showManifest(item.contentHash)"
              >查看实际快照</el-button
            >
          </article>
        </section>
      </template>
    </template>
    <el-dialog v-model="manifestOpen" title="执行时配置快照" width="min(900px,94vw)"
      ><p>仅包含配置内容，不含业务请求正文或模型凭据。</p>
      <pre class="release-manifest" tabindex="0">{{ JSON.stringify(manifest, null, 2) }}</pre>
    </el-dialog>
  </section>
</template>
<style scoped>
.release-page > a,
.release-links > a {
  display: inline-flex;
  align-items: center;
  min-height: 44px;
}
.release-page {
  max-width: 1060px;
  margin: auto;
}
.release-page header {
  display: flex;
  justify-content: space-between;
  align-items: start;
  gap: 20px;
  margin: 24px 0;
}
.release-page h1 {
  font-size: 25px;
  margin: 8px 0;
}
.release-page h2 {
  font-size: 19px;
}
.release-page :deep(.el-alert) {
  margin: 16px 0;
}
.release-state {
  padding: 16px;
  background: #e8f1ed;
  border-radius: 8px;
  color: #28594b;
}
.release-editor,
.release-history {
  padding: 24px;
  margin: 20px 0;
  border: 1px solid var(--line);
  background: white;
  border-radius: 8px;
}
.release-links,
.release-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
  margin: 18px 0;
}
.release-limits {
  display: grid;
  grid-template-columns: minmax(170px, 1fr) 1fr;
  gap: 10px;
  font-size: 14px;
}
.release-limits dt {
  color: var(--muted);
}
.release-limits dd {
  margin: 0;
  overflow-wrap: anywhere;
}
details {
  border-top: 1px solid var(--line);
  padding: 16px 0;
}
summary {
  cursor: pointer;
  min-height: 28px;
  font-weight: 600;
}
li {
  line-height: 1.9;
  overflow-wrap: anywhere;
}
textarea,
input {
  box-sizing: border-box;
  width: 100%;
  padding: 12px;
  border: 1px solid #bfcec7;
  border-radius: 6px;
  font: inherit;
  color: var(--ink);
}
textarea {
  margin-top: 12px;
  font-size: 13px;
  line-height: 1.7;
  resize: vertical;
}
.release-reason {
  display: grid;
  gap: 10px;
  margin-top: 20px;
}
input:focus-visible,
textarea:focus-visible,
summary:focus-visible {
  outline: 2px solid #23735b;
  outline-offset: 2px;
}
.release-history article {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 20px;
  padding: 18px 0;
  border-bottom: 1px solid var(--line);
}
.release-history article > div {
  min-width: 0;
}
.release-history code {
  font-size: 12px;
  overflow-wrap: anywhere;
}
.release-manifest {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  max-height: 60vh;
  overflow: auto;
  background: #f1f5f3;
  padding: 16px;
  font-size: 12px;
}
.release-page :deep(.el-button) {
  min-height: 40px;
}
@media (max-width: 640px) {
  .release-editor,
  .release-history {
    padding: 16px;
  }
  .release-page h1 {
    font-size: 22px;
  }
  .release-history article {
    align-items: start;
    flex-direction: column;
  }
  .release-limits {
    grid-template-columns: 1fr 1fr;
    font-size: 12px;
  }
  .release-page :deep(.el-button),
  summary {
    min-height: 44px;
  }
  textarea {
    font-size: 14px;
  }
}
</style>
