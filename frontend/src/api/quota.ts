import request from '@/utils/request'
import type { RouterResponse } from '@/types'

/**
 * 配额管理 API 封装
 *
 * 对应后端：
 * - GET  /api/config/quota                获取配额运行时配置
 * - PUT  /api/config/quota                热改配额运行时配置（仅 hot-editable 字段）
 * - GET  /api/monitoring/quota/status      获取配额运行态
 * - GET  /api/monitoring/quota/usage       查询配额多维用量
 */

export interface QuotaRetention {
  minute: string
  hour: string
  day: string
  month: string
}

export interface QuotaDistributed {
  enabled: boolean
  keyPrefix: string
  timeoutMs: number
  degradeToLocal: boolean
}

export interface QuotaConfig {
  enabled: boolean
  failOpen: boolean
  windows: string[]
  flushIntervalSeconds: number
  retention: QuotaRetention
  distributed: QuotaDistributed
  backendName: string
  hotEditableFields: string[]
  restartRequiredFields: string[]
}

/** 热改请求体（全部可空，null/省略 = 不改） */
export interface QuotaConfigPayload {
  enabled?: boolean | null
  failOpen?: boolean | null
  windows?: string[] | null
}

export interface RedisProbe {
  reachable: boolean
  status: string
  reason?: string
}

export interface CounterMetrics {
  degradationCount: number
}

export interface QuotaStatus {
  enabled: boolean
  backendName: string
  degraded: boolean
  degradedReason?: string
  failOpen: boolean
  windows: string[]
  distributed: QuotaDistributed
  redisProbe?: RedisProbe
  counterMetrics?: CounterMetrics
}

export interface QuotaUsageDimensions {
  tenantId: string
  apiKeyId: string
  userId: string
  serviceType: string
  model: string
}

export interface QuotaUsageItem {
  dimensions: QuotaUsageDimensions
  window: string
  windowStart: string
  requestCount: number
  tokenCount: number
}

export interface QuotaUsageQuery {
  tenantId?: string
  apiKeyId?: string
  userId?: string
  serviceType?: string
  model?: string
  window?: string
}

/**
 * 获取配额运行时配置
 * GET /api/config/quota → RouterResponse<QuotaConfig>
 */
export const getQuotaConfig = async (): Promise<QuotaConfig | null> => {
  try {
    const response = await request.get<RouterResponse<QuotaConfig>>('/config/quota')
    return response.data.data ?? null
  } catch {
    return null
  }
}

/**
 * 热改配额运行时配置
 * PUT /api/config/quota
 * 400 时抛出 AxiosError，调用方需从 error.response.data 提取后端 message。
 */
export const updateQuotaConfig = async (payload: QuotaConfigPayload): Promise<QuotaConfig> => {
  const response = await request.put<RouterResponse<QuotaConfig>>('/config/quota', payload)
  return response.data.data as QuotaConfig
}

/**
 * 获取配额运行态
 * GET /api/monitoring/quota/status → RouterResponse<QuotaStatus>
 */
export const getQuotaStatus = async (): Promise<QuotaStatus | null> => {
  try {
    const response = await request.get<RouterResponse<QuotaStatus>>('/monitoring/quota/status')
    return response.data.data ?? null
  } catch {
    return null
  }
}

/**
 * 查询配额多维用量
 * GET /api/monitoring/quota/usage?tenantId=&apiKeyId=&... → RouterResponse<QuotaUsageItem[]>
 * 配额未启用时返回 data=[] 且 message="配额账本未启用"（HTTP 200，非错误）。
 */
export const getQuotaUsage = async (query: QuotaUsageQuery): Promise<QuotaUsageItem[]> => {
  try {
    const params: Record<string, string> = {}
    if (query.tenantId) params.tenantId = query.tenantId
    if (query.apiKeyId) params.apiKeyId = query.apiKeyId
    if (query.userId) params.userId = query.userId
    if (query.serviceType) params.serviceType = query.serviceType
    if (query.model) params.model = query.model
    if (query.window) params.window = query.window

    const response = await request.get<RouterResponse<QuotaUsageItem[]>>(
      '/monitoring/quota/usage',
      { params }
    )
    return response.data.data ?? []
  } catch {
    return []
  }
}

// ── v3.11 B4：成本预算（软预算）配置与实时状态 ──

