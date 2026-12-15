/**
 * 治理链数据加载的失败语义（#1855）：接口失败或 success=false 时置错误标记，
 * 让面板显示「数据不可用」而不是全 0 / 全健康。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'

const rulesMock = vi.hoisted(() => ({ getRuleStats: vi.fn() }))
const metricsMock = vi.hoisted(() => ({
  getRateLimiterSummary: vi.fn(),
  getCircuitBreakerStates: vi.fn(),
  getRoutingMonitorStats: vi.fn(),
}))
const exceptionMock = vi.hoisted(() => ({ getRecentExceptionEvents: vi.fn() }))

vi.mock('@/api/rules', () => rulesMock)
vi.mock('@/api/limitMetrics', () => metricsMock)
vi.mock('@/api/exception', () => exceptionMock)

import { useGovernanceData } from '../useGovernanceData'

const summary = {
  totalLimiters: 2,
  globalLimiters: 1,
  serviceLimiters: 1,
  instanceLimiters: 0,
  averageUsageRatio: 12.5,
  highUsageLimiters: 0,
}

beforeEach(() => {
  rulesMock.getRuleStats.mockReset()
  metricsMock.getRateLimiterSummary.mockReset()
  metricsMock.getCircuitBreakerStates.mockReset()
  metricsMock.getRoutingMonitorStats.mockReset()
  exceptionMock.getRecentExceptionEvents.mockReset()
})

describe('useGovernanceData（#1855）', () => {
  it('五个接口全部失败时标记对应区块失败，而不是展示全 0 健康值', async () => {
    rulesMock.getRuleStats.mockRejectedValue(new Error('rules down'))
    metricsMock.getRateLimiterSummary.mockRejectedValue(new Error('rl down'))
    metricsMock.getCircuitBreakerStates.mockRejectedValue(new Error('cb down'))
    metricsMock.getRoutingMonitorStats.mockRejectedValue(new Error('lb down'))
    exceptionMock.getRecentExceptionEvents.mockRejectedValue(new Error('ex down'))

    const data = useGovernanceData()
    await data.fetchGovernanceData()

    expect(data.governanceErrors).toEqual({
      rules: true,
      rateLimit: true,
      circuitBreaker: true,
      loadBalancing: true,
      exceptions: true,
    })
    expect(data.governanceLoadFailed.value).toBe(true)
    expect(data.ruleStatsRaw.value).toEqual([])
    expect(data.cbStates.value).toEqual([])
    expect(data.lbRoutingStats.value).toEqual({})
    expect(data.recentExceptions.value).toEqual([])
  })

  it('规则接口 success=false 也视为失败，其余成功区块不误报', async () => {
    rulesMock.getRuleStats.mockResolvedValue({ data: { success: false, data: null } })
    metricsMock.getRateLimiterSummary.mockResolvedValue(summary)
    metricsMock.getCircuitBreakerStates.mockResolvedValue([])
    metricsMock.getRoutingMonitorStats.mockResolvedValue({})
    exceptionMock.getRecentExceptionEvents.mockResolvedValue([])

    const data = useGovernanceData()
    await data.fetchGovernanceData()

    expect(data.governanceErrors).toEqual({
      rules: true,
      rateLimit: false,
      circuitBreaker: false,
      loadBalancing: false,
      exceptions: false,
    })
    expect(data.governanceLoadFailed.value).toBe(true)
    expect(data.rlSummary.value).toEqual(summary)
  })

  it('异常摘要接口失败时单独置 exceptions 标记，其余区块不误报', async () => {
    rulesMock.getRuleStats.mockResolvedValue({ data: { success: true, data: [] } })
    metricsMock.getRateLimiterSummary.mockResolvedValue(summary)
    metricsMock.getCircuitBreakerStates.mockResolvedValue([])
    metricsMock.getRoutingMonitorStats.mockResolvedValue({})
    exceptionMock.getRecentExceptionEvents.mockRejectedValueOnce(new Error('ex down'))

    const data = useGovernanceData()
    await data.fetchGovernanceData()

    expect(data.governanceErrors).toEqual({
      rules: false,
      rateLimit: false,
      circuitBreaker: false,
      loadBalancing: false,
      exceptions: true,
    })
    expect(data.governanceLoadFailed.value).toBe(true)
    expect(data.recentExceptions.value).toEqual([])

    exceptionMock.getRecentExceptionEvents.mockResolvedValueOnce([{ eventId: 'e1' }])
    await data.fetchGovernanceData()

    expect(data.governanceErrors.exceptions).toBe(false)
    expect(data.governanceLoadFailed.value).toBe(false)
    expect(data.recentExceptions.value).toEqual([{ eventId: 'e1' }])
  })

  it('全部成功后清空失败标记，重新加载可恢复', async () => {
    rulesMock.getRuleStats.mockRejectedValueOnce(new Error('rules down'))
    metricsMock.getRateLimiterSummary.mockResolvedValue(summary)
    metricsMock.getCircuitBreakerStates.mockResolvedValueOnce([]).mockResolvedValue([{ instanceId: 'i1', state: 'CLOSED' }])
    metricsMock.getRoutingMonitorStats.mockResolvedValue({})
    exceptionMock.getRecentExceptionEvents.mockResolvedValue([])

    const data = useGovernanceData()
    await data.fetchGovernanceData()
    expect(data.governanceLoadFailed.value).toBe(true)

    rulesMock.getRuleStats.mockResolvedValue({ data: { success: true, data: [{ hits: 3 }] } })
    await data.fetchGovernanceData()

    expect(data.governanceLoadFailed.value).toBe(false)
    expect(data.governanceErrors).toEqual({
      rules: false,
      rateLimit: false,
      circuitBreaker: false,
      loadBalancing: false,
      exceptions: false,
    })
    expect(data.ruleStatsRaw.value).toEqual([{ hits: 3 }])
    expect(data.cbStates.value).toHaveLength(1)
  })
})
