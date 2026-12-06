import { describe, it, expect } from 'vitest'
import { buildAuditQuery } from '../auditQuery'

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
