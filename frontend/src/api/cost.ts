import request from '@/utils/request'
import type { RouterResponse } from '@/types'

/**
 * 模型价格表 API（成本与业务指标分析的配置面）
 *
 * 对应后端 CostPricingController：
 * - GET    /api/config/cost/pricing        查询全部价格行；带 provider + modelName 时查历史
 * - POST   /api/config/cost/pricing        写入（唯一键 = provider + modelName + effectiveFrom）
 * - DELETE /api/config/cost/pricing/{id}   删除一行
 */

/** 价格行 */
export interface ModelPricingRow {
  id: number
  provider: string
  modelName: string
  /** 输入每百万 token 单价（后端 BigDecimal 序列化为数字或字符串） */
  inputPricePerMillion: number | string
  outputPricePerMillion: number | string
  currency: string
  /** 生效时间（ISO-8601，无时区） */
  effectiveFrom: string
  enabled: boolean
}

/** 写入载荷 */
export interface PricingPayload {
  provider: string
  modelName: string
  inputPerMillion: number
  outputPerMillion: number
  currency?: string
  /** 生效时间；留空表示按基线时间（1970-01-01）写入 */
  effectiveFrom?: string | null
}

/**
 * 查询价格行
 *
 * 不带过滤条件返回全部；provider 与 modelName 同时给出时返回该组合的价格历史。
 */
export const listPricing = async (params?: {
  provider?: string
  modelName?: string
}): Promise<ModelPricingRow[]> => {
  const query: Record<string, string> = {}
  if (params?.provider) query.provider = params.provider
  if (params?.modelName) query.modelName = params.modelName
  const response = await request.get<RouterResponse<ModelPricingRow[]>>('/config/cost/pricing', {
    params: query,
  })
  return response.data.data ?? []
}

/**
 * 写入价格行
 *
 * 同键（provider + modelName + effectiveFrom）覆写；不同 effectiveFrom 追加历史，
 * 因此「改今天的价」与「新增一条从明天生效的价」是两种不同操作。
 */
export const upsertPricing = async (payload: PricingPayload): Promise<void> => {
  await request.post('/config/cost/pricing', payload)
}

/** 删除价格行 */
export const deletePricing = async (id: number): Promise<void> => {
  await request.delete(`/config/cost/pricing/${id}`)
}
