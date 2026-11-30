# 第9阶段：受控报表沙箱与私有产物

本阶段按用户确认的“先完成代码，容器环境稍后配置”交付。模型继续 DEMO。任务、报表模板、容器适配、Vue 面板与验收脚本已实现；本机尚无 Docker/Podman/WSL，真实容器隔离和 Java→容器→下载闭环仍待验收，不能据此宣称原计划第9阶段已全部验收。

## 功能与业务含义

员工申请详情新增“分析报表”页签：

- 预算方案对比：逐一比较当前候选方案金额与申请预算，各方案独立计算余额。
- 费用分类汇总：将已登记费用按分类汇总，再按分类顺序累计扣减预算。负余额表示已超预算；不是财务核准金额。
- 展示最近50条任务、创建时间、申请版本、执行次数、失败原因。支持刷新恢复状态、取消生成、失败重试、表格预览和 CSV 下载。
- 仅员工本人可访问任务及产物，经理/财务不因审批身份获得这类辅助报表权限。申请、审批、预订、报销及原凭证都不被报表任务修改。

报表使用创建时的可信业务快照，后续编辑申请不会改变旧报表。重试仍使用旧快照；生成当前数据的报表应创建新任务。模型不能提交脚本、容器参数、文件路径或远端下载地址。

## 持久化与状态转换

V12新增 `analysis_task`，原有迁移不改。创建时对本人用户行加锁，限制每人最多5个 QUEUED/RUNNING 任务；`organization_id + owner_id + request_id` 唯一约束配合行锁保证幂等。同一个键用于不同申请/版本/模板返回409。

```text
QUEUED → RUNNING → SUCCEEDED → EXPIRED
           ↓
         FAILED → QUEUED（最多执行3次）
QUEUED / RUNNING → CANCELLED
```

独立调度线程认领任务，每个应用实例最多同时执行1个容器。数据库认领使用条件更新；容器执行在事务外。每次执行生成新的 UUID，租约60秒。完成回写必须同时匹配 RUNNING、执行标识、未过期租约，防止取消、重试和恢复后的迟到结果发布。

取消先落库再尝试移除容器；Docker 不可达时不能保证立即停止，但结果发布已经被阻止。worker 内部20秒守卫、Java25秒等待与3秒清理分别限制正常环境下的运行和等待；操作系统/Docker守护进程永久故障不属于硬实时保证。租约过期后任务标记 FAILED/SANDBOX_INTERRUPTED，用户可显式重试。QUEUED任务可在应用重启后继续认领，不声称恢复脚本中间指令。

## 容器与文件边界

独立 worker 是每个任务启动的 Linux 容器，镜像定义在 `sandbox/Dockerfile`；Java 通过本机 Docker CLI 管理生命周期，不另开放一个可执行任意代码的 HTTP 服务。固定模板是 `sandbox/report.mjs`，主线程守卫监督计算线程。宿主机不执行该 runner，也没有执行失败后切换宿主机的逻辑。

执行参数包含：非root UID65532、只读根目录、network=none、cap-drop=ALL、no-new-privileges、PID32、CPU0.5、内存/交换总量128MiB、单文件128KiB、CPU时间10秒、1MiB工作目录tmpfs。没有宿主目录、数据库凭据、Docker socket挂载。仅 `/work/report.json` 是固定输出路径，不接受路径参数；工作目录随容器移除。

stdin快照上限16KiB，stdout上限64KiB，最多30行；模板还校验整数金额范围和文本长度。JSON必须完整且无多余文档、未知字段；Java再次核对执行标识、行数、行顺序、标签、每项金额和余额公式。未经校验结果不能下载。stderr不进入用户响应或数据库。

这些参数依据 [Docker run 官方文档](https://docs.docker.com/reference/cli/docker/container/run/)配置，参数契约测试不等于内核隔离已经实测。镜像默认本机构建为 `travel-report-worker:1`，执行时禁止自动拉取；生产部署应固定经过验收的镜像摘要。运行 Docker 的控制进程本身需要受信任的 Docker 管理权限；本实现没有声称具备跨主机容器调度或不可信任意代码执行平台的安全保证。

## 产物与权限

当前产物是小型 JSON 报表，和任务状态同事务存入数据库 LONGTEXT，避免对象上传成功但任务回写失败造成孤立产物。不是 MinIO 文件上传，也不是通用文件管理器。CSV由已校验 JSON 按需生成，固定下载文件名、attachment、no-store、nosniff；文本列添加文本前缀并转义双引号，防止表格软件公式注入。

成功后保留7天；下载实时检查有效期，不依赖定时清理。每轮最多清理100条过期正文，任务元数据和输入快照保留用于解释历史。暂未提供业务历史的长期归档/清除策略，也未实现PDF、Excel二进制、任意脚本、上传文件交给模型读取或自动触发报表的Agent工具。

## 配置与验收

默认 `ANALYSIS_SANDBOX_ENABLED=false`，界面显示“沙箱尚未配置”，服务端创建返回503 SANDBOX_NOT_CONFIGURED且不入队。`configured=true`只代表开关已启用，不代表Docker健康；实际故障进入 FAILED 并展示错误。

容器环境就绪后，在项目根目录执行：

```powershell
docker build -t travel-report-worker:1 sandbox
node scripts/verify-sandbox.mjs
$env:ANALYSIS_SANDBOX_ENABLED='true'
$env:ANALYSIS_SANDBOX_IMAGE='travel-report-worker:1'
powershell -File scripts/stop.ps1
powershell -File scripts/start.ps1 -Database MySQL -WithStorage -WithMcp
node scripts/verify-analysis.mjs --container
```

`verify-sandbox.mjs`内所有故障探针都在受限容器执行，缺少Docker即失败退出。包含正常报表、非root、只读文件系统、越界写、外网阻断、socket缺失、文件/输出限额、死循环和内存超额；当前仅做语法检查，未执行这些探针。CPU/内存故障的具体终止原因还应结合Docker运行结果人工复核。

`verify-analysis.mjs --container`复用第8阶段本机验收记录指向的已完成申请，只创建两类报表，不修改订单。成功后在`.run/analysis-verification.json`保存报表证据；重启应用后执行 `node scripts/verify-analysis.mjs --verify-existing` 检查持久化。若换到新机器，先运行第8阶段的完整演示脚本建立记录，或调整验收脚本为本机已有单据。

当前无需Docker可运行：

```powershell
powershell -File scripts/build.ps1
powershell -File scripts/test-mysql.ps1
node --test sandbox/report.test.mjs
node scripts/verify-analysis.mjs
```

后端测试对容器执行接口使用测试替身，其余真实数据库与MockMvc接口覆盖成功/失败、金额篡改、幂等并发、并发认领、取消迟到结果、输入版本、原快照重试、租约恢复、服务实例重建、权限、CSV注入、过期清理。不能把测试替身成功写成真实容器执行成功。

升级前源码/本机业务库备份位于 `.backups/phase9-baseline-20261130/`，不提交仓库。回滚应用不要删除旧业务数据或修改既有Flyway校验值。详细实际执行结果见 [VERIFICATION.md](VERIFICATION.md)。

## 简历与面试可讲的贡献

当前可如实描述：设计独立于审批/预订链路的报表任务，使用幂等键、条件更新、执行标识和租约处理重复请求、取消与迟到结果；实现基于申请版本的快照分析、授权下载和产物过期清理，并完成H2/MySQL任务流程测试。

容器配置与实际验收完成前，应表述为“已实现Docker沙箱适配与安全参数、待环境联调”，不能写“已验证容器隔离”或编造吞吐量、生产用户、成本降低等指标。
