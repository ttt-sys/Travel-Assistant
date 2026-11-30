# 分析报表 API

所有接口使用已有Bearer会话，限EMPLOYEE本人和本组织。金额为人民币分，时间为UTC毫秒。请求JSON不允许额外字段。业务语义、运行边界见 [PHASE9.md](PHASE9.md)。

| 方法 | 路径（前缀/api） | 行为 |
| --- | --- | --- |
| GET | /analysis/config | configured、retentionDays=7、mode=CONTAINER；开关不代表容器健康 |
| POST | /trips/{tripId}/analysis-tasks | 幂等创建，返回任务元数据 |
| GET | /trips/{tripId}/analysis-tasks | 最近50条本人任务，按创建时间倒序 |
| GET | /analysis-tasks/{id} | 任务进度，刷新/重新登录后可重读 |
| POST | /analysis-tasks/{id}/cancel | 取消排队/执行中的任务；终态保持原状态 |
| POST | /analysis-tasks/{id}/retry | 仅FAILED且attempt<3；保留原快照重新排队 |
| GET | /analysis-tasks/{id}/report | 授权、未过期的结构化JSON |
| GET | /analysis-tasks/{id}/download | 相同授权边界的CSV附件，固定文件名 |

创建请求示例：

```json
{"requestId":"60ca063c-9b5a-4071-94c0-3784b633eb54","version":3,"kind":"BUDGET_COMPARISON"}
```

`kind`也可以为`EXPENSE_SUMMARY`。预算对比需要已有候选方案，费用汇总需要已登记费用。version与当前申请一致。同一幂等键更改kind、version或tripId返回409 IDEMPOTENCY_CONFLICT。创建成功与幂等重放都返回200。

任务视图字段：id、tripId、tripVersion、kind、status、attempt、errorCode、createdAtMs、updatedAtMs、expiresAtMs。尚未生成产物时expiresAtMs=0，errorCode可null。状态为QUEUED/RUNNING/SUCCEEDED/FAILED/CANCELLED/EXPIRED。公开任务视图没有快照原文、用户身份、容器名或文件路径。

报表返回：

```json
{"executionId":"60ca063c-9b5a-4071-94c0-3784b633eb54","rows":[{"label":"经济方案","amountCents":120000,"remainingCents":80000}]}
```

这是协议示例，不是一次真实执行记录。remainingCents在预算对比中逐方案独立计算，在费用汇总中按类别顺序累计扣减预算。CSV同样以分为单位，带UTF-8 BOM和CRLF，文本单元格使用单引号前缀避免公式执行。

主要错误：401未认证；403角色不允许；404不存在或越权；409申请版本/任务状态/幂等冲突或缺少方案费用；410 ARTIFACT_EXPIRED；422输入/输出超过限制；429 ANALYSIS_LIMIT；503 SANDBOX_NOT_CONFIGURED。异步执行失败记录在任务errorCode中，不伪装同步接口的成功产物。
