# 第3阶段：持久化任务 API

所有路径均以 /api 为前缀。请求头 Authorization: Bearer <session-token>。
只有 EMPLOYEE 能使用任务接口和工具定义；资源必须属于当前组织内的本人。
未认证返回 401；非员工返回 403；不可见的任务/申请返回 404。
所有 JSON 字段按后端严格契约解析。时间使用 ISO-8601 时间点，申请日期使用 YYYY-MM-DD，候选金额使用人民币分。

## 1. 创建/复用任务
POST /api/trips/{tripId}/agent-runs
Content-Type: application/json

请求：
```json
{
  "version": 0,
  "requestId": "4b1824ef-dbf8-4b9d-a956-4faf254fdd68"
}
```

version：必填整数，>=0，必须是当前 DRAFT/REJECTED 申请版本。
requestId：必填字符串，正则 [a-zA-Z0-9-]{1,36}，在组织+员工范围唯一。
transportSkill：可选`rail`或`flight`，缺省`rail`。创建时按该交通类型及住宿夜数加载对应Skill。相同requestId改变交通类型返回409 IDEMPOTENCY_CONFLICT；同一申请版本切换交通类型返回409 SKILL_CONFLICT，需先编辑申请产生新版本。能力被管理员禁用时，新建、执行步骤或确认候选被拒绝；重新启用后可显式恢复任务。配置及辅助工具见[CAPABILITY_API.md](CAPABILITY_API.md)。
成功：201，返回 RunView；幂等重放同样返回 201。
相同 requestId + 申请 + 版本返回原任务；相同申请版本使用不同 requestId 也复用原任务，并记录请求键别名。
同一 requestId 更换申请或版本返回 409 IDEMPOTENCY_CONFLICT。
非 DEMO 模式返回 503 TASK_DEMO_ONLY；当前工具任务不隐式回退或调用真实模型。

初始成功示例（ID 和时间仅为示例）：
```json
{
  "id": "83f9e730-ae40-42aa-9bc0-9749bdd10eb1",
  "tripId": "0fbb170f-dab5-4d40-95fa-b80dac76be92",
  "tripVersion": 0,
  "status": "QUEUED",
  "mode": "DEMO",
  "attempt": 1,
  "completedSteps": 0,
  "decisionCount": 0,
  "maxSteps": 8,
  "maxDecisions": 18,
  "deadlineAt": null,
  "lastEventSequence": 1,
  "createdAt": "2026-11-25T07:00:00Z",
  "updatedAt": "2026-11-25T07:00:00Z",
  "errorCode": null,
  "errorMessage": null,
  "steps": [],
  "plans": []
}
```

## 2. 查询任务
GET /api/trips/{tripId}/agent-runs
成功：200，RunView 数组，最多最近 20 条，updatedAt 降序、id 降序；不提供虚构 total。

GET /api/agent-runs/{id}
成功：200，单个 RunView。
RunView 字段：
- id / tripId：任务/申请标识。
- tripVersion：任务绑定的申请版本；成功保存后申请版本会增加，任务仍记录原始版本。
- status：QUEUED、RUNNING、WAITING_USER、SUCCEEDED、FAILED、CANCELLED。
- mode：本阶段固定 DEMO。
- attempt：执行尝试次数，初始 1，最多 3。
- completedSteps：已成功持久化的工具结果数量。
- decisionCount / maxDecisions：已消耗/允许的演示选择次数，跨恢复累计。
- maxSteps：成功工具结果数量上限，不等同于包含失败重试的调用尝试总数。
- deadlineAt：当前尝试的截止时间；尚未执行/重新排队时为 null。WAITING_USER 不自动超时保存。
- lastEventSequence：当前任务最后持久化的事件序号。
- createdAt / updatedAt：任务创建与最近事件时间。
- errorCode / errorMessage：任务失败码/安全说明，正常时为 null。
- steps：实际调用历史，包含失败或被取消的步骤；不会以恢复后的成功覆盖此前失败记录。
- plans：候选方案快照，结构沿用现有 Plan；未生成时为空，取消任务仍可保留已经生成的候选。

RunStep：
```json
{
  "sequence": 1,
  "toolName": "get_application",
  "status": "SUCCEEDED",
  "summary": "已读取当前申请的路线、日期与预算",
  "startedAt": "2026-11-25T07:00:01Z",
  "finishedAt": "2026-11-25T07:00:01.010Z"
}
```
status 为 RUNNING/SUCCEEDED/FAILED；未结束时 finishedAt=null。
公开响应不包含检查点原文、工具原始参数、内部租约或认证信息。

## 3. 取消与恢复
POST /api/agent-runs/{id}/cancel
无业务请求体，可发送 {}；成功 200 RunView。
QUEUED/RUNNING/WAITING_USER/FAILED 可转为 CANCELLED。
重复取消返回原结果；SUCCEEDED 返回 409 TASK_STATE。
取消后撤销执行租约，迟到结果不能提交；底层调用不保证立即中断，仍受工具超时限制。

POST /api/agent-runs/{id}/retry
无业务请求体，可发送 {}；成功 200 RunView，状态 QUEUED。
仅 FAILED/CANCELLED 可恢复；要求申请仍为原版本且可规划、attempt<3。
恢复保留成功检查点和历史事件，重置本次执行截止时间，不重置总决策额度。
达到尝试上限返回 409 TASK_RETRY_LIMIT；状态不符返回 409 TASK_STATE；版本变化返回 409 STALE_VERSION。
同版本重新创建会复用旧任务，不可绕过恢复上限。

