import type { ExtendedAuditQuery } from '@/api/auditLog'

/** 审计页筛选表单里参与查询的字段（`quickTime` 只影响 startTime/endTime，不直接下发）。 */
export interface AuditQueryForm {
  startTime?: string
  endTime?: string
  eventType?: string
  userId?: string
  clientIp?: string
  success?: boolean | null
}

export interface AuditQueryPagination {
  currentPage: number
  pageSize: number
}

/**
 * 把页面状态转成 `POST /api/security/audit/extended/query` 的请求体（#1500）。
 *
 * 后端 DTO 的字段是 `eventTypes`（`List<AuditEventType>`），单数的 `eventType` 因为
 * 两端的未知字段都不报错会被静默丢弃——筛选看起来生效、结果却是全量。
 * 页面上是单选，这里统一包成单元素数组。
 */
export const buildAuditQuery = (
  form: AuditQueryForm,
  pagination: AuditQueryPagination
): ExtendedAuditQuery => ({
  startTime: form.startTime || undefined,
  endTime: form.endTime || undefined,
  userId: form.userId || undefined,
  ipAddress: form.clientIp || undefined,
  success: form.success,
  eventTypes: form.eventType ? [form.eventType] : undefined,
  page: pagination.currentPage - 1,
  size: pagination.pageSize
})
