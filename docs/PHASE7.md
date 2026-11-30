# 第7阶段：偏好记忆、有界上下文和执行 Hook

入口：员工“差旅助手”→“出行偏好与上下文记录”。模型继续使用 DEMO。

## 已实现

- 长期偏好独立存入 `travel_preference`：出发时段、价格偏好、酒店意向价格。显式保存、修改、清空；组织/用户隔离，版本冲突409。清空保留递增版本，防止旧页面复活删除内容。偏好没有自动从聊天学习，也不自动应用。
- “应用已保存偏好到草稿”需要再次确认，只修改偏好字段，生成普通草稿变更记录。日期、目的地、总预算、审批和订单事实仍由业务记录提供。清空与应用使用同一用户行锁串行；清空不抹除已确认草稿或审计。
- 短期对话保留完整40轮历史；模型输入窗口最多10个完整用户/助手轮次、6000个UTF-16字符。达到预算时整轮移出窗口，当前结构化草稿独立提供，附压缩说明；不会截断工具协议对。现有提取协议每次只发起一个完整工具请求，不将未匹配调用加入历史。
- 压缩采用确定性事实快照，不是大模型生成的自由文本摘要。未结构化的旧细节可能需要再次询问。当前消息、系统规则及草稿不计入6000字符的历史预算；不宣称这是模型Token上限。
- 上下文窗口支持Redis与本地缓存：Redis采用30秒TTL和带组织/用户/会话/版本摘要的键，读取后核对窗口与当前授权会话一致；300ms超时或坏值时降级到最多128条本地缓存并冷却5秒。不缓存权限、可删除偏好、价格、库存或副作用。
- 大工具结果超过默认4096 UTF-8字节时写入私有LOCAL或MinIO S3对象，检查点保留绑定组织、员工、任务和工具的引用，读取验证长度与SHA-256。I/O在数据库事务外完成，重新提交仍受租约、事件序号和截止时间保护；旧内联检查点兼容，存储失败明确报错，恢复不重跑成功步骤。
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

Redis、MinIO接入、私有原文读取接口、本机启停、备份与回滚边界见[STORAGE.md](STORAGE.md)。任务和SSE继续展示白名单摘要；候选业务结构仍保存在数据库中。没有引入对象自动删除，未引用对象的保留清理仍需后续运维策略。

真实模型长对话质量、Token节省及延迟对照尚未评测，不以字符减少量代替模型指标。用户当前选择DEMO，真实模型效果评测须待配置服务后执行。

面试可讲：我将偏好、任务上下文和业务事实分开，用显式确认与版本控制管理记忆；按完整轮次控制模型历史输入，独立保留结构化事实；用带权限维度和版本的有界缓存及调用Hook记录真实资源用量。需要明确说明当前DEMO、确定性压缩与存储边界。
