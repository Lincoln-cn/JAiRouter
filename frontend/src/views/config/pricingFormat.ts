import type { ModelPricingRow } from '@/api/cost'

/**
 * 单价展示：每百万 token 的金额，最多保留 8 位小数（与 `NUMERIC(18, 8)` 一致）。
 *
 * 之前用 `toFixed(4)` 会把 0.00015 显示成 0.0002、把 0.000012 显示成 0.0000，
 * 而库里的值没有变 —— 展示与存储对不上，是 issue #1778 的第 1、7 项。
 * 这里改用 8 位小数再裁掉尾零，既完整又不会出现 `1.5e-7` 这种科学计数法。
 */
export const formatPricePerMillion = (raw: number | string | null | undefined): string => {
  if (raw === null || raw === undefined || raw === '') return ''
  const value = typeof raw === 'number' ? raw : Number(raw)
  if (!Number.isFinite(value)) return String(raw)
  const fixed = value.toFixed(8)
  const trimmed = fixed.includes('.') ? fixed.replace(/0+$/, '').replace(/\.$/, '') : fixed
  return `${trimmed} / 1M`
}

/**
 * 「已生效档位」= `effectiveFrom <= now` 的条目数。
 *
 * 这个名字故意不叫「当前生效」：同一个 provider/model 可能有多条历史档，实际参与
 * 计价的是其中最新的一条，而这里统计的是「已生效的条目数」，指标口径必须说清
 * （issue #1778 第 2 项）。无时区串按浏览器本地时间解析，与后端 `LocalDateTime`
 * 的口径差异已在页面上以提示语说明，本函数不改变该语义。
 */
export const countEffectiveTiers = (
  rows: ModelPricingRow[],
  now: number = Date.now()
): number =>
  rows.filter((row) => {
    const at = Date.parse(row.effectiveFrom)
    return Number.isFinite(at) && at <= now
  }).length
