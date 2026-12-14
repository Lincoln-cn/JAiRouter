/**
 * 治理链路 API 封装 — Dashboard v2 治理指挥台专用
 *
 * 失败时抛出异常（或把后端的 success=false 转成异常），由调用方决定展示错误占位，
 * 不得用全 0/全健康默认值伪装成正常数据（#1855）。
 * @since 2.10.1
 */
import request from '@/utils/request'
import type { RouterResponse } from '@/types'

/* ────────────────────────── 类型定义 ────────────────────────── */

/** 限流器摘要（/rate-limiter/summary 裸响应） */
export interface RateLimiterSummary {
  totalLimiters: number
  globalLimiters: number
  serviceLimiters: number
  instanceLimiters: number
  averageUsageRatio: number
  highUsageLimiters: number
}

/** 熔断器实例状态（/config/instance/circuit-breaker/states 响应 data 元素） */
export interface CircuitBreakerState {
  instanceId: string
  instanceName: string
  serviceType: string
  state: string       // CLOSED | OPEN | HALF_OPEN
  failureCount: number
  successCount: number
}

/** 单服务路由统计 */
export interface ServiceRoutingStats {
  strategy: string
  totalSelections: number
  requestsPerSecond: number
  instanceCounts: Record<string, number>
  modelInstanceCounts: Record<string, Record<string, number>>
  recentSelections: string[]
  clientInstanceMap: Record<string, string>
}

/* ────────────────────────── 导出函数 ────────────────────────── */

/**
 * 获取限流器摘要 — /rate-limiter/summary
 * 后端直接返回 JSON（无 RouterResponse 包装）
 */
export async function getRateLimiterSummary(): Promise<RateLimiterSummary> {
  const res = await request.get('/rate-limiter/summary')
  if (!res.data || typeof res.data !== 'object') {
    throw new Error('rate limiter summary unavailable')
  }
  return res.data as RateLimiterSummary
}

/**
 * 获取全部熔断器实例状态 — /config/instance/circuit-breaker/states
 * 后端返回 RouterResponse<CircuitBreakerState[]>
 */
export async function getCircuitBreakerStates(): Promise<CircuitBreakerState[]> {
  const res = await request.get<RouterResponse<CircuitBreakerState[]>>(
    '/config/instance/circuit-breaker/states'
  )
  if (!res.data?.success || !Array.isArray(res.data.data)) {
    throw new Error(res.data?.message || 'circuit breaker states unavailable')
  }
  return res.data.data
}

/**
 * 获取路由监控统计 — /v1/routing-monitor/stats
 * 后端直接返回 JSON（Record<serviceType, ServiceRoutingStats>）
 */
export async function getRoutingMonitorStats(): Promise<Record<string, ServiceRoutingStats>> {
  const res = await request.get('/v1/routing-monitor/stats')
  if (!res.data || typeof res.data !== 'object') {
    throw new Error('routing monitor stats unavailable')
  }
  return res.data as Record<string, ServiceRoutingStats>
}
