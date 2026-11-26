# 知识库接口（第5阶段）

所有接口使用 `Authorization: Bearer <token>`。组织和身份仅来自会话。不存在与不可见资源统一 404；普通用户访问管理动作 403；未登录 401。日期是 ISO `yyyy-MM-dd`，金额为人民币分，时间戳为 UTC 毫秒。

| 方法与路径 | 输入 | 返回/权限 |
|---|---|---|
| GET `/api/knowledge/documents` | 无 | 最多50份可见制度；管理员含草稿，其他角色只见发布文档 |
| GET `/api/knowledge/documents/{id}` | 文档ID | `{document,versions}`；管理员全部内容版本，其他角色仅当前发布版本 |
| POST `/api/knowledge/documents` | multipart：`metadata` 为 application/json，`file` 为 TXT/MD | 已索引未发布版本；ADMIN |
| POST `/api/knowledge/documents/{id}/versions` | 同上，revision 为当前管理版本 | 新不可变内容版本；ADMIN |
| POST `/api/knowledge/documents/{id}/publish` | `{revision,version}` | 原子切换发布指针，返回 Document；ADMIN |
| POST `/api/knowledge/documents/{id}/withdraw` | `{version: 当前revision}` | 清空发布指针，返回 Document；ADMIN；沿用 VersionInput 字段名 |
| GET `/api/knowledge/documents/{id}/audit` | 无 | 最近100条发布/撤回/索引记录；ADMIN |
| GET `/api/knowledge/documents/{id}/versions/{version}/file` | 无 | 原字节，附件下载、no-store、nosniff；每次检查权限 |
| POST `/api/knowledge/questions` | `{question,asOf}` | Answer 快照，保存本人问答；问题2–500字符 |
| GET `/api/knowledge/questions/{id}` | 问答ID | 仅本人；语料指纹变化返回 STALE 并隐藏旧内容 |
| GET `/api/knowledge/trips/{id}/check` | 差旅ID | `{locked,evaluations:[{planId,evaluation}]}`；沿用申请资源权限 |

上传 metadata：

```json
{"title":"差旅管理制度","departmentId":null,"effectiveFrom":"2026-11-26","effectiveTo":"2027-12-31","revision":0,"rules":{"hotelLimitCents":30000,"maxTripBudgetCents":500000,"railClass":"SECOND_CLASS"}}
```

标题必填最多100字符；部门可空（组织全员），非空必须属于本组织。规则对象必填，各规则值可空；金额100–10000000分；railClass仅 `SECOND_CLASS` / `FIRST_CLASS`。日期必填，结束不早于开始。新文件 revision=0，新版本使用 Document.revision；不得更改原文档标题与部门。文件限制见 PHASE5.md。原文对应段须含金额如 `300元`，格式不符返回 `POLICY_RULE_EVIDENCE`。

Document 字段：id/title/departmentId/revision/latestVersion/publishedVersion（可空）。Version 包含 version/fileName/contentHash/effectiveFrom/effectiveTo/rules/chunkCount/createdAtMs。

问答成功示意（引用必须来自真实上传内容）：

```json
{"id":"问答UUID","question":"酒店每晚限额是多少","asOf":"2026-11-26","status":"ANSWERED","mode":"DEMO","answer":"根据当前可见且在查询日期生效的制度，找到以下原文依据：\n[1] 酒店每晚不超过300元。","citations":[{"documentId":"文档UUID","title":"差旅管理制度","version":1,"paragraph":1,"quote":"酒店每晚不超过300元。","score":0.42}],"createdAtMs":1795651200000,"corpusFingerprint":"可见版本集合的SHA-256"}
```

`score` 是演示检索排序分，不是回答置信度。状态为 ANSWERED/NO_EVIDENCE/CONFLICT/STALE，后两种不表示可自动办理。无依据与失效引用返回空 citations；冲突列出相关文档依据。快照读取不回退到旧发布版本。

Evaluation 包含 compliant、violations（明确违规原因）、sources（版本/段落引用）。locked=true 为提交时冻结依据；第5阶段前提交的历史申请没有冻结记录时 evaluations=[]，不伪造历史证据。

典型错误：400 INVALID_INPUT/POLICY_ENCODING/POLICY_FILE/POLICY_TEXT/POLICY_DATES/POLICY_SCOPE/POLICY_RULE_EVIDENCE；413 POLICY_SIZE；409 STALE_VERSION/POLICY_LIMIT；选择或提交不符合差标时422 POLICY_VIOLATION。统一 JSON 格式 `{"code":"STALE_VERSION","message":"制度已更新，请刷新后重试"}`。无外部模型请求、无token费用、无生产ANN性能承诺。
