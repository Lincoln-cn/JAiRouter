import { computed, reactive, ref } from 'vue'
import { getRuleStats, type RuleStat } from '@/api/rules'
import { getRecentExceptionEvents } from '@/api/exception'
import type { ExceptionEvent } from '@/types/exception'
import {
  getRateLimiterSummary,
  getCircuitBreakerStates,
  getRoutingMonitorStats,
  type RateLimiterSummary,
  type CircuitBreakerState,
  type ServiceRoutingStats,
} from '@/api/limitMetrics'

/** 治理链四组数据的失败标记：为 true 时对应区块展示错误占位，而不是 0/健康值（#1855）。 */
export function useGovernanceData() {
  const ruleStatsRaw = ref<RuleStat[]>([])
  const rlSummary = ref<RateLimiterSummary>({
    totalLimiters: 0,
    globalLimiters: 0,
    serviceLimiters: 0,
    instanceLimiters: 0,
    averageUsageRatio: 0,
    highUsageLimiters: 0,
  })
  const cbStates = ref<CircuitBreakerState[]>([])
  const lbRoutingStats = ref<Record<string, ServiceRoutingStats>>({})
  const recentExceptions = ref<ExceptionEvent[]>([])
  const governanceErrors = reactive({
    rules: false,
    rateLimit: false,
    circuitBreaker: false,
    loadBalancing: false,
    exceptions: false,
  })
  const governanceLoadFailed = computed(() => Object.values(governanceErrors).some(Boolean))

  // 并行加载四组治理数据 + 异常摘要，任一失败不影响其它
  const fetchGovernanceData = async () => {
    const results = await Promise.allSettled([
      getRuleStats(),
      getRateLimiterSummary(),
      getCircuitBreakerStates(),
      getRoutingMonitorStats(),
      getRecentExceptionEvents(5),
    ])

    // ① 规则命中（RouterResponse 里 success=false 同样视为失败）
    if (results[0].status === 'fulfilled') {
      const res = results[0].value as { data?: { success?: boolean; data?: RuleStat[] } }
      if (res.data?.success) {
        ruleStatsRaw.value = (res.data.data as RuleStat[]) ?? []
        governanceErrors.rules = false
      } else {
        ruleStatsRaw.value = []
        governanceErrors.rules = true
      }
    } else {
      ruleStatsRaw.value = []
      governanceErrors.rules = true
    }

    // ② 限流摘要
    if (results[1].status === 'fulfilled') {
      rlSummary.value = results[1].value as RateLimiterSummary
      governanceErrors.rateLimit = false
    } else {
      governanceErrors.rateLimit = true
    }

    // ③ 熔断器状态
    if (results[2].status === 'fulfilled') {
      cbStates.value = results[2].value as CircuitBreakerState[]
      governanceErrors.circuitBreaker = false
    } else {
      cbStates.value = []
      governanceErrors.circuitBreaker = true
    }

    // ④ 负载均衡路由统计
    if (results[3].status === 'fulfilled') {
      lbRoutingStats.value = results[3].value as Record<string, ServiceRoutingStats>
      governanceErrors.loadBalancing = false
    } else {
      lbRoutingStats.value = {}
      governanceErrors.loadBalancing = true
    }

    // ⑤ 异常摘要（#1884：失败时不得留空数组冒充「无异常」）
    if (results[4].status === 'fulfilled' && Array.isArray(results[4].value)) {
      recentExceptions.value = results[4].value as ExceptionEvent[]
      governanceErrors.exceptions = false
    } else {
      recentExceptions.value = []
      governanceErrors.exceptions = true
    }
  }

  return {
    ruleStatsRaw,
    rlSummary,
    cbStates,
    lbRoutingStats,
    recentExceptions,
    governanceErrors,
    governanceLoadFailed,
    fetchGovernanceData,
  }
}
