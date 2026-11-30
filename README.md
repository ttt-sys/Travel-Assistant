# 行知差旅 · Travel Copilot

Java + Vue 企业差旅工作台。已实现数据与组织权限、对话草稿、受控工具与持久化任务，已支持审批等待、独立模拟供应商、分项预订补偿、私有凭证、政策知识库、协作路由与受控重规划，以及显式出行偏好、有界上下文和调用记录。

各阶段说明：[第1阶段](docs/PHASE1.md)、[第2阶段](docs/PHASE2.md)、[第3阶段](docs/PHASE3.md)、[第4阶段](docs/PHASE4.md)、[第5阶段](docs/PHASE5.md)、[第6阶段](docs/PHASE6.md)、[第7阶段](docs/PHASE7.md)、[第8阶段：Skill与MCP](docs/PHASE8.md)、[第9阶段：报表任务与容器适配](docs/PHASE9.md)、[第10阶段：独立报销Agent与A2A](docs/PHASE10.md)、[第11阶段：工作台与运行治理](docs/PHASE11.md)。第11阶段已加入[运行准入、模型预算与配置回滚](docs/RUNTIME_GOVERNANCE.md)，并补齐[统一配置发布包、全量运行指标和结果预览](docs/RELEASES_AND_METRICS.md)，管理员可从“运行治理”进入。当前默认运行MySQL；保留H2轻量模式。模型继续演示模式，没有外部模型联调。第9阶段代码与接口已提供，默认沙箱关闭；真实容器隔离仍待环境配置后验收。

**已实现**：员工申请 → 行程推荐 → 经理审批 → 模拟预订 → 费用登记 → 财务审核归档。包含审批退回、报销退回重提、预算拦截、预订超时查询和库存不足重试。

## 启动

当前项目路径为 `D:\ccproject\travel-copilot`。在该目录打开 PowerShell。

```powershell
# 已构建项目直接启动，服务在后台运行
powershell -File .\scripts\start.ps1

# 第8阶段完整演示：先在mcp目录执行npm ci安装独立服务依赖
powershell -File .\scripts\start.ps1 -Database MySQL -WithStorage -WithMcp

# 第10阶段：先停止已有应用，再加载独立Java报销服务
powershell -File .\scripts\stop.ps1 -IncludeA2a
powershell -File .\scripts\start.ps1 -Database MySQL -WithStorage -WithMcp -WithA2a

# 修改源码后重新构建并运行
powershell -File .\scripts\stop.ps1 -IncludeA2a
powershell -File .\scripts\start.ps1 -Build -WithA2a

# 停止本项目的后台服务
powershell -File .\scripts\stop.ps1
```

工作台地址 **http://127.0.0.1:5176**，后端端口 **8096**，独立模拟供应商端口 **8097**。这些服务只监听本机；可选独立Java报销服务端口 **8101**，数据在 `expense-agent/data`。

切换数据库：先停止应用，再执行 `powershell -File scripts/start.ps1 -Database MySQL` 或 `-Database Demo`。默认沿用上次成功模式。

启动脚本检查端口，不终止其他项目进程。停止脚本核对 PID、启动时间、可执行文件路径和项目归属，避免误停 PID 被复用的进程。

项目内 `.tools/jdk21` 已放置当前机器已有 JDK 的副本，不修改系统 Java。依赖缓存位于 `.tools`，H2数据库位于 `backend/data`，独立MySQL数据位于 `.tools/mysql-data`（端口13306），日志位于 `.run`。这些目录均不进入 Git。

其他机器需要 Java 21、Maven 3.6.3+、Node.js 22.12+（或 24.x），配置 `JAVA_HOME` 后执行 `start.ps1 -Build`。

## 演示账号

所有演示账号密码均为 `Travel@2026`，用于本机开发。

| 账号 | 身份 | 可执行操作 |
| --- | --- | --- |
| employee | 林知行 / 员工 | 本人申请、方案选择、模拟预订、报销 |
| colleague | 陈悦 / 另一员工 | 用于验证员工之间不可互查申请 |
| manager | 周经理 / 经理 | 查看本组织本部门申请、审批通过或退回 |
| finance | 许会计 / 财务 | 查看本组织申请、报销审核通过或退回 |

新增 `admin` 账号可查看本组织部门、成员及权限范围（只读）。登录页可选择第二组织“远川科技”，账号为 `employee_b / manager_b / finance_b / admin_b`，密码相同。两个组织不能互读申请、审计或历史方案。

页面右下/顶部的退出按钮可切换账号。每个浏览器标签页独立保存令牌。

## 对话申请入口

员工登录后打开“对话式差旅助手”，先说“明天去上海，出差三天”，再补“从杭州出发，参加客户项目验收，预算2000元”，继续说“更便宜一点，上午出发”。核对或手动编辑草稿后确认生成申请，再进入下面的审批流程。

## 五分钟演示

1. 员工登录，新建杭州到上海的差旅，默认三天后出发、两晚住宿、预算 2000 元。填写业务事由。
2. 启动规划任务，确认保存候选后选择方案并提交审批；选择演示场景，点击“授权审批后自动预订”。任务显示等待经理审批。
3. 退出切换经理，打开申请，填写审批意见并通过。任务读取服务端审批结果，开始独立供应商核价和分项下单。
4. 选择“供应商成功后响应丢失”可观察查询原单恢复；“交通成功、酒店库存不足”演示补偿；“部分失败、撤销需人工处理”由经理确认恢复后重试撤销。
5. 预订全部成功后打开“预订与费用”，填写交通/住宿费用、唯一票据编号和用途；上传同票据编号的PDF/图片凭证，提交报销。
6. 员工或财务在“预订与费用”使用“独立报销助手”，发起费用/凭证关联核对、查看本地和远程任务、下载结果。需启动时带 `-WithA2a`；核对结果不代替审核。
7. 切换财务查看明细，可先退回，再切换员工修改重提，最后审核通过。时间线保留每次操作。

