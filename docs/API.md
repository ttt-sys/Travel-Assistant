# 接口契约

扩展契约：[政策知识库](KNOWLEDGE_API.md)、[协作任务与重规划](COORDINATION_API.md)、[出行偏好与调用记录](PHASE7.md)、[私有工具结果读取与存储错误](STORAGE.md)。

根地址 `http://127.0.0.1:8096/api`。JSON 请求，金额为人民币分，日期 `YYYY-MM-DD`，审计时间为 UTC ISO Instant。除健康检查与登录外，所有接口需要 `Authorization: Bearer <token>`。不使用浏览器自动发送的认证 Cookie，不开放任意跨域；前端通过同源代理访问。

## 账号与配置

| 方法 | 路径 | 请求 | 响应 |
| --- | --- | --- | --- |
| GET | /health | 无 | `{ "status":"UP" }` |
| POST | /auth/login | username 必填 ≤40 字，password 必填 ≤100 字；organizationCode可选，格式[a-z0-9-]{1,30}，省略为demo | token、user{id,username,name,role,organizationId,organizationCode,organizationName,departmentId,departmentName} |
| GET | /auth/me | Bearer | 当前可信身份 |
| POST | /auth/logout | Bearer | `{ "success":true }`，原会话失效 |
| GET | /config | Bearer | aiMode、cities、hotelLimitCents、supplierMode |

演示账号见 README。令牌有效期 8 小时，服务端仅存摘要，BCrypt 校验密码。真实部署还需企业身份、登录限流和账户管理。

## 差旅流程

| 方法 | 路径 | 角色 / 请求 |
| --- | --- | --- |
| GET | /trips?page=0 | 员工仅本组织本人，经理本组织本部门，财务本组织全部；管理员403。page 0–1000，每页50条，创建时间倒序 |
| POST | /trips | 员工，TripInput。创建成功 201 |
| GET | /trips/{id} | 与列表相同的组织及资源范围。返回 Trip 聚合响应 |
| PUT | /trips/{id}?version=n | 员工本人，TripInput。草稿、退回、未开始预订的已审批单可修改 |
| POST | /trips/{id}/plan | 员工本人，`{version}`。同步生成方案，模型等待上限45秒 |
| POST | /trips/{id}/select | 员工本人，`{version,planId}` |
| POST | /trips/{id}/submit | 员工本人，`{version}`，需选择合规方案 |
| POST | /trips/{id}/approval | 经理，Decision |
| POST | /trips/{id}/booking | 员工本人，`{version,mode}` |
| POST | /trips/{id}/booking/reconcile | 员工本人，无请求体。查询原供应商业务键 |
| POST | /trips/{id}/expense | 员工本人，ExpenseInput |
| POST | /trips/{id}/expense/review | 财务，Decision |

除创建以外，成功读写返回 200 + 最新 Trip。不可见申请统一 404。版本为非负整数，客户端应读取响应后的新 version，不能自己递增。预订对同一差旅单幂等，已有 UNKNOWN/CONFIRMED 订单时重复提交原版本也返回已有结果。

TripInput：origin、destination 为支持城市，不能相同；startDate 在今天至未来365天内；endDate 不早于 startDate、跨度≤14天；purpose 4–300字；budgetCents 100–10000000；preferences 可空、最多600字。示例日期需替换成当前未来日期。

```json
{
  "origin":"杭州", "destination":"上海",
  "startDate":"2026-11-28", "endDate":"2026-11-30",
  "purpose":"客户验收会议与交付确认",
  "budgetCents":200000, "preferences":"住宿经济优先"
}
```

Decision：`{ "version":4, "approved":true, "note":"预算合理，同意出行" }`，note 必填、最多300字。经理和财务使用独立路由，服务端校验角色和当前状态。

Booking mode 枚举：NORMAL 正常确认；TIMEOUT_AFTER_SUCCESS 供应商已创建但业务结果 UNKNOWN；SOLD_OUT 明确失败，不产生供应商订单，可重试。这里是本地故障模拟，不是真的网络超时。

