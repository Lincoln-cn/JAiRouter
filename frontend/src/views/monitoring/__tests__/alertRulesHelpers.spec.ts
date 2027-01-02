/**
 * 自定义告警规则页纯函数工具单测（v3.13 A4，#2166）。
 */
import { describe, expect, it } from 'vitest'
import type { AlertRuleView } from '@/api/alertRules'
import {
  CURRENCIES,
  EVENT_TYPES,
  METRIC_KEYS,
  OPERATORS,
  SCOPE_TYPES,
  SEVERITIES,
  STATE_NAMES,
  emptyRuleForm,
  formToPayload,
  formatDateTime,
  formatThreshold,
  historyRange,
  isCostMetric,
  ruleToForm,
  toLocalIso,
  validateRuleForm,
  type RuleFormModel
} from '../alertRules'

const validForm = (overrides: Partial<RuleFormModel> = {}): RuleFormModel => ({
  ...emptyRuleForm(),
  name: '请求量过高',
  threshold: 100,
  ...overrides
})

describe('alertRules 纯函数', () => {
  it('枚举清单与后端白名单对齐', () => {
    expect(METRIC_KEYS).toEqual([
      'REQUEST_COUNT',
      'ERROR_RATE',
      'LATENCY_AVG_MS',
      'TOKEN_TOTAL',
      'COST_AMOUNT'
    ])
    expect(OPERATORS).toEqual(['GT', 'GTE', 'LT', 'LTE'])
    expect(SEVERITIES).toEqual(['INFO', 'WARNING', 'CRITICAL'])
    expect(SCOPE_TYPES).toEqual(['GLOBAL', 'API_KEY', 'MODEL', 'PROVIDER', 'SERVICE_TYPE'])
    expect(CURRENCIES).toEqual(['USD', 'CNY', 'EUR', 'JPY', 'GBP'])
    expect(EVENT_TYPES).toEqual(['FIRING', 'RESOLVED'])
    expect(STATE_NAMES).toEqual(['OK', 'PENDING', 'FIRING', 'RESOLVED'])
  })

  it('toLocalIso / historyRange：本地时间不带偏移，历史默认近 days 天', () => {
    const now = new Date(2027, 0, 2, 9, 5, 7)
    expect(toLocalIso(now)).toBe('2027-01-02T09:05:07')
    expect(historyRange(7, now)).toEqual({
      from: '2026-12-26T09:05:07',
      to: '2027-01-02T09:05:07'
    })
    expect(historyRange(1, now).from).toBe('2027-01-01T09:05:07')
  })

  it('formatDateTime：T 换空格并截到分钟，空值 —', () => {
    expect(formatDateTime('2027-01-02T03:04:05')).toBe('2027-01-02 03:04')
    expect(formatDateTime('2027-01-02T03:04')).toBe('2027-01-02 03:04')
    expect(formatDateTime('')).toBe('—')
    expect(formatDateTime(null)).toBe('—')
    expect(formatDateTime(undefined)).toBe('—')
    expect(formatDateTime('2027-01-02')).toBe('2027-01-02')
  })

  it('isCostMetric / formatThreshold', () => {
    expect(isCostMetric('COST_AMOUNT')).toBe(true)
    expect(isCostMetric('REQUEST_COUNT')).toBe(false)
    expect(formatThreshold(12.5)).toBe('12.5')
    expect(formatThreshold('100')).toBe('100')
    expect(formatThreshold(3.14159265)).toBe('3.14159265')
    expect(formatThreshold(null)).toBe('—')
    expect(formatThreshold('')).toBe('—')
    expect(formatThreshold('abc')).toBe('abc')
  })

  it('emptyRuleForm：默认值与后端校验默认值一致', () => {
    expect(emptyRuleForm()).toEqual({
      name: '',
      description: '',
      metric: 'REQUEST_COUNT',
      operator: 'GT',
      threshold: null,
      windowSeconds: 300,
      forSeconds: 0,
      severity: 'WARNING',
      scopeType: 'GLOBAL',
      scopeValue: '',
      cooldownSeconds: 0,
      currency: '',
      version: undefined
    })
  })

  it('ruleToForm：列表行转表单并保留 version，数值字符串转数字', () => {
    const view: AlertRuleView = {
      id: 7,
      name: '错误率过高',
      description: '线上错误率',
      metric: 'ERROR_RATE',
      operator: 'GTE',
      threshold: '5.5',
      windowSeconds: 300,
      forSeconds: 60,
      severity: 'CRITICAL',
      enabled: true,
      scopeType: 'MODEL',
      scopeValue: 'gpt-4o',
      cooldownSeconds: 600,
      currency: null,
      version: 3,
      state: 'FIRING'
    }
    expect(ruleToForm(view)).toEqual({
      name: '错误率过高',
      description: '线上错误率',
      metric: 'ERROR_RATE',
      operator: 'GTE',
      threshold: 5.5,
      windowSeconds: 300,
      forSeconds: 60,
      severity: 'CRITICAL',
      scopeType: 'MODEL',
      scopeValue: 'gpt-4o',
      cooldownSeconds: 600,
      currency: '',
      version: 3
    })
  })

  it('formToPayload：trim、GLOBAL 置空范围值、仅成本指标保留币种、按需带 version', () => {
    expect(
      formToPayload(validForm({ description: '  说明  ', name: '  规则名  ' }))
    ).toEqual({
      name: '规则名',
      description: '说明',
      metric: 'REQUEST_COUNT',
      operator: 'GT',
      threshold: 100,
      windowSeconds: 300,
      forSeconds: 0,
      severity: 'WARNING',
      scopeType: 'GLOBAL',
      scopeValue: null,
      cooldownSeconds: 0,
      currency: null
    })

    expect(
      formToPayload(
        validForm({
          metric: 'COST_AMOUNT',
          scopeType: 'MODEL',
          scopeValue: ' gpt-4o ',
          currency: 'USD',
          version: 5
        })
      )
    ).toMatchObject({
      scopeType: 'MODEL',
      scopeValue: 'gpt-4o',
      currency: 'USD',
      version: 5
    })

    // 非成本指标即使残留币种也不提交
    expect(formToPayload(validForm({ currency: 'EUR' })).currency).toBeNull()
    // GLOBAL 时残留的范围值被丢弃
    expect(formToPayload(validForm({ scopeValue: 'gpt-4o' })).scopeValue).toBeNull()
    // 空白说明 → null
    expect(formToPayload(validForm({ description: '   ' })).description).toBeNull()
  })

  it('validateRuleForm：合法表单通过', () => {
    expect(validateRuleForm(validForm())).toBeNull()
    expect(validateRuleForm(validForm({ metric: 'ERROR_RATE', threshold: 100 }))).toBeNull()
    expect(validateRuleForm(validForm({ metric: 'ERROR_RATE', threshold: 0 }))).toBeNull()
    expect(
      validateRuleForm(validForm({ metric: 'COST_AMOUNT', threshold: 0, currency: 'USD' }))
    ).toBeNull()
    expect(validateRuleForm(validForm({ scopeType: 'MODEL', scopeValue: 'gpt-4o' }))).toBeNull()
    expect(validateRuleForm(validForm({ windowSeconds: 60 }))).toBeNull()
    expect(validateRuleForm(validForm({ windowSeconds: 86400 }))).toBeNull()
    expect(validateRuleForm(validForm({ forSeconds: 0 }))).toBeNull()
    expect(validateRuleForm(validForm({ forSeconds: 86400 }))).toBeNull()
  })

  it('validateRuleForm：名称/说明校验', () => {
    expect(validateRuleForm(validForm({ name: '   ' }))).toBe('alertRules.form.nameRequired')
    expect(validateRuleForm(validForm({ name: 'a'.repeat(129) }))).toBe('alertRules.form.nameTooLong')
    expect(validateRuleForm(validForm({ name: 'a'.repeat(128) }))).toBeNull()
    expect(validateRuleForm(validForm({ description: 'a'.repeat(513) }))).toBe(
      'alertRules.form.descriptionTooLong'
    )
  })

  it('validateRuleForm：阈值校验（必填 / 错误率 0-100 / 成本非负 / 币种必填）', () => {
    expect(validateRuleForm(validForm({ threshold: null }))).toBe('alertRules.form.thresholdRequired')
    expect(validateRuleForm(validForm({ metric: 'ERROR_RATE', threshold: 100.1 }))).toBe(
      'alertRules.form.thresholdErrorRateRange'
    )
    expect(validateRuleForm(validForm({ metric: 'ERROR_RATE', threshold: -1 }))).toBe(
      'alertRules.form.thresholdErrorRateRange'
    )
    expect(validateRuleForm(validForm({ metric: 'COST_AMOUNT', threshold: -0.01 }))).toBe(
      'alertRules.form.thresholdCostNegative'
    )
    expect(validateRuleForm(validForm({ metric: 'COST_AMOUNT', threshold: 1, currency: '' }))).toBe(
      'alertRules.form.currencyRequired'
    )
  })

  it('validateRuleForm：窗口 / 持续时长 / 冷却必须是范围内的整数', () => {
    expect(validateRuleForm(validForm({ windowSeconds: 59 }))).toBe('alertRules.form.windowSecondsInvalid')
    expect(validateRuleForm(validForm({ windowSeconds: 86401 }))).toBe(
      'alertRules.form.windowSecondsInvalid'
    )
    expect(validateRuleForm(validForm({ windowSeconds: 60.5 }))).toBe(
      'alertRules.form.windowSecondsInvalid'
    )
    expect(validateRuleForm(validForm({ forSeconds: -1 }))).toBe('alertRules.form.forSecondsInvalid')
    expect(validateRuleForm(validForm({ forSeconds: 86401 }))).toBe('alertRules.form.forSecondsInvalid')
    expect(validateRuleForm(validForm({ forSeconds: 1.5 }))).toBe('alertRules.form.forSecondsInvalid')
    expect(validateRuleForm(validForm({ cooldownSeconds: -1 }))).toBe(
      'alertRules.form.cooldownSecondsInvalid'
    )
    expect(validateRuleForm(validForm({ cooldownSeconds: 86401 }))).toBe(
      'alertRules.form.cooldownSecondsInvalid'
    )
    expect(validateRuleForm(validForm({ cooldownSeconds: 0.5 }))).toBe(
      'alertRules.form.cooldownSecondsInvalid'
    )
  })

  it('validateRuleForm：非 GLOBAL 范围值必填且 ≤128，枚举字段必填', () => {
    expect(validateRuleForm(validForm({ scopeType: 'MODEL', scopeValue: '  ' }))).toBe(
      'alertRules.form.scopeValueRequired'
    )
    expect(validateRuleForm(validForm({ scopeType: 'MODEL', scopeValue: 'a'.repeat(129) }))).toBe(
      'alertRules.form.scopeValueTooLong'
    )
    expect(validateRuleForm(validForm({ metric: '' }))).toBe('alertRules.form.metricRequired')
    expect(validateRuleForm(validForm({ operator: '' }))).toBe('alertRules.form.operatorRequired')
    expect(validateRuleForm(validForm({ severity: '' }))).toBe('alertRules.form.severityRequired')
    expect(validateRuleForm(validForm({ scopeType: '' }))).toBe('alertRules.form.scopeTypeRequired')
  })
})
