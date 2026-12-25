/**
 * v3.11 B4（#2059）：成本预算表单的纯校验/归一助手。
 *
 * 后端 CostBudgetRules 的镜像口径（设计 §4）：
 * - 币种白名单与定价模块一致：USD / CNY / EUR / JPY / GBP
 * - 金额必须 > 0，且能放进 DECIMAL(18,8)：最多 8 位小数、最多 10 位整数
 * - scopeId 归一：GLOBAL 固定 '*'，API_KEY 去掉首尾空白
 */

export const COST_BUDGET_CURRENCIES = ['USD', 'CNY', 'EUR', 'JPY', 'GBP'] as const

/**
 * 校验用户输入的限额字符串。
 * 只接受普通十进制正数（不接受负数、科学计数法、千分位、超过 8 位小数）。
 */
export const isValidBudgetLimit = (raw: unknown): boolean => {
  if (typeof raw !== 'string') return false
  const text = raw.trim()
  if (!/^\d+(?:\.\d{1,8})?$/.test(text)) return false

  const [intPart] = text.split('.')
  const normalizedInt = intPart.replace(/^0+(?=\d)/, '')
  if (normalizedInt.length > 10) return false

  return !/^0+(?:\.0+)?$/.test(text)
}

/** 归一预算作用域标识（与后端 CostBudgetRules.normalizeScopeId 同口径） */
export const normalizeScopeId = (scopeType: string, scopeId: string): string =>
  scopeType === 'GLOBAL' ? '*' : scopeId.trim()
