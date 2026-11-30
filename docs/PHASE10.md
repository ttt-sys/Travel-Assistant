# 第10阶段：独立报销 Agent 与 A2A 协作

## 业务范围

员工或财务在申请的「预订与费用」中发起报销核对。主助手的“核对报销材料”意图在配置独立服务后也走同一委派链路。独立 Java 服务检查已保存的费用、预算和凭证关联，返回结构化建议及可下载的 JSON 结果。它不批准报销、不打款、不读取原始票据图片，也不声称具备 OCR 或票据验真能力。

主助手与报销助手均继续使用 DEMO 规则，不调用外部模型。未配置 A2A 时主助手保留原有本地报销建议；配置后通信失败会明确失败，不静默回退为本地“成功”。

## 实现与取舍

```mermaid
sequenceDiagram
    participant V as Vue 工作台
    participant J as 主 Java 服务
    participant M as 主业务数据库
    participant A as 独立 Java 报销 Agent
    participant H as 独立 H2 任务库
    V->>J: 申请ID、版本、请求键
    J->>M: 鉴权、冻结最小快照、创建本地回执
    J-->>V: 本地任务ID
    J->>A: 发现 AgentCard
    J->>A: message/send + 服务认证 + 签名委派
    A->>H: 按组织/用户/messageId幂等创建任务
    A-->>J: 远程 taskId
    J->>M: 保存远程关联与状态
    A->>H: 核对并保存 Artifact
    J->>A: tasks/get
    A-->>J: 任务状态 + 内联结果文件
    J->>M: 校验身份、金额和建议引用后保存结果
    V->>J: 查询进度 / 下载结果
```

