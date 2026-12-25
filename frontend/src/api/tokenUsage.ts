import type { CostReport, TokenUsageStatistics, TokenUsageRecord } from '@/types/tokenUsage'
import request from '@/utils/request'

/**
 * 获取 Token 使用量统计信息
 */
export const getTokenUsageStatistics = async (
  startTime?: string,
  endTime?: string
): Promise<TokenUsageStatistics> => {
  const params: { startTime?: string; endTime?: string } = {}
  if (startTime) params.startTime = startTime
  if (endTime) params.endTime = endTime

  const response = await request.get('/token-usage/statistics', { params })
  return response.data.data
}

/**
 * 获取成本报表（v3.11 B3，#2058）：按币种给出金额/请求数/token 数，
 * 另带未定价用量与本人视图的截断标记。时间参数缺省时后端取最近 7 天。
 */
export const getCostReport = async (
  startTime?: string,
  endTime?: string
): Promise<CostReport> => {
  const params: { startTime?: string; endTime?: string } = {}
  if (startTime) params.startTime = startTime
  if (endTime) params.endTime = endTime

  const response = await request.get('/token-usage/cost-report', { params })
  return response.data.data
}

/**
 * 获取最近的使用记录
 */
export const getRecentUsage = async (limit: number = 20): Promise<TokenUsageRecord[]> => {
  const response = await request.get('/token-usage/recent', { params: { limit } })
  return response.data.data || []
}

