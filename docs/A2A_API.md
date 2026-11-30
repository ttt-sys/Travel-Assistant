# 独立报销委派接口

## 主服务 HTTP API

前缀 `/api`，使用当前用户 Bearer 登录令牌。只有员工或财务能发起核对；员工仅本人申请，财务仅本组织申请。任务的读取、恢复、取消、下载只允许原组织/原用户/原角色。未知或他人任务返回404。

| 方法 | 路径 | 输入 / 输出 |
| --- | --- | --- |
| GET | `/a2a/expense/config` | `{configured, mode:"DEMO", protocolVersion:"0.3.0"}`；不保证服务在线 |
| GET | `/a2a/expense/discover` | 校验协议、地址、已知能力和认证方式后返回 AgentCard；只读探测 |
| POST | `/trips/{tripId}/remote-expense-runs` | `{requestId:UUID, version:非负整数}` → 本地任务 |
| GET | `/trips/{tripId}/remote-expense-runs` | 本人当前角色最近20条任务 |
| GET | `/remote-expense-runs/{id}` | 本地任务及校验后的结果 |
| POST | `/remote-expense-runs/{id}/resume` | 无参数；仅通信中断任务可恢复，最多3次 |
| POST | `/remote-expense-runs/{id}/cancel` | 无参数；记录取消意图，等待远端回执 |
| GET | `/remote-expense-runs/{id}/download` | 成功后下载 `expense-review.json`，`no-store`、`nosniff` |

本地任务字段：`id, tripId, tripVersion, status, remoteTaskId, remoteState, recoveryCount, cancelRequested, errorCode, createdAtMs, updatedAtMs, result`。未获得远端回执时 `remoteTaskId/remoteState` 为空；未校验成功时 `result` 为空。

`result`：`{tripId, tripVersion, totalCents, receiptCount, findings:[{code,lineIndex}]}`。金额单位人民币分；`lineIndex` 从0计数，整单建议为-1。代码白名单为 `BOOKING_REQUIRED / EXPENSE_ITEMS_REQUIRED / RECEIPT_REQUIRED / DUPLICATE_RECEIPT / UNUSED_RECEIPT / OVER_BUDGET`。

```text
QUEUED → SUBMITTING → REMOTE_RUNNING → SUCCEEDED / FAILED / CANCELLED
           │                │
           └→ WAITING_RETRY ←┘  → 手动resume沿用原messageId/taskId
活跃任务 → CANCEL_REQUESTED → CANCELLED
尚未认领的QUEUED可以直接CANCELLED，不访问远端
```

主要失败：400 `INVALID_INPUT`；401未登录；403 `FORBIDDEN / TASK_ROLE_CHANGED`；404 `NOT_FOUND`；409 `VERSION_CONFLICT / IDEMPOTENCY_CONFLICT / A2A_STATE / A2A_RESULT_NOT_READY`；429 `A2A_CAPACITY`；503 `A2A_NOT_CONFIGURED`。

后台错误保存到任务而非伪装成功：`A2A_UNAVAILABLE / A2A_AUTHENTICATION / A2A_CAPACITY / A2A_WAIT_LIMIT` 可恢复；`A2A_PROTOCOL / A2A_RESULT_INVALID / A2A_TASK_NOT_FOUND / A2A_INTERNAL` 需核查原因。恢复不读取新的申请数据，仍分析创建时的版本；想分析新版本须新建请求键。

## 独立服务协议

固定本机8101，无浏览器直接调用入口。`GET /health`、`GET /.well-known/agent-card.json` 公开；任务接口 `POST /a2a` 要求服务 Bearer 和签名委派。协议为 [A2A 0.3.0 JSON-RPC](https://a2a-protocol.org/v0.3.0/specification/)轮询子集，正文包含 `jsonrpc:"2.0"`、字符串或整数 `id`、`method`、对象 `params`，不支持批处理/通知。

| method | params |
| --- | --- |
| `message/send` | `{message:{kind:"message",role:"user",messageId:UUID,parts:[{kind:"data",data:Snapshot}]},configuration:{blocking:false,acceptedOutputModes:["application/json"]}}` |
| `tasks/get` | `{id:远程taskId}` |
| `tasks/cancel` | `{id:远程taskId}`；终态任务返回-32002，可查询原任务确认 |

Snapshot固定字段：`tripId(UUID), tripVersion(int), booked(boolean), budgetCents(long), lines:[{category,amountCents,receiptRef}], receiptRefs:[sha256]`。最多30行、16个去重凭证摘要，单金额最大10000000分，预算100–10000000分。拒绝未知快照字段、缺失必需字段、非整数金额、未知分类和非法摘要。不接受正文组织/用户身份。

服务请求头：`Authorization: Bearer <本机服务令牌>`、可选 `A2A-Version: 0.3`，以及必需扩展：

```text
X-Travel-Organization = 经主服务验证的组织ID
X-Travel-Owner = 经主服务验证的用户UUID
X-Travel-Timestamp = 当前Unix毫秒，13位，正负60秒以内
X-Travel-Signature = lower_hex(HMAC-SHA256(signingKey,
  organization + "\n" + owner + "\n" + timestamp + "\n" + lower_hex(SHA256(原始请求字节))))
```

成功返回 JSON-RPC `result` 为 `kind:"task"`、`id`、`contextId`、`status:{state,timestamp}`；完成时含一个 Artifact：`parts:[{kind:"file",file:{name:"expense-review.json",mimeType:"application/json",bytes:Base64}}]`。不会返回可任意访问的文件URL。状态持久化为 submitted / working / completed / failed / canceled。

认证失败 HTTP401，超大请求 HTTP413。JSON-RPC错误通常 HTTP200：-32700解析失败、-32600非法请求、-32601未知方法、-32602参数错误/同消息键异内容、-32603内部错误、-32001任务不可见、-32002终态不能取消、-32003不支持推送、-32004不支持的协议操作、-32005不支持的内容类型；-32010是本项目自定义队列容量错误。

`messageId` 幂等是本项目补充契约：同组织/用户/消息ID和相同序列化快照返回原任务，包含已完成任务；不同内容拒绝。这里不向终态任务追加消息。未实现 streaming、push、history 返回、任务续写、第三方 OAuth/PKCE 或完整协议能力；若客户端需要上述能力，必须明确报不支持，不能据此接口假定通用互操作。
