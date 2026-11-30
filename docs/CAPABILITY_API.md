# Skill / MCP API

全部路径前缀`/api`，Bearer为当前登录会话。组织、员工、申请范围在服务端校验；JSON未知字段拒绝。未登录401、角色不符403、不可见资源404，业务错误返回`{code,message,traceId}`（traceId按错误类型提供）。

| 方法 | 路径 | 权限及契约 |
|---|---|---|
| GET | `/capabilities` | 已登录；返回skills清单、当前组织settings、本人calls（管理员为本组织），最近50条 |
| PUT | `/capabilities/{id}` | ADMIN；`{"enabled":false,"revision":0}`；返回新Setting，版本递增 |
| GET | `/skills/{id}/context` | EMPLOYEE，能力已启用；返回`{manifest,instructions}`，只加载指定Skill |
| POST | `/capabilities/mcp/{namespace}/probe` | ADMIN/EMPLOYEE；无业务参数；返回通过白名单校验的工具定义 |
| POST | `/trips/{tripId}/skills/{id}/call` | EMPLOYEE本人申请；`{"version":0,"tool":"weather.forecast"}`，只读 |

能力ID固定`skill.rail/skill.flight/skill.hotel/skill.map/mcp.weather/mcp.policy`；Skill路径ID为`rail/flight/hotel/map`；MCP命名空间为`weather/policy`。Setting为`{id,enabled,revision}`。不可传自定义URL、命令、令牌、组织或用户ID。

允许的辅助工具组合：map下`map.route`、`weather.forecast`；hotel下`policy.search`。后者必填`question`，2–500字符。申请version必填非负，过期409 STALE_VERSION。其他清单工具供持久化任务内部使用，不开放任意函数执行端点。

天气响应示例（明确为模拟）：

```json
{"mode":"DEMO","city":"上海","date":"2027-01-01","condition":"演示多云","minCelsius":13,"maxCelsius":21}
```

制度响应：`{mode:"DEMO",status:"FOUND"|"NO_EVIDENCE",notice,citations:[{documentId,title,version,paragraph,quote,score}]}`。引用原文从Java授权语料中重新读取，不信任MCP返回文本。地图响应含origin、destination、straightLineKilometers、mode、notice，不代表实际道路路线。

调用记录：id、tripId（探测可空）、capabilityId、operation、status（RUNNING/SUCCEEDED/FAILED）、errorCode、startedAtMs、elapsedMs（未结束可空）。没有参数和响应原文；规划任务步骤仍在原任务API中查询。

| 状态 | 错误码 | 恢复方式 |
|---|---|---|
| 409 | STALE_VERSION | 刷新申请/能力配置后重新操作 |
| 409 | CAPABILITY_DISABLED / CAPABILITY_CHANGED | 管理员确认配置后，显式重试查询/恢复任务 |
| 409 | POLICY_STALE | 制度调用期间变更，重新查询 |
| 422 | TOOL_NOT_ALLOWED / MCP_CORPUS_LIMIT / ROUTE_UNSUPPORTED | 使用允许的工具或缩小已发布制度范围；地图支持七个演示城市 |
| 502 | MCP_PROTOCOL / MCP_TOOL_REJECTED / MCP_RESULT_INVALID / MCP_TOOL_FAILED | 检查独立服务协议、工具清单和结构；不采纳结果 |
| 503 | MCP_NOT_CONFIGURED / MCP_UNAVAILABLE | 检查本机启动参数、服务令牌和进程；恢复后显式重试 |

创建规划任务增加可选`transportSkill:"rail"|"flight"`，缺省rail；同一requestId改变交通类型409 IDEMPOTENCY_CONFLICT，同一申请版本另一交通类型409 SKILL_CONFLICT。已有RunView结构不变，交通类型从候选报价展示。详见[AGENT_API.md](AGENT_API.md)。
