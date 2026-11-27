# 第6阶段协作接口

均为 `/api` 下的 JSON 接口，沿用 `Authorization: Bearer ...` 与 `{code,message}` 错误格式。组织和角色来自会话，不接受覆盖。金额为人民币分，时间戳为 UTC 毫秒。

| 方法与路径 | 输入 | 结果 |
|---|---|---|
| POST `/trips/{tripId}/coordination-runs` | StartInput | 创建/幂等重放任务 |
| GET `/trips/{tripId}/coordination-runs` | 无 | 本人关联任务，最多20条，更新时间倒序 |
| GET `/coordination-runs/{id}` | 无 | 本人且原申请仍有权限的任务详情 |
| POST `/coordination-runs/{id}/confirm` | `{revision:0}` | 确认变更新草稿或确认保存候选 |
| POST `/coordination-runs/{id}/cancel` | `{}` | 取消未完成协作与未保存的规划子任务 |
| POST `/coordination-runs/{id}/replan` | ReplanInput | 保留查询，替换未保存候选并追加核对 |

StartInput：`version` 必填非负整数；`requestId` 必填1–36位字母数字或连字符，在组织/本人范围唯一；`message` 必填1–500字符；`parentRunId` 可空、最长36；`departurePeriod` 可空或 ANY/MORNING/AFTERNOON；`pricePreference` 可空或 BALANCED/LOWEST；`excludedOfferIds` 可空或最多3项，每项1–80字符且来自当前申请报价。相同幂等键不同输入409。角色权限：规划/重规划仅员工；审批辅助员工/经理；报销辅助员工/财务；全部仍检查申请归属范围。

```json
{"version":0,"requestId":"demo-coordination-1","message":"规划方案并核对差标","parentRunId":null,"departurePeriod":null,"pricePreference":null,"excludedOfferIds":[]}
```

返回 `id/sourceTripId/workTripId/parentRunId/generation/revision/status/mode/route/context/proposedRequest/changes/excludedOfferIds/nodes/plans/planChanges/message/errorCode/createdAtMs/updatedAtMs`。`revision` 是协作版本，区别于申请 version。`mode=DEMO`；`route` 包括 tier、intent、reason、classifier。节点含 id、parentId、agent、title、dependsOn、tools、status、attempts/maxAttempts、timeoutMillis/maxToolSteps、modelCalls/costCents、开始结束时间、plannerRunId、errorCode、结构化 output。计划候选沿用现有 Plan 契约。

状态：QUEUED、RUNNING、WAITING_CONFIRMATION（变更新草稿）、WAITING_USER（候选保存）、SUCCEEDED、FAILED、CANCELLED。未知意图以 SUCCEEDED 返回已完成的追问建议，不代表业务动作完成。简单查单只有主节点，不生成规划任务。只有 PLAN/REPLAN 可确认；不能用辅助建议调用确认来批准申请。

ReplanInput：`revision` 必填非负整数；`excludedOfferIds` 必填1–3项，每项1–80字符，必须来自当前候选；`reason` 必填1–300字符。仅 WAITING_USER 有效。最多3轮，累计排除3项；没有剩余候选时不修改原任务。追加节点依赖原规划节点，旧成功节点不重跑。

```json
{"revision":8,"excludedOfferIds":["hotel-2"],"reason":"演示库存反馈：会展酒店无房"}
```

主要错误：401 未登录；403 FORBIDDEN/TASK_ROLE_CHANGED；404 NOT_FOUND（不可见）；409 STALE_VERSION/IDEMPOTENCY_CONFLICT/COORDINATION_STATE/CONFIRMED_PLANS_CHANGED/CHILD_ALREADY_SAVED；422 UNKNOWN_OFFER/NO_ALTERNATIVES/REPLAN_LIMIT/EXCLUSION_LIMIT；503 COORDINATION_DEMO_ONLY。后台失败在任务的 errorCode/message 中返回，如 CHILD_FAILED、CHILD_LIMIT、COORDINATION_TIMEOUT；轮询 GET 正常返回200不代表任务成功。

变更新草稿与根任务状态同事务。候选保存复用原 agent_run 回执。重复已成功确认返回当前结果；变更确认的旧 revision 重放可能返回409，应刷新任务查看已创建 workTripId，不重新生成 requestId 盲目重试。取消不会删除新草稿或撤销订单。