已通过浏览器验证的演示单保存在本机数据库中，杭州 → 上海，合计报销 816 元，含超时恢复和财务退回重提记录。全流程状态为“已完成”。JUnit使用独立H2/MySQL测试库；浏览器和流程验收脚本在本机演示数据库保留演示记录。

## 技术栈与边界

- 后端：Java 21、Spring Boot 3.5.8、Spring JDBC、Bean Validation、Flyway、MySQL 8.0 / H2 文件数据库、BCrypt。
- 前端：Vue 3、TypeScript、Vue Router、Element Plus、Vite 8。
- 规划：无密钥规则演示 + OpenAI-compatible Chat Completions 结构化模型推荐适配器。
- 测试：JUnit 5、MockMvc、H2及真实MySQL事务集成、本地 HTTP 模型契约替身。

当前是多组织本地实践项目。报销附件已实现私有上传下载和权限校验；未实现真实出票、支付、发票OCR/验真、企业SSO、向量数据库或分布式任务平台。第10阶段新增独立Java报销辅助服务，通过A2A 0.3.0 JSON-RPC轮询子集进行能力发现、委派、状态查询、取消和产物获取；使用本机服务认证及签名委派扩展，未实现通用第三方Agent兼容、OAuth或流式任务。第8阶段提供四类内置Skill，以及两个独立Node MCP服务（天气演示、授权制度片段检索），通过真实本机HTTP协议调用。Redis用于可降级的上下文缓存，大工具结果可外置到私有LOCAL/MinIO对象；[存储启动与恢复说明](docs/STORAGE.md)包含配置和验证命令。供应商为独立Node模拟服务，订单保存在 `.run/supplier-state.json`，请与数据库和私有对象一起备份。

此项目根据简历描述的业务方向独立实现，没有对方源码，不声称复原其内部架构、性能指标或生产经历。

## 接入真实模型

默认 `AI_MODE=DEMO`，不会访问模型接口，页面明确标注“演示规划”。对话助手通过有限中文句式整理草稿、缺项追问和多轮修改；不代表真实模型能力。上午/下午出发及最低价偏好会影响模拟方案，其余自由文本偏好仅作备注。

```powershell
$env:AI_MODE='LIVE'
$env:AI_BASE_URL='https://你的兼容模型服务/v1'
$env:AI_API_KEY='你的密钥'
$env:AI_MODEL='模型名称'
powershell -File .\scripts\stop.ps1
powershell -File .\scripts\start.ps1
```

`.env.example` 仅是配置示例，不会自动加载。行程推荐服务需支持 `/chat/completions`、`response_format: {type: 'json_object'}`；对话还需支持tools及强制tool_choice，详细契约见PHASE2。远程地址使用 HTTPS，localhost 可用于契约测试。

真实模式把差旅需求、偏好、模拟候选报价发送给你配置的模型。行程模型只能对服务端候选方案排序并给出推荐理由（LOWEST时可能仅剩一套）；方案 ID、重复项和理由长度被校验，最终金额始终取服务端报价。模型连接、配置或格式异常会明确失败，不静默降级伪装 AI 成功。未提供真实 API 密钥，本次未验证任何外部模型厂商的连通性。

## 开发与验证

```powershell
# 后端完整测试 + JAR + 前端类型检查与生产构建
powershell -File .\scripts\stop.ps1
powershell -File .\scripts\build.ps1

# 前端热更新开发（先停掉 5176 的预览服务）
cd frontend
node vite-runner.mjs
```

`vite-runner.mjs` 将 Windows 可选 `net use` 探测的同步 EPERM 转交给原错误回调，兼容受限执行环境；不会抑制业务或构建错误。Vite 8 使用 Rolldown，避免当前环境中 esbuild 子进程管道不可用的问题。标准环境也可用 `npm run dev/build/preview`。

详细说明：

- [第1阶段实现、数据模型、迁移与回滚](docs/PHASE1.md)
- [接口契约](docs/API.md)
- [架构、技术难点与面试讲解](docs/ARCHITECTURE.md)
- [验证记录](docs/VERIFICATION.md)

## 数据规则

第5阶段已加入[政策知识库与 RAG 演示问答](docs/PHASE5.md)，入口为工作台“差旅政策知识库”。管理员上传 UTF-8 TXT/Markdown、配置规则并显式发布，员工查看带版本/段落引用的问答与方案违规原因。[知识库接口](docs/KNOWLEDGE_API.md)与[演示制度](scripts/fixtures/travel-policy-demo.md)可直接用于验收。模型继续 DEMO：本地哈希向量检索与原文摘录，不调用真实模型或 Milvus。

以下为本演示自行设定的基础规则，非真实企业制度：支持杭州、上海、北京、广州、深圳、成都、南京；行程跨度最多 14 天；未配置组织制度时酒店最高 400 元/晚、高铁二等座；报销总额不超过申请预算。第5阶段支持按制度版本配置酒店、席别和预算上限，选择及提交时后端再次校验，提交成功保留当时依据。费用允许提前录入行程日期内，用于当天演示闭环。财务审核完成不等于打款。

金额从接口到数据库使用人民币分 `long`，页面按元展示。申请版本每次变更递增，旧页面提交收到 409。审批后的修改清空方案和审批快照，必须重新规划审批。预订成功或结果未知后禁止修改申请。
