/**
 * Token 使用量统计类型定义
 */

// Token 使用量记录
export interface TokenUsageRecord {
  id: number
  traceId?: string
  serviceType: string
  modelName: string
  provider?: string
  instanceName?: string
  instanceUrl?: string
  promptTokens: number
  completionTokens: number
  totalTokens: number
  apiKeyId?: string
  userId?: string
  clientIp?: string
  isSuccess?: boolean
  errorCode?: string
  errorMessage?: string
  responseTimeMs?: number
  occurredAt: string
  createdAt?: string
}

// Token 使用量统计
export interface TokenUsageStatistics {
  startTime: string
  endTime: string
  totalRequests: number
  successfulRequests: number
  failedRequests: number
  totalTokens: number
  totalPromptTokens: number
  totalCompletionTokens: number
  avgResponseTimeMs: number
  successRate: number
  byModel: ModelTokenStats[]
  byServiceType: ServiceTypeStats[]
  byProvider: ProviderStats[]
  byDay: DailyStats[]
  byWeek: WeeklyStats[]
  byMonth: MonthlyStats[]
  byHour: HourlyStats[]
  byApiKey?: ApiKeyStats[]
  byUser?: UserStats[]
  /**
   * 成本统计（按币种分组）。可能为空 —— 空表示这段时间里没有任何一条用量算得出成本
   * （模型的单价还没配置），不等于「成本为 0」。也不提供跨币种总额：不同币种相加没有意义。
   */
  byCostCurrency?: CostByCurrencyStats[]
}

// 模型 Token 统计
export interface ModelTokenStats {
  modelName: string
  totalTokens: number
  promptTokens: number
  completionTokens: number
  requestCount: number
  avgTokensPerRequest: number
}

// 服务类型统计
export interface ServiceTypeStats {
  serviceType: string
  totalTokens: number
  promptTokens: number
  completionTokens: number
  requestCount: number
}

// 提供商统计
export interface ProviderStats {
  provider: string
  totalTokens: number
  requestCount: number
}

// 日统计
export interface DailyStats {
  date: string
  totalTokens: number
  promptTokens: number
  completionTokens: number
  requestCount: number
}

// 周统计
export interface WeeklyStats {
  year: number
  week: number
  totalTokens: number
  promptTokens: number
  completionTokens: number
  requestCount: number
  weekLabel: string
}

// 月统计
export interface MonthlyStats {
  year: number
  month: number
  totalTokens: number
  promptTokens: number
  completionTokens: number
  requestCount: number
  monthLabel: string
}

// 小时统计
export interface HourlyStats {
  hour: number
  totalTokens: number
  requestCount: number
  hourLabel: string
}

// API Key 统计
export interface ApiKeyStats {
  apiKeyId: string
  totalTokens: number
  requestCount: number
}

// 用户统计
export interface UserStats {
  userId: string
  totalTokens: number
  requestCount: number
}

// 按币种的成本统计
export interface CostByCurrencyStats {
  /** 币种（ISO 4217，如 USD、CNY） */
  currency: string
  /** 该币种下的成本合计（每百万 token 单价 × 用量 / 1e6） */
  totalCost: number
}

/**
 * 成本报表（v3.11 B3，#2058）：GET /api/token-usage/cost-report 的响应体。
 *
 * 口径：时间边界与 /statistics 一致（两端含）；byCurrency 按币种分别汇总金额、
 * 记录条数与 token 数，不做跨币种合计；unpriced* 是金额/币种缺失、算不出成本的用量；
 * truncated 只在本人视图达到单次聚合上限（最近 N 行）时为 true。
 */
export interface CostReport {
  startTime: string
  endTime: string
  byCurrency: CostReportCurrency[]
  unpricedRequestCount: number
  unpricedTotalTokens: number
  truncated: boolean
}

/** 成本报表中的单一币种汇总项 */
export interface CostReportCurrency {
  /** 币种（ISO 4217，如 USD、CNY） */
  currency: string
  /** 该币种已定价用量的金额合计（普通十进制字符串，DECIMAL(18,8)，不经过 JS Number） */
  totalCost: string
  /** 该币种已定价用量的记录条数 */
  requestCount: number
  /** 该币种已定价用量的 token 总数 */
  totalTokens: number
}