## 4. 人工确认保存候选
POST /api/agent-runs/{id}/confirm
无业务请求体，可发送 {}；成功 200 RunView，状态 SUCCEEDED。
仅 WAITING_USER 可首次确认，必须仍为申请原版本；候选由服务端任务取得，接口不接收客户端计划、金额、批准状态。
候选写入申请后清除旧选择，用户仍需选方案并提交经理审批。
重复/并发确认检查 SAVE_PLANS 回执，返回已有结果，不再次递增申请版本。
版本冲突 409 STALE_VERSION；未到待确认状态 409 TASK_STATE。

## 5. 事件订阅与断点补发
GET /api/agent-runs/{id}/events?after=0
Accept: text/event-stream
Authorization: Bearer <session-token>
可选请求头 Last-Event-ID: 3

after：默认 0，整数，范围 [0,lastEventSequence]，表示客户端已处理的最后序号。
Last-Event-ID：若存在则优先于 after；格式 [0-9]{1,6}，仍需不超过当前最后序号。
无效/未来游标返回 400 INVALID_CURSOR（非整数 after 按统一参数错误返回 400 INVALID_INPUT）。
成功 200 text/event-stream；从 cursor+1 开始按升序发送。
每连接最多 20 秒；每个应用实例最多 32 条连接，达到上限返回 429 STREAM_LIMIT。
每批读取最多 200 条事件，每轮重新验证令牌与资源归属。

事件示例：
id: 2
event: run
data: {"sequence":2,"type":"TOOL_STARTED","message":"开始执行工具：get_application","status":"RUNNING","at":"2026-11-25T07:00:01Z"}

: heartbeat

type 包含 QUEUED、TOOL_STARTED、TOOL_SUCCEEDED、WAITING_USER、SUCCEEDED、FAILED、CANCELLED、RETRY、RECOVERED。
sequence 在单任务内递增，客户端据此去重；事件状态是事件发生时的状态，最新详情仍用 GET 查询。
心跳、流结束、HTTP 200 都不能单独证明任务成功。断开流不取消任务，也不新建任务。
若流建立后发生鉴权或业务拒绝，会发送无 id 的 error 事件，例如：
event: error
data: {"code":"UNAUTHENTICATED","message":"登录已过期，请重新登录","status":401}

认证错误沿用 AuthService；客户端按 status 和实际 code 处理。
网络中断后使用最后完整处理的 sequence 重连，不能跳到尚未处理的最新序号。

## 6. 查看受控工具定义
GET /api/agent-tools
成功 200 ToolDefinition 数组；只有员工可查询，不提供任意工具执行 HTTP 入口。
ToolDefinition 包含 name、description、inputSchema。
所有工具：type=object，additionalProperties=false；properties 中每个字段都列入 required。

get_application、read_policy 参数均为 {}。
search_transport：
```json
{
  "origin": "杭州",
  "destination": "上海",
  "departureDate": "2026-12-01",
  "returnDate": "2026-12-03",
  "departurePeriod": "MORNING"
}
```
origin/destination：字符串，1–20 字符，执行时须与当前任务申请完全一致。
departureDate/returnDate：字符串，format=date，执行时须与申请日期一致。
departurePeriod：ANY/MORNING/AFTERNOON，执行时须与申请一致。

search_hotels：
{"destination":"上海","checkIn":"2026-12-01","checkOut":"2026-12-03"}
destination：1–20 字符；checkIn/checkOut：format=date。当天往返的任务跳过此工具。

calculate_budget：
{"currency":"CNY"}
currency 仅允许 CNY。预算、报价、身份和组织均来自可信上下文或持久化工具结果，不接受模型/客户端任意覆盖。
未注册工具返回 TOOL_NOT_ALLOWED；未知、缺失、类型或值不符参数返回 TOOL_ARGUMENTS；损坏结果返回 TOOL_RESULT_INVALID。
上述工具错误通过异步任务的 FAILED 与 errorCode/errorMessage 展示，不代表创建接口会同步执行并返回该工具结果。

## 7. 常见错误
同步错误响应沿用 {"code":"...","message":"..."}；未预期异常返回 INTERNAL_ERROR 和 traceId，不回显 SQL 或堆栈。
- 400 INVALID_INPUT / INVALID_CURSOR：请求字段或事件游标不合法。
- 401：未认证或会话过期。
- 403 FORBIDDEN：非员工角色。
- 404 NOT_FOUND：资源不存在或不可见。
- 409 STALE_VERSION：任务绑定版本失效。
- 409 IDEMPOTENCY_CONFLICT：同一请求 ID 被用于其他申请或版本。
- 409 TASK_STATE / TASK_RETRY_LIMIT：状态不允许或尝试额度用尽。
- 429 STREAM_LIMIT：SSE 连接达到应用实例上限。
- 503 TASK_DEMO_ONLY：任务功能当前要求 DEMO 模式。

异步失败码还包括 TASK_TIMEOUT、TOOL_TIMEOUT、TASK_STEP_LIMIT、TASK_DECISION_LIMIT、TOOL_BUSY、TOOL_FAILED、TOOL_RESULT_INVALID。
读取失败任务本身仍为 HTTP 200 RunView，客户端应根据 status/errorCode 显示任务失败。

## 8. 本阶段验收记录
H2 和 MySQL 两轮各92项全量测试通过；实际服务中断重启、事件补发与完整业务闭环通过。详细边界与日志见 [PHASE3.md](PHASE3.md) 和 [VERIFICATION.md](VERIFICATION.md)。
