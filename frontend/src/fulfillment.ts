export type FulfillmentState =
  | 'WAITING_APPROVAL'
  | 'QUOTING'
  | 'BOOKING'
  | 'COMPENSATING'
  | 'MANUAL_REQUIRED'
  | 'SUCCEEDED'
  | 'COMPENSATED'
  | 'PRICE_CHANGED'
  | 'EXPIRED'
  | 'CANCELLED'
export interface Fulfillment {
  id: string
  status: FulfillmentState
  message: string
  planRevision: number
  items: {
    key: string
    status: string
    orderNo: string | null
    quote: {
      offerId: string
      kind: string
      amountCents: number
      quoteId: string
      expiresAtMs: number
      available: number
    }
  }[]
  events: { sequence: number; atMs: number; message: string }[]
}
export const fulfillmentNames: Record<FulfillmentState, string> = {
  WAITING_APPROVAL: '等待经理审批',
  QUOTING: '正在核对供应商报价',
  BOOKING: '正在分项预订',
  COMPENSATING: '正在撤销已成功项',
  MANUAL_REQUIRED: '需要经理处理',
  SUCCEEDED: '全部预订成功',
  COMPENSATED: '预订失败，已完成补偿',
  PRICE_CHANGED: '价格变化，需要重新审批',
  EXPIRED: '报价失效，需要重新规划',
  CANCELLED: '原预订授权已失效',
}
export const itemNames: Record<string, string> = {
  PENDING: '待执行',
  SENDING: '下单结果待确认',
  UNKNOWN: '正在查询原订单',
  CONFIRMED: '预订成功',
  REJECTED: '供应商拒绝',
  CANCEL_UNKNOWN: '撤销结果待确认',
  CANCELLED: '已撤销',
  SKIPPED: '未执行',
}
export interface Attachment {
  id: string
  receiptNo: string
  fileName: string
  contentType: string
  sizeBytes: number
}

/** 展示供应商动作的业务含义；服务端审计中的原始值仍保留，界面不要求用户理解内部状态码。 */
export function fulfillmentMessage(message: string): string {
  const names: Record<string, string> = {
    quotes: '核价',
    create: '预订',
    query: '查询订单',
    cancel: '撤销',
    CONFIRMED: '预订成功',
    REJECTED: '供应商拒绝',
    NOT_FOUND: '未查到订单',
    CANCELLED: '已撤销',
    CANCEL_REJECTED: '撤销被拒绝',
  }
  return message
    .replace(/rail-(?:out-[012]|[012]-out)/g, '去程交通')
    .replace(/rail-(?:back-[012]|[012]-back)/g, '返程交通')
    .replace(/hotel-[012]/g, '酒店住宿')
    .replace(
      /\b(quotes|create|query|cancel|CONFIRMED|REJECTED|NOT_FOUND|CANCELLED|CANCEL_REJECTED)\b/g,
      (value) => names[value] || value,
    )
}