export type CostBudgetScopeType = 'GLOBAL' | 'API_KEY'
export type CostBudgetPeriod = 'DAILY' | 'MONTHLY'
export type CostBudgetLevel = 'OK' | 'WARNING' | 'EXCEEDED'

/** 预算配置（GET /api/config/quota/budgets 的列表项） */
export interface CostBudget {
  id: number
  scopeType: CostBudgetScopeType
  scopeId: string
  period: CostBudgetPeriod
  currency: string
  /** 限额（普通十进制字符串；后端 DECIMAL(18,8)，不经过 JS Number） */
  limitAmount: string
  enabled: boolean
  createdAt: string
  updatedAt: string
}

/** 新建/更新预算请求体；更新时 null/省略字段保持原值 */
export interface CostBudgetPayload {
  scopeType?: CostBudgetScopeType
  scopeId?: string
  period?: CostBudgetPeriod
  currency?: string
  /** 限额（普通十进制字符串，最多 10 位整数 + 8 位小数） */
  limitAmount?: string
  enabled?: boolean
}

/** 预算配置列表过滤条件；空字符串/undefined 不发送 */
export interface CostBudgetQuery {
  scopeType?: CostBudgetScopeType | ''
  scopeId?: string
  period?: CostBudgetPeriod | ''
  currency?: string
  enabled?: boolean
}

/** 预算实时状态（每个预算按自己的币种独立评估，不换算、不跨币种合计） */
export interface CostBudgetStatus {
  budgetId: number
  scopeType: CostBudgetScopeType
  scopeId: string
  period: CostBudgetPeriod
  currency: string
  /** 限额（十进制字符串） */
  limitAmount: string
  /** 已用金额（十进制字符串，可能超过限额） */
  spentAmount: string
  /** 剩余金额（十进制字符串，最小为 0） */
  remainingAmount: string
  /** 利用率（十进制字符串小数，例如 "0.255000"；可大于 1） */
  utilizationRatio: string
  level: CostBudgetLevel
  enabled: boolean
  windowStart: string
  windowEnd: string
  evaluatedAt: string
}

/**
 * 查询成本预算配置列表
 * GET /api/config/quota/budgets
 */
export const getCostBudgets = async (query: CostBudgetQuery = {}): Promise<CostBudget[]> => {
  const params: Record<string, string | boolean> = {}
  if (query.scopeType) params.scopeType = query.scopeType
  if (query.scopeId) params.scopeId = query.scopeId
  if (query.period) params.period = query.period
  if (query.currency) params.currency = query.currency
  if (query.enabled !== undefined) params.enabled = query.enabled

  const response = await request.get<RouterResponse<CostBudget[]>>('/config/quota/budgets', { params })
  return response.data.data ?? []
}

/**
 * 新建成本预算
 * POST /api/config/quota/budgets → 201 RouterResponse<CostBudget>
 */
export const createCostBudget = async (payload: CostBudgetPayload): Promise<CostBudget> => {
  const response = await request.post<RouterResponse<CostBudget>>('/config/quota/budgets', payload)
  return response.data.data as CostBudget
}

/**
 * 更新成本预算（局部更新：只提交需要改的字段）
 * PUT /api/config/quota/budgets/{id}
 */
export const updateCostBudget = async (id: number, payload: CostBudgetPayload): Promise<CostBudget> => {
  const response = await request.put<RouterResponse<CostBudget>>(`/config/quota/budgets/${id}`, payload)
  return response.data.data as CostBudget
}

/**
 * 删除成本预算
 * DELETE /api/config/quota/budgets/{id}
 */
export const deleteCostBudget = async (id: number): Promise<void> => {
  await request.delete<RouterResponse<void>>(`/config/quota/budgets/${id}`)
}

/**
 * 查询全部成本预算实时状态
 * GET /api/monitoring/quota/budgets → RouterResponse<CostBudgetStatus[]>
 */
export const getCostBudgetStatuses = async (): Promise<CostBudgetStatus[]> => {
  const response = await request.get<RouterResponse<CostBudgetStatus[]>>('/monitoring/quota/budgets')
  return response.data.data ?? []
}

/**
 * 查询单个成本预算实时状态
 * GET /api/monitoring/quota/budgets/{id}
 */
export const getCostBudgetStatus = async (id: number): Promise<CostBudgetStatus | null> => {
  const response = await request.get<RouterResponse<CostBudgetStatus>>(`/monitoring/quota/budgets/${id}`)
  return response.data.data ?? null
}
