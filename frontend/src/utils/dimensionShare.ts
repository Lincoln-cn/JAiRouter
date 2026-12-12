/**
 * 维度排行的共用换算。
 *
 * <p>后端 Token 用量统计把同一份聚合按多种维度返回（`byApiKey` / `byUser` / `byProvider` …），
 * 各维度字段形状一致但不共享类型。这里统一成「名称 + 请求数 + Token + 占比」，
 * 占比以**本维度最大值**归一（只用于同维度内比较，跨维度不可换算）。</p>
 */

export interface DimensionSourceRow {
  name: string
  requestCount: number
  totalTokens: number
}

export interface DimensionRow extends DimensionSourceRow {
  share: number
}

/**
 * 归一化并排序：Token 降序，占比按最大值取整百分比。
 *
 * @param rows 原始行（不修改入参）
 * @returns 新数组；最大值为 0 时所有 `share` 均为 0，避免除零
 */
export const withShare = (rows: DimensionSourceRow[]): DimensionRow[] => {
  const max = rows.reduce((acc, row) => Math.max(acc, row.totalTokens), 0)
  return [...rows]
    .sort((a, b) => b.totalTokens - a.totalTokens)
    .map(row => ({ ...row, share: max > 0 ? Math.round((row.totalTokens / max) * 100) : 0 }))
}