ExpenseInput：version、items。items 1–30项，每项 category 为 TRANSPORT/HOTEL/MEAL/OTHER；date 位于行程区间；receiptNo 必填、最多80字、不含首尾空格、组织内唯一；amountCents 1–10000000；description 必填≤200字。总额不得超预算。重复票据回滚整个提交，财务退回后支持使用本人原票据编号修改重提。

```json
{
  "version":6,
  "items":[{"category":"TRANSPORT","date":"2026-11-28","receiptNo":"DEMO-001","amountCents":24000,"description":"往返高铁"}]
}
```

Trip 响应主要字段：id、organizationId、departmentId、planRevision、ownerId、ownerName、status、version、request、plans、selectedPlanId、approvedPlan、planning、booking、expense、events、createdAt、updatedAt。booking/expense/approvedPlan/planning 在尚未产生时为 null。Plan 包含服务端报价明细、totalCents、compliant 和 violations。事件包括 id、at、actor、actorId、action、detail；actorId在V1迁移事件中可空，不接受客户端自行声明操作人。

## 失败响应

```json
{ "code":"STALE_VERSION", "message":"申请已更新，请刷新后重试" }
```

| HTTP | 常见 code | 处理 |
| --- | --- | --- |
| 400 | INVALID_INPUT / INVALID_ROUTE / INVALID_DATES / INVALID_PAGE | 修改参数 |
| 401 | UNAUTHENTICATED / LOGIN_FAILED | 重新登录或检查密码 |
| 403 | FORBIDDEN / SELF_APPROVAL | 角色不允许 |
| 404 | NOT_FOUND | 不存在或不在当前角色的组织/部门/本人范围 |
| 409 | STALE_VERSION / STATE_CONFLICT / DUPLICATE_RECEIPT | 刷新状态或修正票据 |
| 422 | PLAN_REQUIRED / POLICY_VIOLATION / EXPENSE_DATE / EXPENSE_BUDGET | 修正业务内容 |
| 502 | AI_UNAVAILABLE / AI_INVALID | 模型调用或结构校验失败 |
| 503 | AI_CONFIG / AI_INTERRUPTED / SUPPLIER_PENDING | 检查配置或重试查询 |
| 500 | INTERNAL_ERROR | 带 traceId，服务端记录诊断，客户端不见堆栈 |

模拟库存不足是成功处理的业务结果，返回200且 booking.status=FAILED，页面明确展示失败；不能仅依据 HTTP200 判断预订成功。

## 组织与历史查询

- GET /organization?page=0：仅ADMIN，页码0–1000、50成员/页；返回code、name、departments（最多200）、members、total、page。成员仅含id、username、name、role、departmentName，不返回密码或会话。组织从登录会话获取，无跨组织参数。
- GET /trips/{id}/audit：复用申请范围，按发生顺序返回Event数组。
- GET /trips/{id}/plans/history：复用申请范围，返回{revision,createdAt,plan}数组，批次倒序、批次内原候选顺序。
- 组织管理员没有申请读取或审批权限；入口仅为组织目录。
- 两个接口的跨组织/跨部门不可见申请均404；未登录401；ADMIN访问差旅历史403。

登录示例：`{"username":"employee_b","password":"Travel@2026","organizationCode":"partner"}`。业务DTO不接受organizationId、userId、role等授权声明；未知字段400。

## 第2阶段对话与草稿

所有路径前缀`/api`，仅EMPLOYEE且本组织本人可访问；其他角色403、其他人的ID404。鉴权仍为Bearer。DTO未知字段400。

| 方法 | 路径 | 请求/响应 |
| --- | --- | --- |
| POST | /conversations | 空请求；201 Conversation，version=0 |
| GET | /conversations?page=0 | Summary[]，30条/页，page 0–1000，更新时间倒序 |
| GET | /conversations/{id} | Conversation，完整的最多40轮成功历史 |
| POST | /conversations/{id}/messages | MessageInput；返回更新后的Conversation |
| POST | /conversations/{id}/messages/stream | 同上；SSE progress / done / error |
| PUT | /conversations/{id}/draft | `{version,draft}`，允许保存缺项；返回Conversation |
| POST | /conversations/{id}/confirm | `{version}`；返回Trip，不自动提交审批 |

