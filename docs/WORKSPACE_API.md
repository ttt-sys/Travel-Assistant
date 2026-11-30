# 工作台查询接口

所有接口需要当前标签页的 Bearer 登录令牌，不接受客户端指定组织或所有者。旧 `GET /api/trips` 保持数组响应以兼容既有调用方。

## 申请查询

`GET /api/workspace/trips?page=0&state=ALL&query=`

- `page`：从0开始，0–1000，每页最多50条。
- `state`：`ALL / PENDING / COMPLETED`，默认ALL。
- `query`：可选，最多100字符；去掉首尾空白后，按城市、事由、申请人进行字面包含查询。`%`、`_`、`!` 不作为通配符。大小写行为遵循数据库排序规则。
- 员工仅本人，经理本组织本部门，财务本组织。管理员403，不隐式提升为业务管理员。
- PENDING：经理为SUBMITTED；财务为EXPENSE_SUBMITTED；员工为DRAFT、REJECTED、APPROVED、BOOKING_UNKNOWN、BOOKED、EXPENSE_REJECTED。
- 响应：`{items: Trip[], total: number, page: number, pageSize: 50}`。筛选和计数均在服务端完成；按创建时间降序、ID升序稳定排序。同一次响应使用可重复读快照；跨请求期间新增数据可能改变页边界。

## 任务查询

`GET /api/workspace/tasks?page=0&state=ALL&query=`

- `page`：0–1000，每页25条。
- `state`：`ALL / ACTIVE / WAITING / FAILED / SUCCEEDED / CANCELLED / EXPIRED`。
- `query`：最多36字符，精确匹配任务ID或关联申请ID；空白表示不限。
- 四种任务：`PLANNING / COORDINATION / ANALYSIS / REMOTE_EXPENSE`。
- 仅返回本人发起且关联申请当前仍可见的任务。经理没有规划、分析或远程报销任务入口；财务没有规划/分析入口；远程任务还匹配创建时的角色。管理员403，使用原能力治理与脱敏调用审计页面。
- 不返回输入快照、工具参数、模型内容、票据号或业务金额。跳转后的具体任务接口再次执行现有授权校验，角色变化不能绕过原权限。

响应结构：

```json
{
  "records": {"items": [], "total": 0, "page": 0, "pageSize": 25},
  "counts": {"total": 0, "active": 0, "waiting": 0, "succeeded": 0, "failed": 0, "cancelled": 0, "expired": 0}
}
```

以上为无任务时的响应示例。`items`每项为`{id,kind,tripId,status,updatedAtMs}`，时间单位UTC毫秒，排序为更新时间降序、类型和ID升序。`records.total`是筛选后数量；`counts`是当前身份全部可见任务数量，不受筛选影响。成功率仅为成功/(成功+失败)，分母为0显示暂无，不将等待或取消视为失败。

ACTIVE包括QUEUED、RUNNING、SUBMITTING、REMOTE_RUNNING、CANCEL_REQUESTED；WAITING包括WAITING_USER、WAITING_CONFIRMATION、WAITING_RETRY。统计不表示模型调用量、Token用量或费用。

## 错误与追踪

- 401未登录；403角色不允许；400参数错误（INVALID_PAGE、INVALID_FILTER、INVALID_INPUT）；其他失败沿用统一业务异常结构。
- 所有经主应用处理的HTTP请求生成`X-Trace-Id`响应头，不采信客户端提供的追踪号。普通JSON请求失败时页面显示追踪号，便于查询本机后端日志。
- 日志只记录路由模板、方法、HTTP状态、耗时、追踪号，不记录URL查询参数、Authorization或请求/响应正文。未预期异常默认记录类型，不打印可能含敏感正文的异常消息和堆栈。
- SSE异步请求返回追踪头，但本次不将其连接存续时间当作完整业务执行耗时，也未实现分布式追踪或长期检索平台。

## 地址恢复

- `/`：`page/state/query`保存申请筛选。
- `/tasks`：同名参数保存任务筛选。
- `/assistant?conversation=<id>`：恢复对话。
- `/trips/<id>?planner=<id>`、`coordination=<id>`：恢复规划/协作选择。
- `/trips/<id>?tab=expense&remote=<id>`：定位远程核对记录。
- `/trips/<id>?tab=analysis&analysis=<id>`：定位报表记录。
- 查询参数仅改变展示。读取旧任务时仍检查申请归属；刷新不会自动创建、确认、恢复或取消任务。
