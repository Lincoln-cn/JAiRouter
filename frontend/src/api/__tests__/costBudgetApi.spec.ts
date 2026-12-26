/**
 * v3.11 B4（#2059）：成本预算配置/状态 API 封装。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'

const requestMock = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  put: vi.fn(),
  delete: vi.fn()
}))
vi.mock('@/utils/request', () => ({ default: requestMock }))

import {
  createCostBudget,
  deleteCostBudget,
  getCostBudgetStatus,
  getCostBudgetStatuses,
  getCostBudgets,
  updateCostBudget,
  type CostBudget,
  type CostBudgetPayload,
  type CostBudgetStatus
} from '@/api/quota'

beforeEach(() => {
  requestMock.get.mockReset()
  requestMock.post.mockReset()
  requestMock.put.mockReset()
  requestMock.delete.mockReset()
})

const sampleBudget: CostBudget = {
  id: 1,
  scopeType: 'GLOBAL',
  scopeId: '*',
  period: 'DAILY',
  currency: 'USD',
  limitAmount: '100',
  enabled: true,
  createdAt: '2026-12-26T00:00:00',
  updatedAt: '2026-12-26T00:00:00'
}

describe('成本预算配置 API', () => {
  it('getCostBudgets 默认不带过滤参数并解包 data.data', async () => {
    requestMock.get.mockResolvedValue({ data: { data: [sampleBudget] } })

    const result = await getCostBudgets()

    expect(requestMock.get).toHaveBeenCalledWith('/config/quota/budgets', { params: {} })
    expect(result).toEqual([sampleBudget])
  })

  it('getCostBudgets 只发送非空过滤条件，保留 enabled=false', async () => {
    requestMock.get.mockResolvedValue({ data: { data: [] } })

    await getCostBudgets({
      scopeType: 'API_KEY',
      scopeId: 'key-1',
      period: 'MONTHLY',
      currency: 'CNY',
      enabled: false
    })

    expect(requestMock.get).toHaveBeenCalledWith('/config/quota/budgets', {
      params: {
        scopeType: 'API_KEY',
        scopeId: 'key-1',
        period: 'MONTHLY',
        currency: 'CNY',
        enabled: false
      }
    })
  })

  it('getCostBudgets 忽略空字符串过滤条件且空响应回落为空数组', async () => {
    requestMock.get.mockResolvedValue({ data: { success: true, data: null } })

    const result = await getCostBudgets({ scopeType: '', period: '', scopeId: '', currency: '', enabled: undefined })

    expect(requestMock.get).toHaveBeenCalledWith('/config/quota/budgets', { params: {} })
    expect(result).toEqual([])
  })

  it('createCostBudget POST 完整创建请求体并返回新建配置', async () => {
    const payload: CostBudgetPayload = {
      scopeType: 'GLOBAL',
      scopeId: '*',
      period: 'MONTHLY',
      currency: 'EUR',
      limitAmount: '12.34567891',
      enabled: true
    }
    requestMock.post.mockResolvedValue({ data: { data: { ...sampleBudget, ...payload, id: 7 } } })

    const result = await createCostBudget(payload)

    expect(requestMock.post).toHaveBeenCalledWith('/config/quota/budgets', payload)
    expect(result).toEqual({ ...sampleBudget, ...payload, id: 7 })
  })

  it('updateCostBudget PUT 到具体 id 并支持局部字段（停用）', async () => {
    requestMock.put.mockResolvedValue({ data: { data: { ...sampleBudget, enabled: false } } })

    const result = await updateCostBudget(1, { enabled: false })

    expect(requestMock.put).toHaveBeenCalledWith('/config/quota/budgets/1', { enabled: false })
    expect(result.enabled).toBe(false)
  })

  it('deleteCostBudget DELETE 到具体 id', async () => {
    requestMock.delete.mockResolvedValue({ data: { success: true } })

    await deleteCostBudget(1)

    expect(requestMock.delete).toHaveBeenCalledWith('/config/quota/budgets/1')
  })
})

describe('成本预算状态 API', () => {
  const sampleStatus: CostBudgetStatus = {
    budgetId: 1,
    scopeType: 'GLOBAL',
    scopeId: '*',
    period: 'DAILY',
    currency: 'USD',
    limitAmount: '100',
    spentAmount: '80',
    remainingAmount: '20',
    utilizationRatio: '0.8',
    level: 'WARNING',
    enabled: true,
    windowStart: '2026-12-26T00:00:00',
    windowEnd: '2026-12-27T00:00:00',
    evaluatedAt: '2026-12-26T01:00:00'
  }

  it('getCostBudgetStatuses GET 列表并解包 data.data', async () => {
    requestMock.get.mockResolvedValue({ data: { data: [sampleStatus] } })

    const result = await getCostBudgetStatuses()

    expect(requestMock.get).toHaveBeenCalledWith('/monitoring/quota/budgets')
    expect(result).toEqual([sampleStatus])
  })

  it('getCostBudgetStatus GET 单个预算状态', async () => {
    requestMock.get.mockResolvedValue({ data: { data: sampleStatus } })

    const result = await getCostBudgetStatus(1)

    expect(requestMock.get).toHaveBeenCalledWith('/monitoring/quota/budgets/1')
    expect(result).toEqual(sampleStatus)
  })

  it('错误向上抛出，交由调用方展示', async () => {
    requestMock.get.mockRejectedValue(new Error('budget api boom'))

    await expect(getCostBudgetStatuses()).rejects.toThrow('budget api boom')
  })
})
