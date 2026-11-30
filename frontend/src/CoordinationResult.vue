<script setup lang="ts">
import type { CoordinationRun } from './coordination'
import { coordinationStates } from './coordination'
import { money, statusNames } from './types'
import PlanCard from './PlanCard.vue'
defineProps<{ run: CoordinationRun }>()
</script>
<template>
  <section class="coordination-result" aria-live="polite">
    <div class="result-heading">
      <strong>{{ coordinationStates[run.status] }}</strong
      ><span
        >{{ run.route.tier }} ·
        {{ run.route.classifier === 'DETERMINISTIC' ? '确定性路由' : '演示路由' }}</span
      >
    </div>
    <p>{{ run.message }}</p>
    <p class="muted">{{ run.route.reason }}</p>
    <div class="context-line">
      {{ run.context.route }} · {{ run.context.dates }}<br />申请状态：{{
        statusNames[run.context.status]
      }}
      · 预算 {{ money(run.context.budgetCents) }}
    </div>
    <div v-if="run.changes.length" class="change-preview">
      <strong>本次变更</strong>
      <ul>
        <li v-for="change in run.changes" :key="change">{{ change }}</li>
      </ul>
    </div>
    <ol class="node-list" aria-label="协作执行计划">
      <li v-for="node in run.nodes" :key="node.id" :class="{ child: node.parentId }">
        <div class="node-heading">
          <strong>{{ node.title }}</strong
          ><span>{{ coordinationStates[node.status] }}</span>
        </div>
        <p v-if="node.dependsOn.length" class="muted">
          前置步骤：{{
            run.nodes
              .filter((item) => node.dependsOn.includes(item.id))
              .map((item) => item.title)
              .join('、')
          }}
        </p>
        <template v-if="node.output"
          ><p>{{ node.output.summary }}</p>
          <ul v-if="node.output.findings.length" class="findings">
            <li v-for="(finding, index) in node.output.findings" :key="`${finding.code}-${index}`">
              {{ finding.message }}
            </li>
          </ul>
          <p v-if="node.output.totalCents !== null">
            已保存费用合计：{{ money(node.output.totalCents) }}
          </p>
          <p v-if="node.output.receiptNumbers.length">
            凭证编号：{{ node.output.receiptNumbers.join('、') }}
          </p>
          <details v-if="node.output.sources.length">
            <summary>制度引用 · {{ node.output.sources.length }} 条</summary>
            <blockquote
              v-for="source in node.output.sources"
              :key="`${source.documentId}-${source.version}-${source.paragraph}`"
            >
              <strong
                >{{ source.title }} · v{{ source.version }} · 第 {{ source.paragraph }} 段</strong
              >
              <p>{{ source.quote }}</p>
            </blockquote>
          </details>
        </template>
        <details>
          <summary>执行记录与限额</summary>
          <p>
            执行次数 {{ node.attempts }} / {{ node.maxAttempts }} · 耗时上限
            {{ node.timeoutMillis / 1000 }} 秒 · 工具步骤上限 {{ node.maxToolSteps }}
          </p>
          <p>
            模型调用 {{ node.modelCalls }} 次 · 模型费用 {{ money(node.costCents) }}（演示模式）
          </p>
          <p>允许能力：{{ node.tools.join('、') }}</p>
          <p v-if="node.plannerRunId">
            <RouterLink
              :to="{
                path: `/trips/${run.workTripId}`,
                query: { planner: node.plannerRunId, tab: 'itinerary' },
              }"
              >查看规划子任务 →</RouterLink
            >
          </p>
          <p v-if="node.remoteRunId">
            <RouterLink
              :to="{
                path: `/trips/${run.workTripId}`,
                query: { remote: node.remoteRunId, tab: 'expense' },
              }"
              >查看独立报销任务或恢复执行 →</RouterLink
            >
          </p>
          <p v-if="node.errorCode">错误代码：{{ node.errorCode }}</p>
        </details>
      </li>
    </ol>
    <details v-if="run.plans.length">
      <summary>查看候选方案 · {{ run.plans.length }} 个</summary>
      <div class="candidate-list">
        <PlanCard v-for="plan in run.plans" :key="plan.id" :plan="plan" />
      </div>
    </details>
    <p v-if="run.parentRunId" class="muted">关联上一轮协作 · 第 {{ run.generation }} 次重规划</p>
    <div v-for="change in run.planChanges" :key="change.version" class="change-preview">
      <strong>执行计划 v{{ change.version }}</strong>
      <p>{{ change.reason }}</p>
      <p>已保留成功的交通、酒店与预算查询，仅更新候选并追加制度核对。</p>
    </div>
    <RouterLink v-if="run.workTripId !== run.sourceTripId" :to="`/trips/${run.workTripId}`"
      >进入新草稿，查看方案并重新提交审批 →</RouterLink
    >
  </section>
</template>
<style scoped>
.coordination-result {
  border-top: 1px solid var(--line);
  margin-top: 20px;
  padding-top: 20px;
  overflow-wrap: anywhere;
}
.result-heading,
.node-heading {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
.result-heading > span,
.node-heading > span {
  color: var(--accent);
  font-size: 12px;
}
p,
li {
  font-size: 13px;
  line-height: 1.8;
}
.context-line,
.change-preview {
  background: #f3f6f5;
  padding: 12px;
  border-radius: 6px;
  font-size: 13px;
  line-height: 1.8;
  margin: 12px 0;
}
.node-list {
  list-style: none;
  padding: 0;
  margin: 18px 0;
}
.node-list > li {
  padding: 14px 0;
  border-bottom: 1px solid var(--line);
}
.node-list > li.child {
  padding-left: 16px;
  border-left: 2px solid var(--line);
}
.findings {
  padding-left: 20px;
}
summary,
a {
  min-height: 44px;
  display: flex;
  align-items: center;
  cursor: pointer;
  color: var(--accent);
  font-size: 13px;
}
summary::before {
  content: '▸';
  margin-right: 8px;
}
details[open] > summary::before {
  content: '▾';
}
blockquote {
  margin: 8px 0;
  padding: 8px 12px;
  border-left: 3px solid var(--line);
  font-size: 12px;
}
.candidate-list {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px;
}
@media (max-width: 760px) {
  .candidate-list {
    grid-template-columns: 1fr;
  }
}
</style>
