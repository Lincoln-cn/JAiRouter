import request from '@/utils/request'
import type { RouterResponse } from '@/types'

/**
 * 自定义告警规则 API（v3.13 主题 A1/A3，issue #2163/#2165；前端 A4 #2166）。
 *
 * 对应后端 AlertRuleController（/api/monitoring/alert-rules）：
 * - GET    /                 规则列表（分页，page 0 基，size 默认 20 最大 100）
 * - POST   /                 新建（默认 enabled=false）
 * - GET    /{id}             规则详情
 * - PUT    /{id}             编辑（乐观锁 version 必填；冲突 409）
 * - DELETE /{id}             删除（历史保留，返回 200 无 data）
 * - POST   /{id}/enable      启用
 * - POST   /{id}/disable     停用
 * - GET    /metrics          5 个白名单指标的目录
 * - GET    /history          全局历史（分页）
 * - GET    /{id}/history     单条规则历史（分页）
 */

export interface AlertRuleView {
  id: number
  name: string
  description?: string | null
  metric: string
  operator: string
  threshold: number | string
  windowSeconds: number
  forSeconds: number
  severity: string
  enabled: boolean
  scopeType: string
  scopeValue?: string | null
  cooldownSeconds: number
  currency?: string | null
  createdBy?: string | null
  updatedBy?: string | null
  createdAt?: string | null
  updatedAt?: string | null
  version: number
  state?: string | null
  lastValue?: number | string | null
  lastEvaluatedAt?: string | null
}

export interface AlertRuleMetricInfo {
  key: string
  name: string
  unit: string
  source: string
  aggregation: string
  retentionDays: number
  note?: string | null
  requiresCurrency: boolean
}

export interface AlertRuleHistoryView {
  id: number
  ruleId?: number | null
  ruleName?: string | null
  severity?: string | null
  metric?: string | null
  operator?: string | null
  threshold?: number | string | null
  metricValue?: number | string | null
  windowSeconds?: number | null
  forSeconds?: number | null
  scopeType?: string | null
  scopeValue?: string | null
  currency?: string | null
  windowStart?: string | null
  windowEnd?: string | null
  occurredAt: string
  eventType: string
  reason?: string | null
}

export interface AlertRulePayload {
  name: string
  description?: string | null
  metric: string
  operator: string
  threshold: number
  windowSeconds: number
  forSeconds: number
  severity: string
  scopeType: string
  scopeValue?: string | null
  cooldownSeconds: number
  currency?: string | null
  version?: number
}

export interface AlertRuleListQuery {
  page?: number
  size?: number
  enabled?: boolean
  severity?: string
  metric?: string
  keyword?: string
}

export interface AlertRuleHistoryQuery {
  from?: string
  to?: string
  eventType?: string
  page?: number
  size?: number
}

export interface PageResult<T> {
  content: T[]
  totalElements: number
  totalPages: number
  number: number
  size: number
}

const BASE = '/monitoring/alert-rules'

/** 与 businessMetrics.ts 一致的拆包：success===false 抛 Error(message)，成功返回 data。 */
const unwrap = <T>(body: RouterResponse<T>): T => {
  if (!body || body.success === false) {
    throw new Error(body?.message || '请求失败')
  }
  return body.data as T
}

export const listAlertRules = async (params: AlertRuleListQuery): Promise<PageResult<AlertRuleView>> => {
  const response = await request.get<RouterResponse<PageResult<AlertRuleView>>>(BASE, { params })
  return unwrap(response.data)
}

export const getAlertRule = async (id: number): Promise<AlertRuleView> => {
  const response = await request.get<RouterResponse<AlertRuleView>>(`${BASE}/${id}`)
  return unwrap(response.data)
}

export const createAlertRule = async (payload: AlertRulePayload): Promise<AlertRuleView> => {
  const response = await request.post<RouterResponse<AlertRuleView>>(BASE, payload)
  return unwrap(response.data)
}

export const updateAlertRule = async (id: number, payload: AlertRulePayload): Promise<AlertRuleView> => {
  const response = await request.put<RouterResponse<AlertRuleView>>(`${BASE}/${id}`, payload)
  return unwrap(response.data)
}

export const deleteAlertRule = async (id: number): Promise<void> => {
  const response = await request.delete<RouterResponse<void>>(`${BASE}/${id}`)
  unwrap(response.data)
}

export const enableAlertRule = async (id: number): Promise<AlertRuleView> => {
  const response = await request.post<RouterResponse<AlertRuleView>>(`${BASE}/${id}/enable`)
  return unwrap(response.data)
}

export const disableAlertRule = async (id: number): Promise<AlertRuleView> => {
  const response = await request.post<RouterResponse<AlertRuleView>>(`${BASE}/${id}/disable`)
  return unwrap(response.data)
}

export const getAlertRuleMetrics = async (): Promise<AlertRuleMetricInfo[]> => {
  const response = await request.get<RouterResponse<AlertRuleMetricInfo[]>>(`${BASE}/metrics`)
  return unwrap(response.data) ?? []
}

export const getAlertRuleHistory = async (
  params: AlertRuleHistoryQuery,
  ruleId?: number
): Promise<PageResult<AlertRuleHistoryView>> => {
  const url = ruleId === undefined ? `${BASE}/history` : `${BASE}/${ruleId}/history`
  const response = await request.get<RouterResponse<PageResult<AlertRuleHistoryView>>>(url, { params })
  return unwrap(response.data)
}
