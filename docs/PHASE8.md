# 第8阶段：Skill插件与MCP接入

模型继续DEMO。此阶段独立实现业务能力目录和工具治理，没有对方源码，也没有声称接入真实OTA、天气预报、OAuth/PKCE或AgentScope框架。实际验证记录见[VERIFICATION.md](VERIFICATION.md)。

## 可以操作的功能

- 员工/管理员导航新增“能力与工具”。四个Skill为高铁、机票、酒店、地图，清单包含版本、用途、输入输出、工具与权限范围。管理员仅修改本组织启用状态；员工可按需查看单个Skill正文。
- 申请详情的规划入口可选高铁或模拟经济舱机票。按选定交通和是否住宿加载必要Skill，将指令与清单快照存入任务检查点；DEMO执行器消费工具白名单，不解释指令为宿主代码。旧任务默认高铁。
- 同一申请版本维持一个规划任务；切换交通类型须先编辑申请形成新版本。同一requestId修改交通类型返回409，不偷偷覆盖旧任务或成功步骤。
- 已禁用能力不能创建新的相应任务、继续其步骤或确认候选。工具开始与提交结果时都检查启用状态及配置版本；禁用后再启用也不能接收旧调用的迟到结果。重新启用后，用户可在任务页面显式恢复未完成步骤。
- 地图Skill提供七个演示城市中心的直线距离；天气Skill工具经独立天气MCP服务返回标记DEMO的天气；酒店Skill可调用独立制度MCP检索。辅助工具不写申请、审批、订单或报销。
- 调用面板显示本人/本组织最近50条元数据：操作、状态、耗时、错误码。MCP探测与辅助查询写入capability_call；规划步骤继续使用已有agent_step和Hook记录，不重复保存原文。进程中断时RUNNING表示结果未知，不补写成功。

## MCP及权限边界

天气和制度服务是两个独立进程，分别监听127.0.0.1:8098、8099。使用官方TypeScript SDK：`@modelcontextprotocol/server 2.4.0`、`@modelcontextprotocol/node 2.1.2`，协议固定为2026-07-28。Java使用JSON-RPC + Streamable HTTP，先`server/discover`再`tools/list`，调用`tools/call`。新版协议不使用旧版initialize会话流程，本地服务明确拒绝legacy连接。

工具固定为`weather.forecast`、`policy.search`。发现结果必须恰好包含指定工具；未知名称、重名、分页、错误协议版本都失败。远端描述不扩大工具权限。每次RPC连接上限500ms、调用上限3秒，不自动重试；完整查询含三次RPC，最多约9秒。响应最多256KiB，校验JSON-RPC版本、请求ID、结果及结构化数据；客户端也支持有界SSE，并拒绝重复/不完整响应。服务同步查询使用JSON响应，不发送中途进度。

服务以随机本机Bearer令牌认证，检查Host/Origin，单服务最多16个并发请求、请求体最多256KiB。令牌仅在`.run/mcp-local.json`和进程环境中，不能通过前端上传端点、身份或密钥。这是本机服务认证，不是第三方OAuth登录。

制度检索的权限由Java在发送前执行：组织、部门、已发布版本、生效日期均来自服务端身份和申请。最多发送100个授权片段，每片最多1600字符，超限明确失败。MCP服务仅对当次片段作词项匹配、返回最多5个片段ID和分数，不保存跨请求语料。Java将ID绑定回可信原文，拒绝外部文本、越权ID、重复引用和非法分数；返回前重新比较制度版本，撤回/变更时拒绝迟到结果。制度引用是辅助证据，提交时仍执行独立金额和权限规则。

模拟机票只生成经济舱报价，沿用预算与审批校验。当前规则模型未增加可配置航空舱位政策，不把高铁席别字段解释为真实企业航空差标。没有混合去程飞机/回程高铁，也未接入地图导航、实时票价、实时天气、签证和真实模型工具选择。

## 本机启动与恢复

首次安装MCP依赖（项目根目录）：

```powershell
npm.cmd ci --prefix mcp
powershell -File scripts/stop.ps1
powershell -File scripts/start.ps1 -Build -Database MySQL -WithStorage -WithMcp
```

已构建时去掉`-Build`。只停应用的默认stop保留MySQL/Redis/MinIO/MCP；同时停止本项目依赖用：

```powershell
powershell -File scripts/stop.ps1 -IncludeDatabase -IncludeStorage -IncludeMcp
```

应用启动必须带`-WithMcp`或预先设置两个服务令牌；单独运行`mcp-local.ps1 -Action start`只启动进程，不向已经运行的Java补注入环境变量。缺少配置返回503 MCP_NOT_CONFIGURED，不伪造连接成功。脚本核对PID、启动时间、可执行文件和项目目录后才停服务。

新增V11迁移，仅添加能力设置与调用元数据表，为已有组织启用六个能力；V1–V10保持不变。当前没有新建组织入口，未来增加组织时须同时初始化能力设置。升级前备份在`.backups/phase8-baseline-20261130/`，不提交。回滚旧应用不删除V11数据，不能用重建库方式回滚。

验证命令：

```powershell
powershell -File scripts/build.ps1
powershell -File scripts/test-mysql.ps1
node --test mcp/server.test.mjs
node scripts/test-agent-client.cjs
node scripts/verify-capabilities.mjs
# 实际停止MCP后检查离线反馈，再启动恢复
powershell -File scripts/mcp-local.ps1 -Action stop
node scripts/verify-capabilities.mjs --offline
powershell -File scripts/mcp-local.ps1 -Action start
# 重启应用与依赖后，核对已保存能力设置、日志、订单和报销
node scripts/verify-capabilities.mjs --verify-existing
```

真实HTTP验收脚本使用partner演示组织，创建并撤回专用制度，恢复被调整的能力开关，保留完整机票报销单；不保存会话令牌。`.run`及数据库仍是本机演示记录。

## 面试讲解

“我把交通、住宿和地图能力整理成版本化Skill，任务只加载用到的指令和工具白名单。又把天气与制度检索拆为独立MCP进程，Java统一做工具发现、认证、超时和结果校验。权限仍由业务端控制：先筛选可见制度再检索，工具返回后重新检查配置和制度版本，防止禁用或撤回后的迟到结果生效。机票规划可以继续走原有人工审批、分项预订和报销闭环。”

应同时说明：规则DEMO没有真实模型推理；天气/报价是模拟数据；制度服务是词项检索；此阶段没有任意第三方插件安装或沙箱执行能力。不能写生产吞吐、Token节约或真实OTA落地指标。

协议参考：[MCP官方规范](https://github.com/modelcontextprotocol/modelcontextprotocol/tree/main/docs/specification/2026-07-28)、[官方TypeScript SDK](https://github.com/modelcontextprotocol/typescript-sdk)。
