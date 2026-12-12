import { describe, expect, it, vi } from 'vitest'

/**
 * 成本金额格式化（`formatCost`）。
 *
 * 口径：最少 2 位、最多 6 位小数；空值与非有限值原样返回。
 * 存在的理由：单条成本常小到 0.000125，固定 2 位会被显示成 0.00。
 */
async function loadFormat(locale: 'zh-CN' | 'en-US') {
  vi.resetModules()
  vi.doMock('@/i18n', () => ({ i18n: { global: { locale: { value: locale } } } }))
  return import('../format')
}

describe('formatCost', () => {
  it('小额成本保留到 6 位，不被抹成 0.00', async () => {
    const { formatCost } = await loadFormat('en-US')
    expect(formatCost(0.000125)).toBe('0.000125')
  })

  it('常规金额固定 2 位小数', async () => {
    const { formatCost } = await loadFormat('en-US')
    expect(formatCost(12.5)).toBe('12.50')
    expect(formatCost(1234.5678)).toBe('1,234.5678')
  })

  it('0 显示为 0.00 而不是空', async () => {
    const { formatCost } = await loadFormat('zh-CN')
    expect(formatCost(0)).toBe('0.00')
  })

  it('空值与非有限值原样返回', async () => {
    const { formatCost } = await loadFormat('zh-CN')
    expect(formatCost(null)).toBe('')
    expect(formatCost(undefined)).toBe('')
    expect(formatCost('')).toBe('')
    expect(formatCost('abc')).toBe('abc')
  })
})
