/**
 * CSV 字段转义（RFC 4180 + 公式前缀防护）。
 *
 * <p>导出内容里可能含引号、逗号、换行，或以 `=`、`+`、`-`、`@` 开头的文本；
 * 前者会破坏列结构，后者在表格软件里可能被解释成公式（CWE-1236）。</p>
 */
const FORMULA_PREFIXES = ['=', '+', '-', '@', '\t', '\r']
const TRIMMED_FORMULA_PREFIXES = ['=', '+', '-', '@']

export const escapeCsvField = (value: unknown): string => {
  const raw = value === null || value === undefined ? '' : String(value)
  const trimmed = raw.trimStart()
  const needsFormulaPrefix =
    FORMULA_PREFIXES.includes(raw.charAt(0)) ||
    (trimmed.length > 0 && TRIMMED_FORMULA_PREFIXES.includes(trimmed.charAt(0)))
  const safe = needsFormulaPrefix ? `'${raw}` : raw
  if (
    safe.includes(',') ||
    safe.includes('"') ||
    safe.includes('\n') ||
    safe.includes('\r')
  ) {
    return `"${safe.replace(/"/g, '""')}"`
  }
  return safe
}

export const toCsv = (headers: string[], rows: unknown[][]): string =>
  [headers, ...rows].map(row => row.map(escapeCsvField).join(',')).join('\n')
