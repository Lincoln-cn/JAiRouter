/**
 * 治理链路 API 的解包与失败语义（#1855）：
 * 失败不再返回全 0/空数组，调用方才能区分「没有数据」与「接口失败」。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'

const requestMock = vi.hoisted(() => ({ get: vi.fn() }))

vi.mock('@/utils/request', () => ({ default: requestMock }))

import { getCircuitBreakerStates, getRateLimiterSummary, getRoutingMonitorStats } from '../limitMetrics'

const wrap = (body: unknown) => ({ data: body, status: 200, statusText: 'OK', headers: {}, config: {} })

beforeEach(() => {
  requestMock.get.mockReset()
})

describe('limitMetrics（#1855）', () => {
  it('限流摘要接口失败时拒绝，而不是返回全 0 默认值', async () => {
    requestMock.get.mockRejectedValue(new Error('network down'))

    await expect(getRateLimiterSummary()).rejects.toThrow('network down')
    expect(requestMock.get).toHaveBeenCalledWith('/rate-limiter/summary')
  })

  it('限流摘要返回空响应时拒绝', async () => {
    requestMock.get.mockResolvedValue(wrap(null))

    await expect(getRateLimiterSummary()).rejects.toThrow()
  })

  it('熔断器接口 success=false 时拒绝，正确时返回 data 数组', async () => {
    requestMock.get.mockResolvedValueOnce(wrap({ success: false, message: '上游不可用', data: null }))
    await expect(getCircuitBreakerStates()).rejects.toThrow('上游不可用')

    requestMock.get.mockResolvedValueOnce(wrap({ success: true, data: [{ instanceId: 'i1' }] }))
    await expect(getCircuitBreakerStates()).resolves.toEqual([{ instanceId: 'i1' }])
    expect(requestMock.get).toHaveBeenLastCalledWith('/config/instance/circuit-breaker/states')
  })

  it('路由监控统计接口失败或空响应时拒绝', async () => {
    requestMock.get.mockRejectedValueOnce(new Error('503'))
    await expect(getRoutingMonitorStats()).rejects.toThrow('503')

    requestMock.get.mockResolvedValueOnce(wrap(null))
    await expect(getRoutingMonitorStats()).rejects.toThrow()
  })
})
