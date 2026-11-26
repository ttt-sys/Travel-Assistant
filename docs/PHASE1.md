# 第1阶段：数据、权限与开发环境

本阶段把已有闭环升级为可验证的多组织 Java + Vue 项目。审批与模拟预订规则保持原有行为，组织是一家公司的数据隔离边界。

## 已实现

- MySQL 8.0.42 开发配置、Connector/J 9.5.0、Flyway MySQL 模块；默认轻量模式仍支持 H2。
- Windows 独立 MySQL 实例：13306 端口、项目内数据目录、随机本地凭据，开发库与测试库使用不同账号和权限。
- 关系表承载申请、方案批次、审批、预订、费用明细和审计；JSON只保留模型规划信息与报价快照。
- 两个演示组织、部门、四类角色；资源隔离在服务端SQL中执行。
- Vue组织选择、登录后组织/部门提示、只读组织目录；管理员只能查看自己组织成员，不获得审批权限。
- 原H2数据库停机备份、V1导出、空MySQL导入、V2/V3/V4升级及回滚方法。
- Redis与S3对象存储的Compose开发配置；尚未接入业务，不声称已实现缓存、上传或附件隔离。

## 权限矩阵

| 身份 | 可读申请/审计/方案历史 | 可执行操作 |
| --- | --- | --- |
| 员工 | 本组织本人申请 | 创建、规划、修改、提交、模拟预订、报销 |
| 经理 | 本组织本部门申请 | 经理审批 |
| 财务 | 本组织全部申请 | 报销审核 |
| 组织管理员 | 无差旅读取权限 | 本组织部门、成员、角色范围只读查询 |

该范围是本实践项目的演示规则。没有跨组织超级管理员，也没有通过请求体或自定义Header选择授权身份。历史V1事件只保存了操作人名称，迁移后actorId保留null；新增事件记录服务端用户ID。

账号仍采用全局唯一用户名以保留V1兼容性。第二组织使用employee_b、manager_b、finance_b、admin_b；组织代码partner。第一组织demo沿用原四个账号并新增admin。密码均为本地演示密码Travel@2026。

## 数据表与约束

| 表 | 职责和约束 |
| --- | --- |
| organization / department | 组织、部门，部门具有组织复合唯一键 |
| app_user / auth_session | 用户组织/部门外键；令牌摘要和8小时有效期 |
| travel_application | 申请字段、状态、版本、当前方案批次，组织+用户/部门复合外键 |
| itinerary_plan | 组织+申请+批次+方案ID主键；不可覆盖的报价快照 |
| approval_record | 行程/报销审核决定、意见、操作人和申请版本 |
| travel_booking | 申请对应的本地预订状态，区分UNKNOWN和CONFIRMED |
| booking_supplier_order | 模拟供应商事实；组织+申请唯一，查询恢复原订单 |
| expense_claim / expense_claim_line | 报销总额及明细；组织内票据编号唯一 |
| audit_event | 组织/申请/顺序号，追加操作记录，和业务写入共用事务 |

旧trip/supplier_order/expense_receipt仅保留升级前归档，不再被在线业务读写。V1 H2脚本未修改，MySQL使用独立等价V1。V2新建关系结构，V3每批50条迁移旧JSON；损坏数据会使迁移失败，不能静默跳过。V4按旧供应商订单自身时间修正迁移时间，不借用申请更新时间。历史只保留V1中实际存在的最后方案快照，批次采用导入时申请版本，并非补造此前的生成历史。

新关系表时间点使用UTC epoch毫秒，接口返回ISO UTC时间；行程日期是本地日期；金额是人民币分。费用表保存当前明细，历次审核决定及操作记录保留；尚未实现每次报销明细的独立历史版本。

申请列表最多50条；当前采用有界子表查询组装响应，未做大数据量性能优化，不声称高并发指标。

## 启动和验证

在D:\ccproject\travel-copilot执行：

~~~powershell
# 默认沿用上次成功运行模式；当前交付为MySQL
powershell -File scripts/start.ps1

# 切换到MySQL（使用已有mysql.exe旁的mysqld.exe，独立数据目录）
powershell -File scripts/stop.ps1
powershell -File scripts/start.ps1 -Database MySQL

# 轻量H2模式，两种数据库后续写入互不自动同步
powershell -File scripts/stop.ps1
powershell -File scripts/start.ps1 -Database Demo

# H2测试、Java打包、Vue类型检查和构建
powershell -File scripts/stop.ps1
powershell -File scripts/build.ps1

# MySQL测试，限定独立travel_copilot_test库；不会清空开发演示库
powershell -File scripts/test-mysql.ps1

