/**
 * 自定义告警规则页的纯函数工具（v3.13 主题 A4，issue #2166）。
 *
 * 这些函数不依赖组件实例与 DOM，便于在 Vitest 里直接断言：
 * 枚举清单、表单默认值/转换、前端校验（与后端 AlertRuleValidator 对齐）与时间格式化。
 */
import type { AlertRulePayload, AlertRuleView } from '@/api/alertRules'

/** 后端 AlertRuleMetric 的白名单指标枚举名（顺序即目录顺序）。 */
export const METRIC_KEYS = [
  'REQUEST_COUNT',
  'ERROR_RATE',
  'LATENCY_AVG_MS',
  'TOKEN_TOTAL',
  'COST_AMOUNT'
] as const

export const OPERATORS = ['GT', 'GTE', 'LT', 'LTE'] as const
export const SEVERITIES = ['INFO', 'WARNING', 'CRITICAL'] as const
export const SCOPE_TYPES = ['GLOBAL', 'API_KEY', 'MODEL', 'PROVIDER', 'SERVICE_TYPE'] as const
export const CURRENCIES = ['USD', 'CNY', 'EUR', 'JPY', 'GBP'] as const
export const EVENT_TYPES = ['FIRING', 'RESOLVED'] as const
export const STATE_NAMES = ['OK', 'PENDING', 'FIRING', 'RESOLVED'] as const

export const COST_METRIC = 'COST_AMOUNT'

/** 后端接受的本地时间格式（与 businessMetrics.ts 一致：不带时区偏移的 ISO）。 */
export const toLocalIso = (date: Date): string => {
  const pad = (value: number): string => String(value).padStart(2, '0')
  return (
    `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}` +
    `T${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
  )
}

/** 历史默认范围：最近 days 天（左开右闭的 [now-days, now)）。 */
export const historyRange = (days: number, now: Date): { from: string; to: string } => {
  const start = new Date(now.getTime() - days * 24 * 3600 * 1000)
  return { from: toLocalIso(start), to: toLocalIso(now) }
}

/** 时间显示：`2027-01-02T03:04:05` → `2027-01-02 03:04`；空值返回 `—`。 */
export const formatDateTime = (value?: string | null): string => {
  if (!value) return '—'
  const normalized = value.replace('T', ' ')
  return normalized.length >= 16 ? normalized.slice(0, 16) : normalized
}

export const isCostMetric = (metric: string): boolean => metric === COST_METRIC

/** 阈值数字部分：去掉无意义的尾随零；空值 `—`。 */
export const formatThreshold = (value: unknown): string => {
  if (value === null || value === undefined || value === '') return '—'
  const n = Number(value)
  if (!Number.isFinite(n)) return String(value)
  return n.toLocaleString('en-US', { maximumFractionDigits: 8 })
}

export interface RuleFormModel {
  name: string
  description: string
  metric: string
  operator: string
  threshold: number | null
  windowSeconds: number
  forSeconds: number
  severity: string
  scopeType: string
  scopeValue: string
  cooldownSeconds: number
  currency: string
  version?: number
}

/** 新建规则的默认值（与后端 AlertRuleValidator 的默认值一致）。 */
export const emptyRuleForm = (): RuleFormModel => ({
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

/** 列表行 → 编辑表单（带 version，用于 PUT 乐观锁）。 */
export const ruleToForm = (view: AlertRuleView): RuleFormModel => ({
  name: view.name ?? '',
  description: view.description ?? '',
  metric: view.metric ?? 'REQUEST_COUNT',
  operator: view.operator ?? 'GT',
  threshold: view.threshold === null || view.threshold === undefined ? null : Number(view.threshold),
  windowSeconds: view.windowSeconds ?? 300,
  forSeconds: view.forSeconds ?? 0,
  severity: view.severity ?? 'WARNING',
  scopeType: view.scopeType ?? 'GLOBAL',
  scopeValue: view.scopeValue ?? '',
  cooldownSeconds: view.cooldownSeconds ?? 0,
  currency: view.currency ?? '',
  version: view.version
})

/** 表单 → 请求体：trim、GLOBAL 时 scopeValue 置 null、仅成本指标保留 currency。 */
export const formToPayload = (form: RuleFormModel): AlertRulePayload => {
  const payload: AlertRulePayload = {
    name: form.name.trim(),
    description: form.description.trim() || null,
    metric: form.metric,
    operator: form.operator,
    threshold: Number(form.threshold),
    windowSeconds: Number(form.windowSeconds),
    forSeconds: Number(form.forSeconds),
    severity: form.severity,
    scopeType: form.scopeType,
    scopeValue: form.scopeType === 'GLOBAL' ? null : form.scopeValue.trim() || null,
    cooldownSeconds: Number(form.cooldownSeconds),
    currency: isCostMetric(form.metric) ? form.currency || null : null
  }
  if (form.version !== undefined && form.version !== null) {
    payload.version = form.version
  }
  return payload
}

const isIntegerInRange = (value: unknown, min: number, max: number): boolean =>
  typeof value === 'number' && Number.isInteger(value) && value >= min && value <= max

/**
 * 前端校验（与后端 AlertRuleValidator 同口径）。通过返回 null；
 * 否则返回 i18n 键（`alertRules.form.*`）。
 */
export const validateRuleForm = (form: RuleFormModel): string | null => {
  const name = (form.name ?? '').trim()
  if (!name) return 'alertRules.form.nameRequired'
  if (name.length > 128) return 'alertRules.form.nameTooLong'
  if ((form.description ?? '').length > 512) return 'alertRules.form.descriptionTooLong'
  if (!form.metric) return 'alertRules.form.metricRequired'
  if (!form.operator) return 'alertRules.form.operatorRequired'
  if (
    form.threshold === null ||
    form.threshold === undefined ||
    !Number.isFinite(Number(form.threshold))
  ) {
    return 'alertRules.form.thresholdRequired'
  }
  const threshold = Number(form.threshold)
  if (form.metric === 'ERROR_RATE' && (threshold < 0 || threshold > 100)) {
    return 'alertRules.form.thresholdErrorRateRange'
  }
  if (form.metric === 'COST_AMOUNT' && threshold < 0) {
    return 'alertRules.form.thresholdCostNegative'
  }
  if (!isIntegerInRange(form.windowSeconds, 60, 86400)) {
    return 'alertRules.form.windowSecondsInvalid'
  }
  if (!isIntegerInRange(form.forSeconds, 0, 86400)) return 'alertRules.form.forSecondsInvalid'
  if (!form.severity) return 'alertRules.form.severityRequired'
  if (!form.scopeType) return 'alertRules.form.scopeTypeRequired'
  const scopeValue = (form.scopeValue ?? '').trim()
  if (form.scopeType !== 'GLOBAL') {
    if (!scopeValue) return 'alertRules.form.scopeValueRequired'
    if (scopeValue.length > 128) return 'alertRules.form.scopeValueTooLong'
  }
  if (!isIntegerInRange(form.cooldownSeconds, 0, 86400)) {
    return 'alertRules.form.cooldownSecondsInvalid'
  }
  if (form.metric === 'COST_AMOUNT' && !form.currency) return 'alertRules.form.currencyRequired'
  return null
}
