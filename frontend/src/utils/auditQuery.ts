import type { AuditEvent, ExtendedAuditQuery, ExtendedAuditQueryResponse } from '@/api/auditLog'

/** 后端扩展查询单页上限（`ExtendedSecurityAuditController` 对 >100 的 size 回退到 20） */
export const AUDIT_QUERY_MAX_PAGE_SIZE = 100

/** 导出时单次收集的最大行数；到达上限后由页面提示用户缩小时间范围 */
export const AUDIT_EXPORT_MAX_ROWS = 10000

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

const pad2 = (value: number): string => String(value).padStart(2, '0')

/**
 * 本地时间格式化成后端 `LocalDateTime` 能直接解析的 ISO 形式（#1851）。
 *
 * 审计接口的筛选条件是与用户选区的绝对时间对应的本地时间，`toISOString()`
 * 会转成 UTC 再丢给没有时区信息的 LocalDateTime，东八区会整体偏 8 小时。
 */
export const toLocalAuditDateTime = (date: Date): string => {
  return (
    `${date.getFullYear()}-${pad2(date.getMonth() + 1)}-${pad2(date.getDate())}` +
    `T${pad2(date.getHours())}:${pad2(date.getMinutes())}:${pad2(date.getSeconds())}`
  )
}

export interface AuditPageCollectorResult {
  events: AuditEvent[]
  totalElements: number
  truncated: boolean
}

/**
 * 按后端允许的页大小循环收集审计事件（#1853 导出用）。
 *
 * 单次请求超过 100 条时后端会回退到 20 条，所以导出不能再传 size=10000，
 * 只能一页一页取；到达 `maxRows` 或取完 totalElements 即停。
 */
export const collectAuditEvents = async (
  fetchPage: (query: ExtendedAuditQuery) => Promise<ExtendedAuditQueryResponse>,
  baseQuery: ExtendedAuditQuery,
  maxRows: number = AUDIT_EXPORT_MAX_ROWS,
  pageSize: number = AUDIT_QUERY_MAX_PAGE_SIZE
): Promise<AuditPageCollectorResult> => {
  const events: AuditEvent[] = []
  const size = Math.min(Math.max(1, pageSize), AUDIT_QUERY_MAX_PAGE_SIZE)
  let page = 0
  let totalElements = 0
  let totalPages = 0

  while (events.length < maxRows) {
    const result = await fetchPage({ ...baseQuery, page, size })
    totalElements = Number(result.totalElements) || 0
    totalPages = Number(result.totalPages) || 0
    const batch = result.events || []
    if (batch.length === 0) break

    for (const event of batch) {
      if (events.length >= maxRows) break
      events.push(event)
    }

    page += 1
    if (totalPages > 0 && page >= totalPages) break
    if (totalElements > 0 && events.length >= totalElements) break
    if (batch.length < size) break
  }

  return {
    events,
    totalElements,
    truncated: totalElements > events.length
  }
}
