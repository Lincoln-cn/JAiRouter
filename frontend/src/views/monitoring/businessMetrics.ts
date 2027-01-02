/**
 * 业务指标分析页的纯函数工具（#2161）。
 *
 * 这些函数不依赖组件实例与 DOM，便于在 Vitest 里直接断言：
 * 预设窗口、过滤参数组装、指标值格式化、变化率与变化窗口提示。
 */

/** 允许的维度过滤键（与后端 BusinessMetricDefinition.DIMENSIONS 一致）。 */
export const DIMENSION_KEYS = ['serviceType', 'model', 'provider', 'apiKeyId', 'userId'] as const
export type DimensionKey = (typeof DIMENSION_KEYS)[number]

export type RangePreset = '24h' | '7d' | '30d' | '90d' | 'custom'
export const RANGE_PRESETS = ['24h', '7d', '30d', '90d'] as const

/** 预设窗口对应的小时数；90 天正好等于后端 max-range-days 默认上限。 */
export const PRESET_HOURS: Record<Exclude<RangePreset, 'custom'>, number> = {
  '24h': 24,
  '7d': 24 * 7,
  '30d': 24 * 30,
  '90d': 24 * 90
}

/** 单位成本区固定展示的两个派生成本指标。 */
export const UNIT_COST_METRICS = ['cost_per_request', 'cost_per_1k_tokens'] as const

/** 后端 BusinessMetricsQueryService 的币种白名单。 */
export const CURRENCY_OPTIONS = ['USD', 'CNY', 'EUR', 'JPY', 'GBP'] as const

export const BUCKET_OPTIONS = ['auto', 'hour', 'day'] as const
export type BucketOption = (typeof BUCKET_OPTIONS)[number]

export const COMPARE_OPTIONS = ['', 'prev_period', 'prev_year'] as const
export type CompareOption = (typeof COMPARE_OPTIONS)[number]

export const SORT_ORDER_OPTIONS = ['desc', 'asc'] as const
export type SortOrder = (typeof SORT_ORDER_OPTIONS)[number]

/** 后端接受不带时区的本地时间（@DateTimeFormat ISO DATE_TIME），与 useStatsRange 一致。 */
export const toLocalIso = (date: Date): string => {
  const pad = (value: number): string => String(value).padStart(2, '0')
  return (
    `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}` +
    `T${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
  )
}

/** 预设时间范围：以 now 为右端点、左右闭合左开右闭 [now-hours, now)。 */
export const presetRange = (
  preset: Exclude<RangePreset, 'custom'>,
  now: Date
): { from: string; to: string } => {
  const start = new Date(now.getTime() - PRESET_HOURS[preset] * 3600 * 1000)
  return { from: toLocalIso(start), to: toLocalIso(now) }
}

/** 把 5 个维度的输入组装成后端约定的重复参数 `filter=dimension:value`（空值忽略）。 */
export const buildFilterParams = (filters: Partial<Record<DimensionKey, string>>): string[] =>
  DIMENSION_KEYS.flatMap((key) => {
    const value = (filters[key] ?? '').trim()
    return value ? [`${key}:${value}`] : []
  })

export const toFiniteNumber = (value: unknown): number | null => {
  if (typeof value === 'number') return Number.isFinite(value) ? value : null
  if (typeof value === 'string') {
    const trimmed = value.trim()
    if (!trimmed) return null
    const parsed = Number(trimmed)
    return Number.isFinite(parsed) ? parsed : null
  }
  return null
}

const trimZeros = (text: string): string => (text.includes('.') ? text.replace(/\.?0+$/, '') : text)

/** 按单位格式化数字部分；空值返回 `—`（不显示 0 / NaN）。 */
export const formatMetricNumber = (value: unknown, unit: string): string => {
  const n = toFiniteNumber(value)
  if (n === null) return '—'
  switch (unit) {
    case 'percent':
      return n.toFixed(2)
    case 'ms':
      return trimZeros(n.toFixed(2))
    case 'requests':
    case 'tokens':
      return n.toLocaleString()
    case 'currency':
    case 'currency/request':
    case 'currency/1k_tokens':
      return trimZeros(n.toFixed(6))
    default:
      return n.toLocaleString()
  }
}

/**
 * 带单位的指标值文本。
 * `suffix` 由调用方传入本地化后的单位（percent 使用 `%` 不加空格；其余加一个空格）。
 */
export const formatMetricValue = (value: unknown, unit: string, suffix: string): string => {
  const numberText = formatMetricNumber(value, unit)
  if (numberText === '—') return '—'
  if (!suffix) return numberText
  if (unit === 'percent' || suffix === '%') return `${numberText}${suffix}`
  return `${numberText} ${suffix}`
}

/** 变化率：带符号两位小数；空值 `—`。 */
export const formatChangePct = (value: unknown): string => {
  const n = toFiniteNumber(value)
  if (n === null) return '—'
  const sign = n > 0 ? '+' : ''
  return `${sign}${n.toFixed(2)}%`
}

/** 桶起点标签：`2027-01-02T03:00:00` → `2027-01-02 03:00`。 */
export const formatBucketLabel = (bucketStart: string): string => {
  const normalized = bucketStart.replace('T', ' ')
  return normalized.length >= 16 ? normalized.slice(0, 16) : normalized
}

/** 把单位映射到 i18n 键；未知单位原样返回 null（由调用方回退到后端单位文本）。 */
export const unitLabelKey = (unit: string): string | null => {
  switch (unit) {
    case 'requests':
      return 'units.requests'
    case 'percent':
      return 'units.percent'
    case 'ms':
      return 'units.ms'
    case 'tokens':
      return 'units.tokens'
    case 'currency':
      return 'units.currency'
    case 'currency/request':
      return 'units.currencyPerRequest'
    case 'currency/1k_tokens':
      return 'units.currencyPer1kTokens'
    default:
      return null
  }
}

/** 是否为已知的指标 key（用于目录未加载时的标签回退）。 */
export const METRIC_KEYS = [
  'request_count',
  'success_rate',
  'error_rate',
  'error_count',
  'latency_avg_ms',
  'prompt_tokens',
  'completion_tokens',
  'total_tokens',
  'cost_amount',
  'cost_per_request',
  'cost_per_1k_tokens'
] as const
