import request from '@/utils/request'
import type { RouterResponse } from '@/types'

/** 全局限流（按 scope 分桶）的可热改字段，键名与后端 `/api/config/ratelimit-global` 一一对应 */
export interface GlobalRateLimitValues {
  enabled: boolean
  algorithm: string
  capacity: number
  rate: number
  scope: string
  key: string | null
  clientIpEnable: boolean
  keyDimension: string | null
}

export interface GlobalRateLimitSnapshot {
  global: GlobalRateLimitValues
  hotEditable: string[]
  restartRequired: string[]
}

export type GlobalRateLimitPatch = Partial<
  Pick<GlobalRateLimitValues, 'enabled' | 'algorithm' | 'capacity' | 'rate' | 'scope' | 'key' | 'clientIpEnable'>
>

export const getGlobalRateLimit = async (): Promise<GlobalRateLimitSnapshot | null> => {
  const response = await request.get<RouterResponse<GlobalRateLimitSnapshot>>('/config/ratelimit-global')
  return response.data.data ?? null
}

export const updateGlobalRateLimit = async (
  patch: GlobalRateLimitPatch
): Promise<GlobalRateLimitSnapshot | null> => {
  const response = await request.put<RouterResponse<GlobalRateLimitSnapshot>>(
    '/config/ratelimit-global',
    patch
  )
  return response.data.data ?? null
}
