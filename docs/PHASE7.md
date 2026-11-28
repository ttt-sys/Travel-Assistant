# 第7阶段：偏好记忆、有界上下文和执行 Hook

入口：员工“差旅助手”→“出行偏好与上下文记录”。模型继续使用 DEMO。

## 已实现

- 长期偏好独立存入 `travel_preference`：出发时段、价格偏好、酒店意向价格。显式保存、修改、清空；组织/用户隔离，版本冲突409。清空保留递增版本，防止旧页面复活删除内容。偏好没有自动从聊天学习，也不自动应用。
- “应用已保存偏好到草稿”需要再次确认，只修改偏好字段，生成普通草稿变更记录。日期、目的地、总预算、审批和订单事实仍由业务记录提供。清空与应用使用同一用户行锁串行；清空不抹除已确认草稿或审计。
- 短期对话保留完整40轮历史；模型输入窗口最多10个完整用户/助手轮次、6000个UTF-16字符。达到预算时整轮移出窗口，当前结构化草稿独立提供，附压缩说明；不会截断工具协议对。现有提取协议每次只发起一个完整工具请求，不将未匹配调用加入历史。
- 压缩采用确定性事实快照，不是大模型生成的自由文本摘要。未结构化的旧细节可能需要再次询问。当前消息、系统规则及草稿不计入6000字符的历史预算；不宣称这是模型Token上限。
- 上下文窗口本地缓存：30秒TTL、最多128条，键含组织、用户、会话ID、版本。每次先鉴权并读取当前会话；不缓存权限、可删除偏好、价格、库存或副作用。缓存失败不影响业务事实来源。
- 提取器调用、工具执行和任务人工保存接入持久化前后Hook。保存开始时间、单调时钟耗时、状态、压缩轮数、历史字符量及实际返回的Token；不保存提示词、工具参数、凭证或原文。DEMO为0，LIVE供应商缺少usage时保留null。费用没有单价依据，不编造费用。
- 进程在调用期间退出时，Hook可保留RUNNING供核对；业务任务继续使用原检查点和租约恢复。Hook成功仅说明对应调用结束，不等于经理批准或业务全流程成功。任务保存Hook与回执在同一事务。

## 接口

全部 `/api`，沿用Bearer认证与 `{code,message}` 错误。金额接口单位为人民币分，页面显示元；时间为UTC毫秒。

| 方法 | 路径 | 请求/返回 |
|---|---|---|
| GET | `/memory` | 本人Preference：version、departurePeriod、pricePreference、hotelLimitCents；未保存时version=0，其余null |
| PUT | `/memory` | version必填非负；confirmed必须true；departurePeriod为null/ANY/MORNING/AFTERNOON，pricePreference为null/BALANCED/LOWEST；hotelLimitCents为null或100–1000000整数 |
| POST | `/memory/apply/{conversationId}` | `{ "version": 1 }`，返回更新后Conversation；只应用服务端最新保存偏好 |
| GET | `/memory/hooks` | 本人最近50条Hook，开始时间倒序；不含原文 |

清空通过PUT传三个null，仍需version与confirmed。错误：401未认证、403角色不允许、404会话不可见、409 STALE_VERSION/MEMORY_EMPTY/CONVERSATION_CONFIRMED、400 INVALID_MEMORY及结构错误。未知ownerId等字段拒绝。

```json
{"version":0,"confirmed":true,"departurePeriod":"MORNING","pricePreference":"LOWEST","hotelLimitCents":30000}
```

新迁移 V10，历史迁移不改。数据库升级前备份在本机 `.backups/phase7-baseline-20261128/`，不提交。新增表可与原业务数据共存；回滚应用代码不应删除用户偏好或Hook历史。

## 验证入口与边界

`scripts/build.ps1`、`scripts/test-mysql.ps1`、`node scripts/verify-memory.mjs`，重启后 `node scripts/verify-memory.mjs --verify-existing`。实际结果见 VERIFICATION.md。

当前使用本地有界缓存，没有运行Redis。工具原始结果仍在原任务检查点中持久化，通过任务ID关联、展示白名单摘要，不把大结果复制到聊天；尚未新增对象存储的大工具结果外置能力。真实模型长对话质量、Token节省及延迟对照尚未评测，不以字符减少量代替模型指标。这些外部存储和真实模型联调仍是总计划的待补项。

面试可讲：我将偏好、任务上下文和业务事实分开，用显式确认与版本控制管理记忆；按完整轮次控制模型历史输入，独立保留结构化事实；用带权限维度和版本的有界缓存及调用Hook记录真实资源用量。需要明确说明当前DEMO、确定性压缩与存储边界。
