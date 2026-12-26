/**
 * #2074：接口 DECIMAL(18,8) 以字符串返回后的精确展示/比较助手。
 */
import { describe, expect, it } from 'vitest'
import {
  compareDecimalStrings,
  formatDecimalString,
  shiftDecimalPointRight
} from '@/utils/decimal'

describe('formatDecimalString', () => {
  it('按指定上下限格式化，四舍五入且不经过 Number', () => {
    expect(formatDecimalString('9999999999.99999999', 8, 0)).toBe('9,999,999,999.99999999')
    expect(formatDecimalString('0.00000001', 8, 0)).toBe('0.00000001')
    expect(formatDecimalString('1.005', 2, 0)).toBe('1.01')
    expect(formatDecimalString('9.999', 2, 0)).toBe('10')
    expect(formatDecimalString('-0.004', 2, 0)).toBe('0')
    expect(formatDecimalString('-0.004', 2, 2)).toBe('0.00')
  })

  it('支持最小小数位补零与去除多余尾零', () => {
    expect(formatDecimalString('12.5', 8, 2)).toBe('12.50')
    expect(formatDecimalString('100', 8, 2)).toBe('100.00')
    expect(formatDecimalString('000123.4500', 2, 0)).toBe('123.45')
    expect(formatDecimalString('1234567.89012345', 8, 2)).toBe('1,234,567.89012345')
  })

  it('非法或非十进制串原样返回', () => {
    expect(formatDecimalString('abc', 2)).toBe('abc')
    expect(formatDecimalString('1e3', 2)).toBe('1e3')
    expect(formatDecimalString('', 2)).toBe('')
    expect(formatDecimalString('.5', 2)).toBe('.5')
  })
})

describe('compareDecimalStrings', () => {
  it('大额仅末位不同也能精确比较', () => {
    expect(compareDecimalStrings('9999999999.99999999', '9999999999.99999998')).toBeGreaterThan(0)
    expect(compareDecimalStrings('0.00000001', '0.00000002')).toBeLessThan(0)
  })

  it('等价形式判相等等，并支持负数与零', () => {
    expect(compareDecimalStrings('100', '100.00000000')).toBe(0)
    expect(compareDecimalStrings('0001.20', '1.2')).toBe(0)
    expect(compareDecimalStrings('-0.5', '0.5')).toBeLessThan(0)
    expect(compareDecimalStrings('-1.0', '-0.999')).toBeLessThan(0)
    expect(compareDecimalStrings('-0', '0')).toBe(0)
  })

  it('空值、非法值按 0 处理用于排序兜底', () => {
    expect(compareDecimalStrings(null, '0')).toBe(0)
    expect(compareDecimalStrings(undefined, '0.00000001')).toBeLessThan(0)
    expect(compareDecimalStrings('abc', '-1')).toBeGreaterThan(0)
  })
})

describe('shiftDecimalPointRight', () => {
  it('把利用率字符串精确乘以 100', () => {
    expect(shiftDecimalPointRight('0.255000', 2)).toBe('25.5000')
    expect(shiftDecimalPointRight('1.25', 2)).toBe('125')
    expect(shiftDecimalPointRight('0.00000001', 2)).toBe('0.000001')
    expect(shiftDecimalPointRight('0.000000000000000001', 2)).toBe('0.0000000000000001')
  })

  it('非法输入或负数位移返回空串', () => {
    expect(shiftDecimalPointRight('-0.5', 2)).toBe('')
    expect(shiftDecimalPointRight('abc', 2)).toBe('')
    expect(shiftDecimalPointRight('0.5', -1)).toBe('')
    expect(shiftDecimalPointRight(0.5 as unknown as string, 2)).toBe('')
  })
})
