import { describe, expect, it, vi } from 'vitest'

/**
 * 成本金额格式化（`formatCost`）。
 *
 * 口径：最少 2 位、最多 8 位小数；空值与非有限值原样返回。
 * 存在的理由：单条成本常小到 0.000125，固定 2 位会被显示成 0.00。
 */
async function loadFormat(locale: 'zh-CN' | 'en-US') {
  vi.resetModules()
  vi.doMock('@/i18n', () => ({ i18n: { global: { locale: { value: locale } } } }))
  return import('../format')
}

describe('formatCost', () => {
  it('小额成本保留到 8 位，不被抹成 0.00', async () => {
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

  it('十进制字符串不经过 Number：大额与 8 位小数均精确展示', async () => {
    const { formatCost } = await loadFormat('en-US')
    expect(formatCost('9999999999.99999999')).toBe('9,999,999,999.99999999')
    expect(formatCost('0.00000001')).toBe('0.00000001')
    expect(formatCost('100')).toBe('100.00')
    expect(formatCost('1.234567891')).toBe('1.23456789')
    expect(formatCost('-0.00000000')).toBe('0.00')
  })
})

describe('formatNumber 的十进制字符串路径', () => {
  it('金额类调用使用精确字符串路径，普通数字路径保持不变', async () => {
    const { formatNumber } = await loadFormat('en-US')
    expect(formatNumber('9999999999.99999999', 8)).toBe('9,999,999,999.99999999')
    expect(formatNumber('0.00000001', 8)).toBe('0.00000001')
    expect(formatNumber('1234.567', 2)).toBe('1,234.57')
    expect(formatNumber(1234.567, 2)).toBe('1,234.57')
  })
})
