export type Role = 'EMPLOYEE' | 'MANAGER' | 'FINANCE' | 'ADMIN'
export type Status =
  | 'DRAFT'
  | 'SUBMITTED'
  | 'REJECTED'
  | 'APPROVED'
  | 'BOOKING_UNKNOWN'
  | 'BOOKING_FAILED'
  | 'BOOKED'
  | 'EXPENSE_SUBMITTED'
  | 'EXPENSE_REJECTED'
  | 'COMPLETED'
export interface Actor {
  id: string
  username: string
  name: string
  role: Role
  organizationId: string
  organizationCode: string
  organizationName: string
  departmentId: string
  departmentName: string
}
/** 所有传输金额为人民币分，输入框展示元后统一转换。 */
export interface TripInput {
  origin: string
  destination: string
  startDate: string
  endDate: string
  purpose: string
  budgetCents: number
  preferences: string
  meetingLocation?: string | null
  departurePeriod?: 'ANY' | 'MORNING' | 'AFTERNOON' | null
  pricePreference?: 'BALANCED' | 'LOWEST' | null
}
export interface Offer {
  id: string
  kind: string
  name: string
  detail: string
  unitCents: number
  quantity: number
  totalCents: number
}
export interface Plan {
  id: string
  title: string
  reason: string
  offers: Offer[]
  totalCents: number
  compliant: boolean
  violations: string[]
}
export interface ExpenseLine {
  category: string
  date: string
  receiptNo: string
  amountCents: number
  description: string
}
export interface Trip {
  id: string
  ownerId: string
  ownerName: string
  status: Status
  version: number
  createdAt: string
  updatedAt: string
  request: TripInput
  plans: Plan[]
  selectedPlanId: string | null
  approvedPlan: Plan | null
  planning: {
    mode: string
    status: string
    at: string
    error: string | null
    steps: string[]
  } | null
  booking: { orderNo: string | null; amountCents: number; status: string; mode: string } | null
  expense: { items: ExpenseLine[]; totalCents: number } | null
  events: { id: string; at: string; actor: string; action: string; detail: string }[]
}
export const statusNames: Record<Status, string> = {
  DRAFT: '待完善',
  SUBMITTED: '待经理审批',
  REJECTED: '申请已退回',
  APPROVED: '待预订',
  BOOKING_UNKNOWN: '预订待确认',
  BOOKING_FAILED: '预订失败，已补偿',
  BOOKED: '待报销',
  EXPENSE_SUBMITTED: '待财务审核',
  EXPENSE_REJECTED: '报销已退回',
  COMPLETED: '已完成',
}
export const roleNames: Record<Role, string> = {
  EMPLOYEE: '出行员工',
  MANAGER: '审批经理',
  FINANCE: '财务审核',
  ADMIN: '组织管理员',
}
export const money = (cents: number) =>
  new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'CNY' }).format(cents / 100)
export const dateTime = (value: string) =>
  new Intl.DateTimeFormat('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
    timeZone: 'Asia/Shanghai',
  }).format(new Date(value))
