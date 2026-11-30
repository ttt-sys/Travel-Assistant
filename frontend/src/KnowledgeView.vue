<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElAlert, ElButton, ElInput, ElMessageBox, ElTabPane, ElTabs } from 'element-plus'
import { api, user } from './api'
import { money } from './types'
import {
  answerNames,
  downloadPolicy,
  today,
  type PolicyDocument,
  type PolicyDetail,
  type PolicyAnswer,
} from './knowledge'
import PolicyEditor from './PolicyEditor.vue'
const admin = computed(() => user.value?.role === 'ADMIN')
const tab = ref('ask')
const question = ref('')
const asOf = ref(today())
const answer = ref<PolicyAnswer | null>(null)
const documents = ref<PolicyDocument[]>([])
const detail = ref<PolicyDetail | null>(null)
const editing = ref(false)
const departments = ref<{ id: string; name: string }[]>([])
const loading = ref(true)
const busy = ref(false)
const error = ref('')
const notice = ref('')
let active = true
let selection = 0
onBeforeUnmount(() => {
  active = false
  selection++
})
async function load() {
  loading.value = true
  error.value = ''
  try {
    const list = await api<PolicyDocument[]>('/knowledge/documents')
    if (active) documents.value = list
    if (admin.value) {
      const org = await api<{ departments: { id: string; name: string }[] }>('/organization')
      if (active) departments.value = org.departments
    }
  } catch (e) {
    if (active) error.value = (e as Error).message
  } finally {
    if (active) loading.value = false
  }
}
async function openDocument(id: string) {
  const request = ++selection
  error.value = ''
  editing.value = false
  try {
    const result = await api<PolicyDetail>(`/knowledge/documents/${id}`)
    if (active && request === selection) detail.value = result
  } catch (e) {
    if (active && request === selection) error.value = (e as Error).message
  }
}
async function ask() {
  if (busy.value || !question.value.trim()) return
  busy.value = true
  error.value = ''
  answer.value = null
  try {
    const result = await api<PolicyAnswer>('/knowledge/questions', 'POST', {
      question: question.value.trim(),
      asOf: asOf.value,
    })
    if (active) {
      answer.value = result
      window.sessionStorage.setItem(`policy-answer-${user.value?.id}`, result.id)
    }
  } catch (e) {
    if (active) error.value = (e as Error).message
  } finally {
    if (active) busy.value = false
  }
}
async function saved(result: PolicyDetail) {
  detail.value = result
  editing.value = false
  notice.value = `版本 v${result.document.latestVersion} 索引已就绪，请核对后发布。`
  await load()
}
async function changePublication(version?: number) {
  if (!detail.value || busy.value) return
  try {
    await ElMessageBox.confirm(
      version
        ? `发布 v${version} 后，当前制度引用和硬规则会同步切换。`
        : '撤回后，新问答与未提交申请不再使用本制度。已提交申请保留原依据。',
      version ? '确认发布制度' : '确认撤回制度',
      { type: 'warning', confirmButtonText: '确认', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  busy.value = true
  error.value = ''
  try {
    const doc = detail.value.document
    await api(
      `/knowledge/documents/${doc.id}/${version ? 'publish' : 'withdraw'}`,
      'POST',
      version ? { revision: doc.revision, version } : { version: doc.revision },
    )
    if (active) {
      notice.value = version ? `v${version} 已发布，检索和规则同步生效。` : '制度已撤回。'
      await openDocument(doc.id)
      await load()
    }
  } catch (e) {
    if (active) error.value = (e as Error).message
  } finally {
    if (active) busy.value = false
  }
}
async function download(id: string, version: number, fileName?: string) {
  try {
    await downloadPolicy(id, version, fileName)
  } catch (e) {
    if (active) error.value = (e as Error).message
  }
}
function newDocument() {
  selection++
  detail.value = null
  editing.value = true
  notice.value = ''
}
onMounted(async () => {
  await load()
  const previous = sessionStorage.getItem(`policy-answer-${user.value?.id}`)
  if (previous)
    try {
      const result = await api<PolicyAnswer>(`/knowledge/questions/${previous}`)
      if (active && !question.value && !busy.value && !answer.value) {
        answer.value = result
        question.value = result.question
        asOf.value = result.asOf
      }
    } catch (e) {
      if (active) error.value = `历史问答读取失败，可重新提问：${(e as Error).message}`
    }
})
</script>
<template>
  <div class="knowledge-workspace">
    <div class="page-heading">
      <div>
        <p class="eyebrow teal">POLICY / KNOWLEDGE</p>
        <h1>差旅政策知识库</h1>
        <p class="muted">先找到依据，再做出行决定。每条回答都能回到制度原文。</p>
      </div>
      <el-button :loading="loading" @click="load">刷新制度</el-button>
    </div>
    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" class="mb" />
    <el-alert
      v-if="notice"
      :title="notice"
      type="success"
      show-icon
      @close="notice = ''"
      class="mb"
    />
    <el-tabs v-model="tab" class="surface knowledge-tabs">
      <el-tab-pane label="制度问答" name="ask">
        <div class="knowledge-ask">
          <section class="question-main">
            <h2>这次出差，有什么需要确认？</h2>
            <form @submit.prevent="ask">
              <label for="policy-question">你的问题</label
              ><el-input
                id="policy-question"
                v-model="question"
                type="textarea"
                :rows="3"
                maxlength="500"
                show-word-limit
                placeholder="例如：酒店每晚的住宿上限是多少？"
                :disabled="busy"
              />
              <div class="question-controls">
                <div>
                  <label for="policy-asof">制度适用日期</label
                  ><input id="policy-asof" v-model="asOf" type="date" required :disabled="busy" />
                </div>
                <el-button
                  type="primary"
                  native-type="submit"
                  :loading="busy"
                  :disabled="question.trim().length < 2"
                  >查找制度依据</el-button
                >
              </div>
            </form>
            <div v-if="busy" class="answer-empty" role="status">正在检索可见制度并核对引用…</div>
            <section v-else-if="answer" class="answer-block" aria-live="polite">
              <span :class="['answer-label', { caution: answer.status !== 'ANSWERED' }]">{{
                answerNames[answer.status]
              }}</span>
              <p class="answer-text">{{ answer.answer }}</p>
              <h3 v-if="answer.citations.length">引用原文</h3>
              <details
                v-for="(citation, index) in answer.citations"
                :key="`${citation.documentId}-${citation.version}-${citation.paragraph}`"
                class="citation"
              >
                <summary>
                  [{{ index + 1 }}] {{ citation.title }} · v{{ citation.version }} · 第
                  {{ citation.paragraph }} 段
                </summary>
                <blockquote>{{ citation.quote }}</blockquote>
                <el-button
                  text
                  type="primary"
                  @click="download(citation.documentId, citation.version)"
                  >下载该版本原文件</el-button
                >
              </details>
            </section>
            <div v-else class="answer-empty">
              <strong>从一个具体问题开始</strong>
              <p>可以询问酒店限额、高铁席别、报销材料。没有依据时会明确告知。</p>
            </div>
          </section>
          <aside class="knowledge-guide">
            <p class="eyebrow teal">使用说明</p>
            <h3>答案有出处，办理有规则</h3>
            <p>只检索本组织、适用部门及所选日期生效的已发布制度。</p>
            <p>这里展示演示检索生成的原文摘录，不调用外部大模型。问答不执行审批或预订。</p>
            <p>不同制度的结构化差标冲突时，需管理员确认；金额规则由后端单独校验。</p>
            <el-button @click="tab = 'library'">查看可见制度 · {{ documents.length }}</el-button>
          </aside>
        </div>
      </el-tab-pane>
      <el-tab-pane :label="admin ? '制度与规则管理' : '可见制度'" name="library">
        <div class="library-toolbar">
          <p class="muted">
            {{
              admin
                ? '版本上传 → 索引就绪 → 人工发布'
                : '仅展示已发布且在你权限范围内的制度。是否生效以各版本日期为准。'
            }}
          </p>
          <el-button v-if="admin" type="primary" :disabled="busy" @click="newDocument"
            >上传新制度</el-button
          >
        </div>
        <p v-if="loading" role="status">正在读取制度目录…</p>
        <div v-else class="library-layout">
          <nav class="document-list" aria-label="制度目录">
            <p v-if="!documents.length" class="muted">
              暂无可见制度{{ admin ? '，请先上传。' : '，请联系管理员。' }}
            </p>
            <button
              v-for="doc in documents"
              :key="doc.id"
              :class="{ selected: detail?.document.id === doc.id }"
              :disabled="busy"
              @click="openDocument(doc.id)"
            >
              <strong>{{ doc.title }}</strong
              ><span
                >{{
                  doc.publishedVersion ? `已发布 v${doc.publishedVersion}` : '未发布 / 已撤回'
                }}
                · {{ doc.departmentId ? '指定部门' : '全组织' }}</span
              >
            </button>
          </nav>
          <section class="document-detail">
            <PolicyEditor
              v-if="editing"
              :key="detail?.document.id || 'new'"
              :detail="detail || undefined"
              :departments="departments"
              @saved="saved"
              @cancel="editing = false"
            />
            <template v-else-if="detail"
              ><h2>{{ detail.document.title }}</h2>
              <div v-if="admin" class="policy-actions">
                <el-button :disabled="busy" @click="editing = true">上传新版本</el-button
                ><el-button
                  :disabled="busy || !detail.document.publishedVersion"
                  @click="changePublication()"
                  >撤回当前发布</el-button
                >
              </div>
              <article
                v-for="version in detail.versions"
                :key="version.version"
                class="version-row"
              >
                <div class="version-heading">
                  <h3>版本 v{{ version.version }}</h3>
                  <span class="answer-label">{{
                    detail.document.publishedVersion === version.version
                      ? '当前发布'
                      : '索引就绪 · 未发布'
                  }}</span>
                </div>
                <p>{{ version.fileName }} · {{ version.chunkCount }} 个索引段</p>
                <p class="muted">
                  生效范围：{{ version.effectiveFrom }} 至 {{ version.effectiveTo }}（含）
                </p>
                <dl class="policy-values">
                  <div>
                    <dt>酒店 / 每晚</dt>
                    <dd>
                      {{
                        version.rules.hotelLimitCents
                          ? money(version.rules.hotelLimitCents)
                          : '未配置'
                      }}
                    </dd>
                  </div>
                  <div>
                    <dt>申请预算上限</dt>
                    <dd>
                      {{
                        version.rules.maxTripBudgetCents
                          ? money(version.rules.maxTripBudgetCents)
                          : '未配置'
                      }}
                    </dd>
                  </div>
                  <div>
                    <dt>高铁最高席别</dt>
                    <dd>
                      {{
                        version.rules.railClass === 'SECOND_CLASS'
                          ? '二等座'
                          : version.rules.railClass === 'FIRST_CLASS'
                            ? '一等座'
                            : '未配置'
                      }}
                    </dd>
                  </div>
                </dl>
                <div class="policy-actions">
                  <el-button
                    @click="download(detail.document.id, version.version, version.fileName)"
                    >下载原文件</el-button
                  ><el-button
                    v-if="admin"
                    type="primary"
                    :disabled="busy || detail.document.publishedVersion === version.version"
                    @click="changePublication(version.version)"
                    >发布此版本</el-button
                  >
                </div>
              </article>
            </template>
            <p v-else class="answer-empty">选择一份制度，查看版本、有效日期和规则。</p>
          </section>
        </div>
      </el-tab-pane>
    </el-tabs>
  </div>
</template>
<style scoped>
.knowledge-tabs {
  padding: 12px 24px 24px;
}
.knowledge-workspace h2 {
  font-size: 21px;
  margin: 0 0 16px;
}
.knowledge-workspace h3 {
  font-size: 16px;
}
.knowledge-ask {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 260px;
  gap: 32px;
  padding-top: 12px;
}
.question-main,
.document-detail {
  min-width: 0;
}
.question-main label {
  display: block;
  font-size: 13px;
  font-weight: 600;
  margin: 12px 0 8px;
}
.question-controls {
  display: flex;
  align-items: end;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 24px;
}
.question-controls input {
  min-height: 44px;
  border: 1px solid var(--line);
  border-radius: 6px;
  padding: 8px;
  font: inherit;
  max-width: 100%;
  box-sizing: border-box;
}
.knowledge-guide {
  padding: 20px;
  background: var(--canvas, #f3f6f4);
  border: 1px solid var(--line);
  border-radius: 8px;
  align-self: start;
  font-size: 13px;
  line-height: 1.8;
}
.answer-empty {
  padding: 28px 16px;
  color: var(--muted);
  border-top: 1px solid var(--line);
  font-size: 14px;
}
.answer-block {
  border-top: 1px solid var(--line);
  padding-top: 20px;
}
.answer-label {
  display: inline-block;
  font-size: 12px;
  color: var(--accent);
  background: #edf5f1;
  padding: 5px 9px;
  border-radius: 4px;
}
.answer-label.caution {
  color: #8c531c;
  background: #fff4e5;
}
.answer-text,
blockquote {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  line-height: 1.85;
  font-size: 14px;
}
.citation {
  border: 1px solid var(--line);
  border-radius: 6px;
  margin: 10px 0;
  padding: 0 12px;
}
.citation summary {
  padding: 12px 0;
  cursor: pointer;
  min-height: 44px;
  box-sizing: border-box;
  font-size: 13px;
  font-weight: 600;
}
blockquote {
  margin: 8px 0;
  padding-left: 12px;
  border-left: 3px solid var(--line);
  color: var(--muted);
}
.library-toolbar,
.version-heading,
.policy-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.library-layout {
  display: grid;
  grid-template-columns: 230px minmax(0, 1fr);
  gap: 24px;
  margin-top: 20px;
}
.document-list {
  border-right: 1px solid var(--line);
  padding-right: 16px;
}
.document-list button {
  display: grid;
  gap: 6px;
  text-align: left;
  width: 100%;
  padding: 14px 12px;
  background: transparent;
  border: 1px solid transparent;
  border-radius: 6px;
  margin-bottom: 8px;
  cursor: pointer;
  color: inherit;
  overflow-wrap: anywhere;
}
.document-list button.selected {
  border-color: var(--accent);
  background: #edf5f1;
}
.document-list button:hover {
  background: #f1f5f2;
}
.document-list button span {
  font-size: 12px;
  color: var(--muted);
}
.version-row {
  padding: 16px 0;
  border-bottom: 1px solid var(--line);
  overflow-wrap: anywhere;
}
.version-heading h3 {
  margin: 0;
}
.version-row p {
  font-size: 13px;
}
.policy-values {
  display: flex;
  flex-wrap: wrap;
  gap: 20px;
}
.policy-values dt {
  font-size: 12px;
  color: var(--muted);
}
.policy-values dd {
  margin: 6px 0;
  font-size: 14px;
}
.policy-actions {
  justify-content: start;
}
.knowledge-workspace :deep(.el-button) {
  min-height: 44px;
  margin-left: 0;
}
.knowledge-workspace :deep(.el-tabs__item) {
  min-height: 44px;
}
@media (max-width: 1100px) {
  .knowledge-ask {
    grid-template-columns: 1fr;
  }
  .knowledge-guide {
    max-width: none;
  }
}
@media (max-width: 760px) {
  .knowledge-tabs {
    padding: 8px 14px 20px;
  }
  .library-layout {
    grid-template-columns: 1fr;
  }
  .document-list {
    border: 0;
    padding: 0;
    max-height: 240px;
    overflow-y: auto;
  }
  .question-controls {
    align-items: stretch;
    flex-direction: column;
  }
  .knowledge-workspace h2 {
    font-size: 18px;
  }
}
</style>