# 创建一张第二组织的完整验收单（该脚本会新增演示数据）
node scripts/verify-workflow.mjs
# 只验证上次验收单重启后仍存在，不新增申请
node scripts/verify-workflow.mjs --verify-existing

# 停止应用，同时正常关闭本项目拥有的MySQL进程
powershell -File scripts/stop.ps1 -IncludeDatabase
~~~

测试报告位于backend/target/surefire-reports；本次H2报告还保留在.run/reports-h2，MySQL在.run/reports-mysql。

## 数据迁移与回滚

本次备份目录：.backups/phase1-baseline-20261125。
包含升级前H2数据目录、旧可运行JAR、源文件压缩包、README和pom，以及legacy-bundle.json。
其中导出文件包含本地账户密码摘要，不含会话令牌，属于私有备份，不应提交或分享。

本次实际从该V1备份导出4个账号、3张申请、3个模拟订单和2条票据，导入空MySQL库后启动完成升级。申请ID、状态、版本、费用和审计保留。两个库均可查看原3张单。

离线迁移入口（只支持V1，运行前停掉源服务）：

~~~powershell
$env:TRANSFER_DB_URL='jdbc:h2:file:D:/ccproject/travel-copilot/.backups/phase1-baseline-20261125/data/travel;MODE=MySQL;IFEXISTS=TRUE;ACCESS_MODE_DATA=r'
$env:TRANSFER_DB_USERNAME='sa'
$env:TRANSFER_DB_PASSWORD=''
.tools/jdk21/bin/java.exe -jar backend/target/travel-copilot-0.1.0.jar legacy-export .backups/另一个未存在的导出文件.json
~~~

导入时改为目标MySQL的TRANSFER_DB_URL、TRANSFER_DB_USERNAME、TRANSFER_DB_PASSWORD，再执行legacy-import。目标必须是空库或空的V1库，不能导入已升级的活动库；已完成本次导入，不要重复执行。导出最多每表10000条，导入文件最多50MiB；更大数据需另做批量迁移。

升级后备份：H2须先停止应用再复制backend/data完整目录；MySQL使用mysqldump --single-transaction --no-tablespaces --set-gtid-purged=OFF，连接凭据放私有defaults-file，目标仅travel_copilot。不要复制正在写入的MySQL数据目录。

回滚方法：停止应用，先保留当前数据库备份；将升级前的H2 data与旧JAR复制到新的恢复目录，从恢复目录启动旧JAR。先验证3张旧单再决定切换入口。不要拿旧JAR直接连接V4库，也不要删除Flyway历史伪造回滚。旧备份只能恢复升级前数据，升级后的新增业务不会自动合并回旧版。

## Redis与对象存储

infra/compose.yml包含Redis和对象存储服务；MySQL容器是可选database profile，与Windows独立实例共用13306，因此不能同时启动。

~~~powershell
Copy-Item infra/.env.example infra/.env
# 填写随机本地密码后：
docker compose --env-file infra/.env -f infra/compose.yml up -d --build redis object-storage
docker compose --env-file infra/.env -f infra/compose.yml ps
# 如使用容器MySQL，先停止本地13306实例：
docker compose --env-file infra/.env -f infra/compose.yml --profile database up -d mysql
~~~

Redis监听本机16379；对象存储API19000、控制台19001，使用命名卷保留数据。
配置未开启远程访问。不要使用down -v清除开发卷。

对象存储Dockerfile按[MinIO官方源码安装说明](https://github.com/minio/minio/blob/RELEASE.2025-10-15T17-29-55Z/README.md)从固定版本构建，保留AGPLv3说明；不依赖已撤下的旧公共二进制镜像。这台电脑未安装Docker，本次未运行或验证容器构建、Redis连通性及S3读写。业务暂不依赖它们；附件上传与访问隔离按原计划在后续阶段实现。

## 面试可展示的证据

1. 用partner账号访问demo申请和审计，服务端返回404；修改请求头和请求体不能更改授权组织。
2. 编辑已审批申请后，当前方案失效，但历史报价批次及审批记录仍保留。
3. 预订返回UNKNOWN时，查询恢复同一订单；并发提交只有一个供应商记录。
4. 同组织重复票据409并回滚申请版本和审计；两个组织的相同票据号不互相干扰。
5. 重启应用和MySQL后，已完成单仍为816元、11条审计记录。
6. Vue演示组织切换、角色入口、成员目录和业务详情，说明前端隐藏按钮与服务端授权各自的职责。

这仍是个人实践项目。本阶段未完成Agent编排、RAG、MCP、真实出票、生产部署或压测，不应照搬参考简历中的指标和经历。
