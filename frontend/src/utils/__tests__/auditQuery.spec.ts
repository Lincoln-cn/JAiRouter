import { describe, it, expect, vi } from 'vitest'
import { buildAuditQuery, collectAuditEvents, toLocalAuditDateTime } from '../auditQuery'
import type { AuditEvent, ExtendedAuditQueryResponse } from '@/api/auditLog'

describe('buildAuditQuery（#1500）', () => {
  it('单选的 eventType 下发为后端的 eventTypes 数组', () => {
    const query = buildAuditQuery(
      { eventType: 'JWT_TOKEN_ISSUED', startTime: '2026-01-01T00:00:00' },
      { currentPage: 2, pageSize: 50 }
    )

    expect(query.eventTypes).toEqual(['JWT_TOKEN_ISSUED'])
    expect(query).not.toHaveProperty('eventType')
    expect(query.startTime).toBe('2026-01-01T00:00:00')
    expect(query.page).toBe(1)
    expect(query.size).toBe(50)
  })

  it('未选择事件类型时不发送 eventTypes', () => {
    const query = buildAuditQuery({}, { currentPage: 1, pageSize: 20 })

    // 键存在但值为 undefined：JSON 序列化时不会下发，页面也不会误以为筛选生效
    expect(query.eventTypes).toBeUndefined()
    expect(query).not.toHaveProperty('eventType')
  })

  it('clientIp 映射为后端的 ipAddress，success=null 原样保留', () => {
    const query = buildAuditQuery({ clientIp: '10.0.0.1', success: null }, { currentPage: 1, pageSize: 20 })

    expect(query.ipAddress).toBe('10.0.0.1')
    expect(query.success).toBeNull()
    expect(query).not.toHaveProperty('clientIp')
  })
})

describe('toLocalAuditDateTime（#1851）', () => {
  it('输出本地 ISO 本地时间，不转成 UTC', () => {
    const date = new Date(2026, 11, 14, 9, 5, 7)

    expect(toLocalAuditDateTime(date)).toBe('2026-12-14T09:05:07')
  })
})

describe('collectAuditEvents（#1853 导出翻页）', () => {
  const makeEvent = (index: number): AuditEvent => ({
    id: `e-${index}`,
    type: 'SYSTEM_MAINTENANCE',
    success: true,
    timestamp: '2026-12-14T09:00:00'
  })

  const makeResponse = (events: AuditEvent[], page: number, size: number, total: number): ExtendedAuditQueryResponse => ({
    events,
    page,
    size,
    totalElements: total,
    totalPages: Math.ceil(total / size),
    startTime: '',
    endTime: '',
    eventCategory: 'ALL',
    hasMore: (page + 1) * size < total
  })

  it('按 ≤100 的页大小循环取完所有页（不再让 10000 被后端回退到 20）', async () => {
    const all = Array.from({ length: 250 }, (_, index) => makeEvent(index))
    const fetchPage = vi.fn(async (query: { page?: number; size?: number }) => {
      const size = query.size ?? 20
      const page = query.page ?? 0
      return makeResponse(all.slice(page * size, page * size + size), page, size, all.length)
    })

    const result = await collectAuditEvents(fetchPage, { startTime: '2026-12-14T00:00:00' })

    expect(fetchPage).toHaveBeenCalledTimes(3)
    expect(fetchPage.mock.calls[0][0]).toMatchObject({ page: 0, size: 100 })
    expect(fetchPage.mock.calls[2][0]).toMatchObject({ page: 2, size: 100 })
    expect(result.events).toHaveLength(250)
    expect(result.truncated).toBe(false)
    expect(result.totalElements).toBe(250)
  })

  it('到达 maxRows 上限时截断并标记 truncated，同时发出的 page 请求带 size', async () => {
    const all = Array.from({ length: 250 }, (_, index) => makeEvent(index))
    const fetchPage = vi.fn(async (query: { page?: number; size?: number }) => {
      const size = query.size ?? 20
      const page = query.page ?? 0
      return makeResponse(all.slice(page * size, page * size + size), page, size, all.length)
    })

    const result = await collectAuditEvents(fetchPage, {}, 150)

    expect(result.events).toHaveLength(150)
    expect(result.truncated).toBe(true)
    expect(result.totalElements).toBe(250)
  })

  it('总记录数小于 maxRows 但空页时停止，不无限翻页', async () => {
    const fetchPage = vi.fn(async (query: { page?: number; size?: number }) =>
      makeResponse([], query.page ?? 0, query.size ?? 100, 0)
    )

    const result = await collectAuditEvents(fetchPage, {}, 1000, 100)

    expect(fetchPage).toHaveBeenCalledTimes(1)
    expect(result.events).toEqual([])
    expect(result.truncated).toBe(false)
  })
})
