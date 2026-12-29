import { describe, expect, it } from 'vitest'
import { firstInvalidServiceRateLimitField } from '../serviceRateLimitValidation'

const valid = {
  enabled: true,
  algorithm: 'token-bucket',
  capacity: 100,
  rate: 10,
  scope: 'service'
}

describe('通用服务配置的限流基础校验（#2101）', () => {
  it.each([
    ['缺失算法', { algorithm: undefined }, 'algorithm'],
    ['不支持算法', { algorithm: 'fixed-window' }, 'algorithm'],
    ['容量为 0', { capacity: 0 }, 'capacity'],
    ['容量为负', { capacity: -1 }, 'capacity'],
    ['容量非有限数', { capacity: Number.NaN }, 'capacity'],
    ['速率为 0', { rate: 0 }, 'rate'],
    ['速率为负', { rate: -2 }, 'rate'],
    ['缺失作用域', { scope: undefined }, 'scope'],
    ['不支持作用域', { scope: 'global' }, 'scope'],
    ['大写作用域', { scope: 'SERVICE' }, 'scope']
  ])('%s 被拦截', (_label, patch, expected) => {
    expect(firstInvalidServiceRateLimitField({ ...valid, ...patch })).toBe(expected)
  })

  it.each([undefined, 0, -1, Number.POSITIVE_INFINITY])(
    'warm-up 缺少有效预热期 %s 被拦截', (warmUpPeriod) => {
      expect(firstInvalidServiceRateLimitField({
        ...valid,
        algorithm: 'warm-up',
        warmUpPeriod
      })).toBe('warmUpPeriod')
    })

  it('合法算法与精确 scope、正预热期放行', () => {
    expect(firstInvalidServiceRateLimitField(valid)).toBeNull()
    expect(firstInvalidServiceRateLimitField({
      ...valid,
      algorithm: 'WARM-UP',
      scope: 'client-ip',
      warmUpPeriod: 30
    })).toBeNull()
    for (const scope of ['service', 'model', 'client-ip', 'instance']) {
      expect(firstInvalidServiceRateLimitField({ ...valid, scope })).toBeNull()
    }
    for (const algorithm of ['token-bucket', 'leaky-bucket', 'sliding-window', 'warm-up']) {
      expect(firstInvalidServiceRateLimitField({
        ...valid, algorithm, warmUpPeriod: 30
      })).toBeNull()
    }
  })

  it('禁用总开关时保留草稿，不阻止保存', () => {
    expect(firstInvalidServiceRateLimitField({
      enabled: false,
      algorithm: 'unsupported',
      capacity: 0,
      rate: -1,
      scope: 'SERVICE'
    })).toBeNull()
  })
})
