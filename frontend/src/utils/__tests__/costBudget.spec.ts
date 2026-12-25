/**
 * v3.11 B4（#2059）：成本预算表单校验/归一助手。
 */
import { describe, expect, it } from 'vitest'
import {
  COST_BUDGET_CURRENCIES,
  isValidBudgetLimit,
  normalizeScopeId
} from '@/utils/costBudget'

describe('isValidBudgetLimit', () => {
  it.each([
    '1',
    '0.1',
    '100.00',
    ' 100.00 ',
    '0.12345678',
    '9999999999.99999999',
    '000123.45'
  ])('接受合法限额 %s', raw => {
    expect(isValidBudgetLimit(raw)).toBe(true)
  })

  it.each([
    '',
    '   ',
    '0',
    '0.00000000',
    '00.000',
    '-1',
    '+1',
    '1e3',
    '1,000',
    '1.123456789',
    '10000000000',
    '.5',
    '1.',
    'abc'
  ])('拒绝非法限额 %s', raw => {
    expect(isValidBudgetLimit(raw)).toBe(false)
  })

  it('非字符串输入直接拒绝', () => {
    expect(isValidBudgetLimit(null)).toBe(false)
    expect(isValidBudgetLimit(undefined)).toBe(false)
    expect(isValidBudgetLimit(100)).toBe(false)
    expect(isValidBudgetLimit({})).toBe(false)
  })
})

describe('normalizeScopeId', () => {
  it('GLOBAL 固定归一为 *', () => {
    expect(normalizeScopeId('GLOBAL', 'anything')).toBe('*')
    expect(normalizeScopeId('GLOBAL', '')).toBe('*')
  })

  it('API_KEY 去除首尾空白', () => {
    expect(normalizeScopeId('API_KEY', '  key-1  ')).toBe('key-1')
  })
})

describe('COST_BUDGET_CURRENCIES', () => {
  it('币种白名单与定价模块一致', () => {
    expect([...COST_BUDGET_CURRENCIES]).toEqual(['USD', 'CNY', 'EUR', 'JPY', 'GBP'])
  })
})
