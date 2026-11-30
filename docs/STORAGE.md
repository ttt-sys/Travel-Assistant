# 第7阶段存储实现与恢复

本阶段接入 Redis 上下文缓存，以及 LOCAL / MinIO S3 私有工具结果对象。模型仍为 DEMO；这不是模型质量或生产容量测试。

## 缓存

- 使用 Spring Data Redis / Lettuce，版本由现有 Spring Boot 3.5.8 BOM 管理。应用先读取数据库并鉴权，再访问缓存；没有缓存权限、审批、偏好、库存或副作用。
- 键为 `travel:context:v1:` 加组织、用户、会话ID、版本的SHA-256。值是最多10个完整轮次、6000字符的历史窗口，30秒TTL；超过64000字符的序列化值不写Redis。
- 读取时核对窗口确实是当前授权会话的完整历史后缀，核对字符数、轮数和固定摘要，拒绝损坏缓存。版本变化使用新键，旧项自然过期。
- 连接/命令超时300ms。连接失败、反序列化失败或内容不符时退回原128条本地缓存，并冷却5秒；日志只报告降级，不打印凭据或聊天。进程内诊断计数供测试使用，没有公开跨组织统计接口。
- 本机独立Redis监听127.0.0.1:16379、随机口令、64MiB上限、allkeys-lru，不持久化普通缓存。Redis重启不丢业务事实。

## 大结果对象

- 结果默认不超过4096 UTF-8字节时内联，超过时外置；可配置范围256–65536，单结果最大2MiB。拒绝超限，不截断JSON或伪造空结果。
- 内部引用包含格式版本、存储类型、对象键、SHA-256及字节数；对象键绑定组织、员工、任务和工具。复制其他任务/用户的引用也无法读取；正文读取后再次验证大小与摘要。
- `agent_run.snapshot_json.results` 和 `agent_step.result_json` 保存引用。正式候选方案仍作为业务结构保存在任务/申请中，不能把此实现描述为数据库完全没有候选明细。
- LOCAL使用后端私有`data/tool-results`目录，临时文件原子发布并拒绝路径穿越和符号链接；不映射静态URL。S3使用MinIO Java SDK 8.5.17，固定`us-east-1` region、每次请求3秒上限，无自动网络重试或重定向。非本机地址要求HTTPS。
- 默认桶须预建。`TOOL_RESULT_S3_CREATE_BUCKET=true`仅用于本地开发初始化；不设置公共桶策略、不产生公开下载链接。生产应使用仅有目标私有桶读写权限的凭据，本地脚本的随机管理凭据仅用于独立演示实例。
- 外部上传在工具执行线程、数据库事务外完成；读取历史对象也在任务行锁外。随后重新加锁核对租约、事件序号和截止时间，拒绝取消后或失效执行者的迟到结果。
- 对象上传失败不提交成功步骤。读取缺失/损坏对象会把仍待执行任务明确标为失败；成功检查点保留。修复存储后沿用原最多三次恢复额度，已成功工具不重跑。
- 旧的内联检查点原样兼容，不批量重写历史记录；读取对象存储由引用中的类型确定，切换默认写入类型不会改变旧引用。
- 上传成功但数据库回滚/租约失效可能留下未引用对象。内容寻址使相同作用域和内容的重复写复用键；本阶段不自动删除对象，不宣称跨存储原子提交。无引用对象清理和生产保留策略尚未实现，不能手工清空整个桶作为清理方案。

## 本机运行

首次初始化需要已存在的可信可执行程序：

```powershell
powershell -File scripts/storage-local.ps1 -Action start -RedisExecutable "D:\你的Redis目录\redis-server.exe" -MinioExecutable "D:\你的MinIO目录\minio.exe"
powershell -File scripts/start.ps1 -Database MySQL -WithStorage
```

配置保存在`.run/storage-local.json`，只有路径与随机本机凭据，不提交。Redis和MinIO的数据均在本项目`.tools`；脚本核对项目、PID、启动时间与完整可执行路径，不操作其他项目服务。

本机已构建的MinIO路径为`.tools/minio/minio.exe`，源码固定`RELEASE.2025-10-15T17-29-55Z`，使用项目内Go工具链构建；二进制、源码依赖缓存均不进入Git。没有安装Docker或改动全局Go环境。原有`infra/compose.yml`是另一种部署入口，本次不据此声称验证了Docker部署。

后续启用真实Redis/S3的启动和重启均带`-WithStorage`；省略时应用按环境变量或LOCAL默认值运行，不会自动猜测MinIO凭据。若已有S3引用而未配置S3，相关结果读取会503，恢复原配置即可，不能当作没有结果。

```powershell
# 停止应用以及本项目存储；保留数据
powershell -File scripts/stop.ps1 -IncludeStorage
# 重启并继续使用Redis与MinIO
powershell -File scripts/start.ps1 -Database MySQL -WithStorage
# 真实外部存储契约验收（默认JUnit测试不包含这个IT）
powershell -File scripts/test-storage.ps1
node scripts/verify-storage.mjs
node scripts/verify-storage.mjs --verify-existing
# 仅在主动停止项目存储后执行故障断言，恢复后重新运行--verify-existing
node scripts/verify-storage.mjs --verify-unavailable
```

## 接口

`GET /api/agent-runs/{id}/results/{toolName}`：Bearer认证，只允许本人所属组织的员工任务。先校验身份、任务归属，再读取对应成功结果；返回该工具原始JSON，`Cache-Control: no-store`。例如`get_application`返回原有申请摘要，`calculate_budget`返回`plans`等原有工具字段；不返回对象路径和存储凭据。

- 401：未认证。
- 403：经理、财务等非员工角色。
- 404 `NOT_FOUND`：任务不可见、工具结果尚未完成或不存在。
- 409 `TOOL_RESULT_CORRUPT`：引用作用域、摘要、字节数或JSON损坏。
- 503 `TOOL_RESULT_STORAGE`：依赖不可用、对象缺失或历史引用所需的存储未配置。
- 422 `TOOL_RESULT_TOO_LARGE`：工具结果超过2MiB；通过任务失败状态报告，不能写为成功。

任务列表、详情、SSE仍只展示原有白名单摘要和候选业务结构。没有新增未经授权的原文列表或公开对象访问入口。

## 备份与回滚

开发前备份：`.backups/phase7-storage-20261130/`包含源码归档与MySQL导出。本次没有新增迁移或修改V1–V10。

运行后应配套备份MySQL、`.tools/minio-data`、LOCAL对象目录和安全保存的本机存储配置。Redis只存可重建缓存，可丢弃。仅恢复数据库而丢弃对象会让引用读取失败，不能声称数据库备份已覆盖所有任务数据。

应用回滚到旧版前，必须把外置结果验证后回填为旧内联格式，或者恢复该功能启用前的配套备份；旧版不认识`$toolResult`。本次保留数据，不执行破坏性回滚。

技术依据：[Spring Data Redis 3.5连接配置](https://docs.spring.io/spring-data/data-redis/reference/3.5/redis/drivers.html)、[MinIO Java 8.5.17](https://github.com/minio/minio-java/releases/tag/8.5.17)、[MinIO固定版本源码与AGPLv3说明](https://github.com/minio/minio/tree/RELEASE.2025-10-15T17-29-55Z)。真实验收结果见`VERIFICATION.md`，未测量生产吞吐或真实模型Token节省。
