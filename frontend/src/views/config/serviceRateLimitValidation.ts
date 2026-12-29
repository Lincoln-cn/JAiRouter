/**
 * 通用服务配置保存前的限流基础校验（#2101）。
 *
 * 与服务端 canonical 限流校验保持同一口径；这里只做表单前的快速拦截，
 * 服务端写入入口仍会再次校验，不能替代服务端兜底。
 */
export type ServiceRateLimitInvalidField =
  | 'algorithm'
  | 'capacity'
  | 'rate'
  | 'scope'
  | 'warmUpPeriod'

const SUPPORTED_ALGORITHMS = new Set<string>([
  'token-bucket',
  'leaky-bucket',
  'sliding-window',
  'warm-up'
])

const SUPPORTED_SCOPES = new Set<string>([
  'service',
  'model',
  'client-ip',
  'instance'
])

export const firstInvalidServiceRateLimitField = (
  rateLimit: Record<string, unknown>
): ServiceRateLimitInvalidField | null => {
  // 禁用总开关时允许保留旧参数，重新启用时才校验。
  if (rateLimit.enabled !== true) return null

  const algorithm = typeof rateLimit.algorithm === 'string'
    ? rateLimit.algorithm.toLowerCase()
    : ''
  if (!SUPPORTED_ALGORITHMS.has(algorithm)) return 'algorithm'

  const capacity = rateLimit.capacity
  if (typeof capacity !== 'number' || !Number.isFinite(capacity) || capacity <= 0) {
    return 'capacity'
  }

  const rate = rateLimit.rate
  if (typeof rate !== 'number' || !Number.isFinite(rate) || rate <= 0) return 'rate'

  const scope = rateLimit.scope
  if (typeof scope !== 'string' || !SUPPORTED_SCOPES.has(scope)) return 'scope'

  if (algorithm === 'warm-up') {
    const warmUpPeriod = rateLimit.warmUpPeriod
    if (
      typeof warmUpPeriod !== 'number'
      || !Number.isFinite(warmUpPeriod)
      || warmUpPeriod <= 0
    ) {
      return 'warmUpPeriod'
    }
  }
  return null
}