MessageInput：version必填非负；requestId为1–36个字母/数字/短横线（建议UUID）；content为1–2000字非空内容。已成功请求同键同version/content重发返回当前会话，不再追加轮次；同键不同请求409 IDEMPOTENCY_CONFLICT。网络调用失败不追加成功轮次，也不修改草稿。

Draft所有字段可为null：origin/destination最多20字，startDate/endDate ISO日期，purpose最多300字，budgetCents整数人民币分，preferences最多600字，meetingLocation最多200字，departurePeriod为ANY/MORNING/AFTERNOON，pricePreference为BALANCED/LOWEST。确认要求路线、双日期、至少4字事由、100–10000000分预算齐全，且通过现有城市、日期及路线规则。会议地点/偏好选填。

Conversation：id、version、draft、tripId（确认前null）、createdAt、updatedAt、turns、issues[{field,message}]、ready。Turn：sequence、requestId、userContent、reply、mode(DEMO/LIVE/MANUAL)、model、usage（可null）、changes[{field,label,before,after}]、at。before/after是展示文本，金额变更原值单位为分；前端负责格式化。Summary：id、version、title、tripId、updatedAt。日期缺项/冲突出现在issues，不以模型自报完整作为ready依据。

SSE：`event: progress`的数据是`{message}`；`event: done`的数据是完整Conversation，代表已提交；`event: error`的数据是`{code,message,status}`（内部异常附traceId）。开始流后的业务错误可能HTTP200，必须以事件判断成功；EOF无done视为未知结果，刷新或同键重试。开始前的鉴权/DTO错误仍返回普通HTTP错误。SSE当前没有事件回放、后台任务或token逐字输出。

新增错误：409 CONVERSATION_CONFIRMED / HISTORY_LIMIT / IDEMPOTENCY_CONFLICT；422 DRAFT_INCOMPLETE / DEMO_DATE / DEMO_AMOUNT；504 AI_TIMEOUT。缺模型配置503 AI_CONFIG，坏工具参数502 AI_INVALID，供应商拒绝502 AI_UNAVAILABLE。LIVE错误不会回退到DEMO。

TripInput新增可选meetingLocation、departurePeriod、pricePreference，类型与Draft相同。存量未填写保持null并沿用默认方案。LOWEST只保留模拟候选中最低总价，ANY/MORNING采用09:00去程、AFTERNOON采用14:00。自由文本偏好/会议地点是备注，不代表已实现自动酒店距离筛选。


## 第3阶段：持久化工具任务

任务接口只允许员工访问当前组织内的本人资源。完整请求、响应、Schema、错误码与SSE契约见 [AGENT_API.md](AGENT_API.md)。

| 方法 | 路径 | 行为 |
|---|---|---|
| POST / GET | `/api/trips/{tripId}/agent-runs` | 幂等创建 / 最近20条任务 |
| GET | `/api/agent-runs/{id}` | 任务、步骤摘要与候选 |
| POST | `/api/agent-runs/{id}/cancel` | 取消并撤销执行资格 |
| POST | `/api/agent-runs/{id}/retry` | 在剩余额度内从检查点恢复 |
| POST | `/api/agent-runs/{id}/confirm` | 本人确认，原子保存候选和执行回执 |
| GET | `/api/agent-runs/{id}/events?after=0` | 持久化SSE事件，支持Last-Event-ID |
| GET | `/api/agent-tools` | 受控只读工具定义 |

原同步 `/plan` 仍兼容原客户端和已有测试；Vue行程规划入口已使用新任务流程。新任务仅开放DEMO，真实模型配置不会触发隐式演示回退。

## 第4阶段接口

分项预订、审批等待和私有凭证接口见 [FULFILLMENT_API.md](FULFILLMENT_API.md)。新增 BOOKING_FAILED 表示失败项已完成补偿，不能提交报销。原总订单预订接口仅兼容旧流程，同批次存在分项任务时拒绝调用。

## 第8阶段接口

Skill清单、组织能力开关、MCP探测和本人申请辅助查询见[CAPABILITY_API.md](CAPABILITY_API.md)。规划任务新增可选交通类型`transportSkill`，缺省高铁，支持模拟经济舱机票；机票报价也由独立供应商重新核价。
