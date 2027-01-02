import request from '@/utils/request'
import type { RouterResponse, ResponseMeta } from '@/types'

/**
 * 业务指标统一查询 API（v3.13 B1/B2，issue #2159/#2160）。
 *
 * 对应后端 BusinessMetricsController（/api/monitoring/business-metrics）：
 * - GET /catalog      指标目录（11 个指标的定义、单位、保留期、维度）
 * - GET /summary      窗口汇总（可选 compare=prev_period|prev_year 返回基线与变化率）
 * - GET /timeseries   分桶趋势（bucket=auto|hour|day，可选 compare）
 * - GET /breakdown    维度分布（groupBy 必填；sortBy=name|value|指标 key；page 0 基、size 默认 20 最大 100）
 *
 * 维度过滤通过重复参数 `filter=serviceType:value` 传递；axios 默认把数组序列化为
 * `filter[]=...`，后端 @RequestParam("filter") List 不识别该形式，所以这里显式使用
 * `paramsSerializer: { indexes: null }` 生成重复的同名参数。
 */

export interface BusinessMetricsRange {
  from: string
  to: string
  effectiveFrom: string
  effectiveTo: string
  clamped: boolean
}

export interface BusinessMetricValue {
  /** 后端为 Object（数值或 null）；分母为 0、无样本时均为 null */
  value: number | string | null
  sampleCount: number
  unit: string
}

export interface BusinessMetricInfo {
  key: string
  name: string
  unit: string
  source: string
  retentionDays: number
  dimensions: string[]
  requiresCurrency: boolean
  derived: boolean
  expression: string
  note: string
}

export interface BusinessMetricsCatalog {
  items: BusinessMetricInfo[]
}

export interface BusinessMetricCompared {
  baseline: BusinessMetricValue
  changePct: number | null
}

export interface BusinessMetricsSummaryComparison {
  compare: string
  range: BusinessMetricsRange
  metrics: Record<string, BusinessMetricCompared>
}

export interface BusinessMetricsSummary {
  range: BusinessMetricsRange
  currency: string | null
  metrics: Record<string, BusinessMetricValue>
  comparison?: BusinessMetricsSummaryComparison | null
  baselineClamped?: boolean
  baselineUnavailable?: boolean
}

export interface BusinessMetricsTimeseriesPoint {
  bucketStart: string
  bucketEnd: string
  value: number | string | null
  sampleCount: number
  baselineValue?: number | string | null
  changePct?: number | null
}

export interface BusinessMetricsTimeseriesComparison {
  compare: string
  range: BusinessMetricsRange
}

export interface BusinessMetricsTimeseries {
  range: BusinessMetricsRange
  currency: string | null
  bucket: string
  series: Record<string, BusinessMetricsTimeseriesPoint[]>
  comparison?: BusinessMetricsTimeseriesComparison | null
  baselineClamped?: boolean
  baselineUnavailable?: boolean
}

export interface BusinessMetricsBreakdownRow {
  key: string
  label?: string | null
  values: Record<string, BusinessMetricValue>
}

export interface BusinessMetricsBreakdown {
  range: BusinessMetricsRange
  currency: string | null
  groupBy: string
  rows: BusinessMetricsBreakdownRow[]
  totalElements: number
  totalPages: number
  page: number
  size: number
}

export interface BusinessMetricsResult<T> {
  data: T | null
  meta: ResponseMeta
}

export interface BusinessMetricsBaseQuery {
  metrics: string[]
  from: string
  to: string
  filters?: string[]
  currency?: string
}

export interface BusinessMetricsSummaryQuery extends BusinessMetricsBaseQuery {
  compare?: string
}

export interface BusinessMetricsTimeseriesQuery extends BusinessMetricsSummaryQuery {
  bucket?: string
}

export interface BusinessMetricsBreakdownQuery extends BusinessMetricsBaseQuery {
  groupBy: string
  sortBy?: string
  sortOrder?: string
  page?: number
  size?: number
}

const toBaseParams = (query: BusinessMetricsBaseQuery): Record<string, unknown> => {
  const params: Record<string, unknown> = {
    metrics: query.metrics.join(','),
    from: query.from,
    to: query.to
  }
  if (query.filters && query.filters.length > 0) params.filter = [...query.filters]
  if (query.currency) params.currency = query.currency
  return params
}

const unwrap = <T>(body: RouterResponse<T> | undefined): BusinessMetricsResult<T> => {
  if (!body) throw new Error('Empty response')
  if (body.success === false) throw new Error(body.message || 'Request failed')
  return { data: body.data ?? null, meta: body.meta ?? {} }
}

const REQUEST_OPTIONS = { paramsSerializer: { indexes: null } }

/** 获取指标目录（11 个指标的 key / 单位 / 保留期 / 维度 / 公式说明）。 */
export const getBusinessMetricsCatalog = async (): Promise<BusinessMetricInfo[]> => {
  const response = await request.get<RouterResponse<BusinessMetricsCatalog>>(
    '/monitoring/business-metrics/catalog'
  )
  return unwrap(response.data).data?.items ?? []
}

/** 窗口汇总；compare 非空时返回基线与 changePct。 */
export const getBusinessMetricsSummary = async (
  query: BusinessMetricsSummaryQuery
): Promise<BusinessMetricsResult<BusinessMetricsSummary>> => {
  const params: Record<string, unknown> = toBaseParams(query)
  if (query.compare) params.compare = query.compare
  const response = await request.get<RouterResponse<BusinessMetricsSummary>>(
    '/monitoring/business-metrics/summary',
    { params, ...REQUEST_OPTIONS }
  )
  return unwrap(response.data)
}

/** 分桶趋势；bucket=auto 由后端按窗口跨度选择 hour/day。 */
export const getBusinessMetricsTimeseries = async (
  query: BusinessMetricsTimeseriesQuery
): Promise<BusinessMetricsResult<BusinessMetricsTimeseries>> => {
  const params: Record<string, unknown> = toBaseParams(query)
  if (query.compare) params.compare = query.compare
  if (query.bucket) params.bucket = query.bucket
  const response = await request.get<RouterResponse<BusinessMetricsTimeseries>>(
    '/monitoring/business-metrics/timeseries',
    { params, ...REQUEST_OPTIONS }
  )
  return unwrap(response.data)
}

/** 维度分布（分页，page 为 0 基）。 */
export const getBusinessMetricsBreakdown = async (
  query: BusinessMetricsBreakdownQuery
): Promise<BusinessMetricsResult<BusinessMetricsBreakdown>> => {
  const params: Record<string, unknown> = toBaseParams(query)
  params.groupBy = query.groupBy
  if (query.sortBy) params.sortBy = query.sortBy
  if (query.sortOrder) params.sortOrder = query.sortOrder
  if (query.page !== undefined) params.page = query.page
  if (query.size !== undefined) params.size = query.size
  const response = await request.get<RouterResponse<BusinessMetricsBreakdown>>(
    '/monitoring/business-metrics/breakdown',
    { params, ...REQUEST_OPTIONS }
  )
  return unwrap(response.data)
}
