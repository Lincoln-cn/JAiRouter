/**
 * 业务指标分析页纯函数工具单测（v3.13 B3，#2161）。
 */
import { describe, expect, it } from 'vitest'
import {
  DIMENSION_KEYS,
  METRIC_KEYS,
  buildFilterParams,
  formatBucketLabel,
  formatChangePct,
  formatMetricNumber,
  formatMetricValue,
  presetRange,
  toFiniteNumber,
  toLocalIso,
  unitLabelKey
} from '../businessMetrics'

describe('businessMetrics 纯函数', () => {
  it('toLocalIso / presetRange：本地时间不带偏移，窗口为 [now-hours, now)', () => {
    const now = new Date(2027, 0, 2, 12, 30, 5)
    expect(toLocalIso(now)).toBe('2027-01-02T12:30:05')
    expect(presetRange('24h', now)).toEqual({ from: '2027-01-01T12:30:05', to: '2027-01-02T12:30:05' })
    expect(presetRange('7d', now).from).toBe('2026-12-26T12:30:05')
    expect(presetRange('90d', now).from).toBe('2026-10-04T12:30:05')
  })

  it('buildFilterParams：按维度顺序输出 dimension:value，空白被忽略并裁剪', () => {
    expect(DIMENSION_KEYS).toEqual(['serviceType', 'model', 'provider', 'apiKeyId', 'userId'])
    expect(buildFilterParams({})).toEqual([])
    expect(buildFilterParams({ model: ' gpt-4o ', userId: '   ', provider: 'openai' })).toEqual([
      'model:gpt-4o',
      'provider:openai'
    ])
    expect(buildFilterParams({ userId: 'u1', serviceType: 'llm' })).toEqual(['serviceType:llm', 'userId:u1'])
  })

  it('toFiniteNumber：数字/数字字符串可解析，空值与非数字返回 null', () => {
    expect(toFiniteNumber(12.5)).toBe(12.5)
    expect(toFiniteNumber(' 98.5 ')).toBe(98.5)
    expect(toFiniteNumber('0')).toBe(0)
    expect(toFiniteNumber('')).toBeNull()
    expect(toFiniteNumber('abc')).toBeNull()
    expect(toFiniteNumber(null)).toBeNull()
    expect(toFiniteNumber(undefined)).toBeNull()
    expect(toFiniteNumber(Number.NaN)).toBeNull()
  })

  it('formatMetricNumber：按单位格式化，空值返回 —', () => {
    expect(formatMetricNumber(98.5, 'percent')).toBe('98.50')
    expect(formatMetricNumber(12.5, 'ms')).toBe('12.5')
    expect(formatMetricNumber(12, 'ms')).toBe('12')
    expect(formatMetricNumber(1.2345, 'currency')).toBe('1.2345')
    expect(formatMetricNumber(0.012345, 'currency/request')).toBe('0.012345')
    expect(formatMetricNumber(0.5, 'currency/1k_tokens')).toBe('0.5')
    expect(formatMetricNumber(1234, 'requests')).toBe((1234).toLocaleString())
    expect(formatMetricNumber(1000, 'tokens')).toBe((1000).toLocaleString())
    expect(formatMetricNumber(null, 'percent')).toBe('—')
    expect(formatMetricNumber('abc', 'ms')).toBe('—')
    expect(formatMetricNumber(undefined, 'currency')).toBe('—')
  })

  it('formatMetricValue：percent 与 % 后缀不加空格，其余加一个空格；空值不带单位', () => {
    expect(formatMetricValue(98.5, 'percent', '%')).toBe('98.50%')
    expect(formatMetricValue(12, 'ms', 'ms')).toBe('12 ms')
    expect(formatMetricValue(120, 'requests', '次')).toBe('120 次')
    expect(formatMetricValue(0.012345, 'currency/request', 'USD/次')).toBe('0.012345 USD/次')
    expect(formatMetricValue(null, 'percent', '%')).toBe('—')
    expect(formatMetricValue(5, 'ms', '')).toBe('5')
  })

  it('formatChangePct：正数带加号、两位小数、空值 —', () => {
    expect(formatChangePct(50)).toBe('+50.00%')
    expect(formatChangePct(-12.3)).toBe('-12.30%')
    expect(formatChangePct(0)).toBe('0.00%')
    expect(formatChangePct(null)).toBe('—')
    expect(formatChangePct('')).toBe('—')
  })

  it('formatBucketLabel：T 换成空格并截到分钟', () => {
    expect(formatBucketLabel('2027-01-02T03:00:00')).toBe('2027-01-02 03:00')
    expect(formatBucketLabel('2027-01-02')).toBe('2027-01-02')
  })

  it('unitLabelKey：已知单位映射到 i18n 键，未知返回 null', () => {
    expect(unitLabelKey('requests')).toBe('units.requests')
    expect(unitLabelKey('percent')).toBe('units.percent')
    expect(unitLabelKey('ms')).toBe('units.ms')
    expect(unitLabelKey('tokens')).toBe('units.tokens')
    expect(unitLabelKey('currency')).toBe('units.currency')
    expect(unitLabelKey('currency/request')).toBe('units.currencyPerRequest')
    expect(unitLabelKey('currency/1k_tokens')).toBe('units.currencyPer1kTokens')
    expect(unitLabelKey('unknown')).toBeNull()
  })

  it('METRIC_KEYS：与后端 11 个业务指标一致', () => {
    expect(METRIC_KEYS).toEqual([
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
    ])
  })
})
