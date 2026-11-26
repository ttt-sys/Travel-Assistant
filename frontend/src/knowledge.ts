import { attachmentRequest } from './api'

export interface PolicyRules {
  hotelLimitCents: number | null
  maxTripBudgetCents: number | null
  railClass: 'SECOND_CLASS' | 'FIRST_CLASS' | null
}
export interface PolicyDocument {
  id: string
  title: string
  departmentId: string | null
  revision: number
  latestVersion: number
  publishedVersion: number | null
}
export interface PolicyVersion {
  version: number
  fileName: string
  contentHash: string
  effectiveFrom: string
  effectiveTo: string
  rules: PolicyRules
  chunkCount: number
  createdAtMs: number
}
export interface PolicyDetail {
  document: PolicyDocument
  versions: PolicyVersion[]
}
export interface Citation {
  documentId: string
  title: string
  version: number
  paragraph: number
  quote: string
  score: number
}
export interface PolicyAnswer {
  id: string
  question: string
  asOf: string
  status: 'ANSWERED' | 'NO_EVIDENCE' | 'CONFLICT' | 'STALE'
  mode: 'DEMO'
  answer: string
  citations: Citation[]
  createdAtMs: number
}
export const answerNames = {
  ANSWERED: '已找到制度依据',
  NO_EVIDENCE: '未找到足够依据',
  CONFLICT: '制度存在冲突',
  STALE: '引用已失效',
}
export const today = () =>
  new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' }).format(new Date())

/** 下载时重新鉴权；Blob URL 仅供当前点击使用，不将令牌写入链接。 */
export async function downloadPolicy(id: string, version: number, fileName = '差旅制度.txt') {
  const response = await attachmentRequest(`/knowledge/documents/${id}/versions/${version}/file`)
  const url = URL.createObjectURL(await response.blob())
  const anchor = document.createElement('a')
  anchor.href = url
  anchor.download = fileName
  anchor.click()
  window.setTimeout(() => URL.revokeObjectURL(url), 1000)
}
