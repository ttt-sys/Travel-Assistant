# 分项预订与凭证接口

所有接口位于 `/api/trips/{id}`，通过 Authorization: Bearer 会话认证，资源范围与差旅详情一致。
金额单位人民币分，供应商报价时间为 epoch 毫秒。客户端不能指定租户、订单状态、订单键或审批快照。

| 方法 / 路径 | 契约 |
|---|---|
| GET /fulfillment | `{task:null}` 或当前方案批次任务；返回状态、方案快照、分项报价/订单、执行事件 |
| POST /fulfillment | 员工，`{version,mode}`；SUBMITTED/APPROVED且未预订；显式授权后等待审批。重复请求返回原任务 |
| POST /fulfillment/retry | 经理，MANUAL_REQUIRED时重试；有分项时仅查询/撤销，核价前失败时重新核价 |
| GET /attachments | 可见申请的凭证元数据列表，不含内容 |
| POST /attachments | multipart：`receiptNo` 和 `file`；本人可编辑报销阶段，返回元数据 |
| GET /attachments/{attachmentId} | 授权下载二进制；无公开 URL，不接受查询串令牌 |
| DELETE /attachments/{attachmentId} | 本人可编辑报销阶段，返回 `{success:true}` |

mode: NORMAL / RESPONSE_LOST / HOTEL_SOLD_OUT / CANCEL_FAILURE / PRICE_CHANGED / QUOTE_EXPIRED。

任务状态：WAITING_APPROVAL → QUOTING → BOOKING → SUCCEEDED；部分失败进入 COMPENSATING → COMPENSATED，异常需要人工时 MANUAL_REQUIRED；核价可结束为 PRICE_CHANGED / EXPIRED，审批失效为 CANCELLED。

分项状态：PENDING、SENDING、UNKNOWN、CONFIRMED、REJECTED、CANCEL_UNKNOWN、CANCELLED、SKIPPED。
报价字段：quoteId、offerId、kind、amountCents、expiresAtMs、available；分项字段包括固定key、status、orderNo和quote。

凭证元数据：id、receiptNo、fileName、contentType、sizeBytes、createdAtMs。
主要错误：401会话无效；403角色错误；404无权/不存在；409旧版本/不支持的状态/旧预订入口被新任务保护；413文件过大；415文件类型；422票据关联或数量校验失败。
上传时凭证及审计会递增申请version；后续报销提交前读取最新申请，避免覆盖并发更新。

兼容说明：原 `/booking` 和 `/booking/reconcile` 保留以读取/验证前3阶段历史流程。
新Vue工作流使用 `/fulfillment`；一旦同批次创建分项任务，原 `/booking` 返回409，不能绕过审批等待或重建总订单。

独立供应商的本机协议：POST /quotes、/orders/create、/orders/query、/orders/cancel。由后端适配器调用，不作为前端公共API；没有回调入口，因此不接受模型或外部伪造回调推进审批。