- **协议**：依据 [A2A 0.3.0 官方规范](https://a2a-protocol.org/v0.3.0/specification/)实现 JSON-RPC 非阻塞轮询子集，包含 AgentCard、`message/send`、`tasks/get`、`tasks/cancel`、Task/Artifact。显式锁定 0.3.0，不标为最新协议；未引入官方 SDK，未做第三方 Agent 的通用兼容认证。未实现流式输出、推送、任务追加消息和 OAuth。能力卡如实声明不支持的能力。
- **跨服务身份**：固定本机端点、Bearer 服务令牌，加自定义 `urn:travel-copilot:delegation:v1` 必需扩展。HMAC 绑定组织、用户、时间戳和完整请求体，60 秒有效。身份从主服务登录态读取，前端不能提交。独立库按组织和用户共同查询任务。
- **数据最小化**：只发送申请ID/版本、已确认预订标记、预算、费用分类/金额及凭证摘要。凭证摘要带每次本地任务的盐，不发送原票据号、用途、员工姓名、附件路径或文件内容。财务可以核对本组织申请，但每人的委派记录和产物仅本人可见。
- **持久化与恢复**：主库 V13 保存本地任务、冻结快照、远程ID、状态、重试次数和结果。独立服务使用自己的文件 H2 库，不依赖主库。`messageId` 固定为本地任务ID；相同授权范围和相同输入重放原回执，不重新创建任务。不同内容使用同一键返回协议错误。完成后的重放是本项目的幂等回执语义，不是终态任务续跑。
- **响应丢失**：没有收到远程ID时，恢复时重发相同 `messageId`；已经取得远程ID时只查询原任务。主服务用 revision 条件更新隔离迟到响应，30秒租约可被新进程接管。独立核对是无外部副作用的纯计算，崩溃后可能重算，但不会新增业务单据或同键任务。
- **执行边界**：单独工作线程不占用规划/审批调度线程；网络操作在业务事务外，每次HTTP最多3秒，等待预算90秒，通信中断或认证失败进入 `WAITING_RETRY`，最多手动恢复3次。本机低频调用不保留空闲HTTP连接，不自动重放失败请求。每人最多3个活跃本地任务，独立服务最多100个待处理任务。请求32KiB、响应64KiB、文件Base64文本32KiB；不跟随重定向，不下载 Artifact URI。
- **结果校验**：主服务重新核对申请ID/版本、金额合计、凭证数、建议代码与行号。结果只形成建议，核心财务审核仍走原身份、状态和版本检查。取消先持久化意图；远端如果已完成，本地停止采用结果，不能承诺撤回已经发生的计算。
- **主子任务**：协作节点保存 `remoteRunId`，报销页展示本地/远程ID和远程状态。协作被取消时同步保存子任务取消意图。远端断线导致主协作失败后，恢复原报销子任务不会改写主协作已失败的历史记录；结果在报销页继续查看。

## 启动

```powershell
# 项目根目录；升级前备份业务库、对象文件和独立Agent数据
powershell -File scripts/stop.ps1 -IncludeA2a
powershell -File scripts/build.ps1
powershell -File scripts/start.ps1 -Database MySQL -WithStorage -WithMcp -WithA2a
```

独立服务监听 `127.0.0.1:8101`。首次启动在 `.run/a2a-local.json` 生成随机服务令牌、签名密钥和独立库密码，不在控制台输出、不提交。主服务启动进程通过 `-WithA2a` 加载令牌；独立进程仅继承运行环境白名单和自己的凭据。`.env.example` 不自动加载。更改凭据后需协调重启两个服务；已有H2库的密码不能仅靠修改配置文件轮换，应执行数据库密码迁移。

`scripts/a2a-local.ps1 -Action start / stop / env` 可分别管理独立服务。正常停止应用不停止它；`stop.ps1 -IncludeA2a` 一并停止。脚本检查端口及进程归属，不终止未知程序。更新独立JAR之前需停止独立服务。

独立数据在 `expense-agent/data`，与 `.run/a2a-local.json` 一起做受保护的本机备份。只备份主库不足以恢复远程任务；若远程库被清除，原ID查询会明确失败。本阶段为单机开发部署，未提供跨主机TLS、集中密钥管理、数据库集群或生产环境安全隔离；不同进程不等于容器沙箱。

## 复现验证

`build.ps1` 包含独立服务协议测试、主服务H2测试和Vue构建；`test-mysql.ps1` 验证主业务持久化。故障注入测试只替换远程边界，不代替下列实际双进程联调。

```powershell
# 需要第8阶段验收记录中的已归档申请；只增加核对记录，不修改订单/报销
node scripts/verify-a2a.mjs

# 暂停独立执行器，先取得真实远程回执
powershell -File scripts/a2a-local.ps1 -Action stop
powershell -File scripts/a2a-local.ps1 -Action start -PauseWorker
node scripts/verify-a2a.mjs --prepare-pending

# 真实停止远端，主服务保留原回执并报告通信中断
powershell -File scripts/a2a-local.ps1 -Action stop
node scripts/verify-a2a.mjs --assert-offline

# 重启并恢复原任务，不生成新的远程任务
powershell -File scripts/a2a-local.ps1 -Action start
node scripts/verify-a2a.mjs --resume

# 两个Java进程重启后检查ID、关联、结果字节及原业务版本
powershell -File scripts/stop.ps1 -IncludeA2a
powershell -File scripts/start.ps1 -Database MySQL -WithStorage -WithMcp -WithA2a
node scripts/verify-a2a.mjs --verify-existing

# 低频调用空闲连接回归：不在间隔内调用其他A2A操作
node scripts/verify-a2a.mjs --probe-idle
```

实际结果记录见 [VERIFICATION.md](VERIFICATION.md)，接口契约见 [A2A_API.md](A2A_API.md)。第9阶段真实容器隔离依照用户要求继续待环境配置，不由本阶段双Java进程测试替代；后续第11阶段是完整工作台与运行治理，第12阶段是评测、交付和面试材料。

## 面试讲解

“我把报销核对拆成独立 Java 服务，通过 A2A 的能力卡和任务协议调用。难点是请求超时后不知道远端有没有接单。我把本地任务ID用作固定消息键，两边都持久化：没拿到回执就用同键查回，有回执就轮询原任务。组织和用户由主服务签名，远程服务只拿最小费用快照。它给建议，正式报销审批仍由核心系统和财务角色完成。我实际停过远程进程并恢复，验证原任务ID和结果不变。”
