/**
 * v3.11 B3（#2058）：成本报表 API 封装。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'

const requestMock = vi.hoisted(() => ({ get: vi.fn() }))
vi.mock('@/utils/request', () => ({ default: requestMock }))

import { getCostReport } from '../tokenUsage'

beforeEach(() => {
  requestMock.get.mockReset()
})

describe('getCostReport', () => {
  it('GET /token-usage/cost-report 并解包 response.data.data', async () => {
    const report = {
      startTime: '2026-12-25T00:00:00',
      endTime: '2026-12-26T00:00:00',
      byCurrency: [{ currency: 'USD', totalCost: '1.5', requestCount: 2, totalTokens: 120 }],
      unpricedRequestCount: 1,
      unpricedTotalTokens: 30,
      truncated: false
    }
    requestMock.get.mockResolvedValue({ data: { code: 200, success: true, data: report } })

    const result = await getCostReport('2026-12-25T00:00:00', '2026-12-26T00:00:00')

    expect(requestMock.get).toHaveBeenCalledWith('/token-usage/cost-report', {
      params: { startTime: '2026-12-25T00:00:00', endTime: '2026-12-26T00:00:00' }
    })
    expect(result).toEqual(report)
  })

  it('不传时间时不发送空参数，由后端使用缺省最近 7 天窗口', async () => {
    requestMock.get.mockResolvedValue({
      data: {
        data: {
          byCurrency: [], unpricedRequestCount: 0, unpricedTotalTokens: 0, truncated: false
        }
      }
    })

    await getCostReport()

    expect(requestMock.get).toHaveBeenCalledWith('/token-usage/cost-report', { params: {} })
  })

  it('只传 startTime 时只带该参数', async () => {
    requestMock.get.mockResolvedValue({ data: { data: { byCurrency: [] } } })

    await getCostReport('2026-12-01T00:00:00')

    expect(requestMock.get).toHaveBeenCalledWith('/token-usage/cost-report', {
      params: { startTime: '2026-12-01T00:00:00' }
    })
  })
})
