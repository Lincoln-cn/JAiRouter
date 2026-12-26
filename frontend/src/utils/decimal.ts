/**
 * 普通十进制字符串的精确展示/比较助手（#2074）。
 *
 * 成本金额在后端是 DECIMAL(18,8)，接口以 JSON 字符串返回；浏览器 Number 只有约 15~16 位
 * 有效数字，直接 Number() 会舍入（例如 9999999999.99999999），因此涉及金额的格式化、比较
 * 都不经过 Number。
 */

const PLAIN_DECIMAL_RE = /^[+-]?\d+(?:\.\d+)?$/

const normalizeSign = (raw: string): { negative: boolean; digits: string } | null => {
  if (typeof raw !== 'string') return null
  const text = raw.trim()
  if (!PLAIN_DECIMAL_RE.test(text)) return null
  const negative = text.startsWith('-')
  const digits = text.replace(/^[+-]/, '')
  return { negative, digits }
}

/**
 * 把普通十进制字符串格式化为带千分位的展示文本（最多 maxFractionDigits 位小数，
 * 四舍五入；至少 minFractionDigits 位，0 <= min <= max）。非法输入原样返回。
 */
export function formatDecimalString(
  raw: string,
  maxFractionDigits: number,
  minFractionDigits = 0
): string {
  const parsed = normalizeSign(raw)
  if (!parsed) return raw

  const max = Math.max(0, Math.trunc(maxFractionDigits))
  const min = Math.min(max, Math.max(0, Math.trunc(minFractionDigits)))
  const [rawInt, rawFrac = ''] = parsed.digits.split('.')
  let intPart = rawInt.replace(/^0+(?=\d)/, '') || '0'
  let fracPart = rawFrac

  if (fracPart.length > max) {
    const kept = fracPart.slice(0, max)
    const roundUp = fracPart.charCodeAt(max) >= 53 // '5'
    if (roundUp) {
      const scaled = (
        BigInt(intPart) * 10n ** BigInt(max) +
        BigInt(kept || '0') +
        1n
      )
        .toString()
        .padStart(max + 1, '0')
      intPart = scaled.slice(0, scaled.length - max)
      fracPart = max === 0 ? '' : scaled.slice(-max)
    } else {
      fracPart = kept
    }
  }

  if (fracPart.length < min) fracPart = fracPart.padEnd(min, '0')
  while (fracPart.length > min && fracPart.endsWith('0')) {
    fracPart = fracPart.slice(0, -1)
  }

  const fraction = fracPart ? `.${fracPart}` : ''
  const isZero = /^0+(?:\.0*)?$/.test(`${intPart}${fraction}`)
  const sign = parsed.negative && !isZero ? '-' : ''
  const grouped = intPart.replace(/\B(?=(\d{3})+(?!\d))/g, ',')
  return `${sign}${grouped}${fraction}`
}

/**
 * 精确比较两个普通十进制字符串（可为负数）。返回负数/a<b、0/相等、正数/a>b；
 * null/undefined/空串/非法值按 0 处理（用于排序兜底）。
 */
export function compareDecimalStrings(
  a: string | null | undefined,
  b: string | null | undefined
): number {
  const parse = (value: string | null | undefined) => {
    const parsed = normalizeSign(value ?? '0')
    if (!parsed) return { negative: false, intPart: '0', fracPart: '' }
    const [rawInt, rawFrac = ''] = parsed.digits.split('.')
    const intPart = rawInt.replace(/^0+(?=\d)/, '') || '0'
    const fracPart = rawFrac.replace(/0+$/, '')
    return {
      negative: parsed.negative && !(intPart === '0' && fracPart === ''),
      intPart,
      fracPart
    }
  }
  const left = parse(a)
  const right = parse(b)

  if (left.negative !== right.negative) return left.negative ? -1 : 1
  const sign = left.negative ? -1 : 1

  if (left.intPart.length !== right.intPart.length) {
    return left.intPart.length < right.intPart.length ? -sign : sign
  }
  if (left.intPart !== right.intPart) {
    return left.intPart < right.intPart ? -sign : sign
  }
  const maxFrac = Math.max(left.fracPart.length, right.fracPart.length)
  const lf = left.fracPart.padEnd(maxFrac, '0')
  const rf = right.fracPart.padEnd(maxFrac, '0')
  if (lf === rf) return 0
  return lf < rf ? -sign : sign
}

/**
 * 把一个非负普通十进制字符串精确右移小数点 places 位（乘以 10^places）。
 * 用于把 utilizationRatio（如 "0.255000"）换算成百分比基数 "25.5000"。
 * 非法输入返回空串。
 */
export function shiftDecimalPointRight(raw: string, places: number): string {
  if (typeof raw !== 'string') return ''
  const text = raw.trim()
  if (!/^\d+(?:\.\d+)?$/.test(text) || places < 0) return ''
  if (places === 0) return text
  const [intPartRaw, fracPart = ''] = text.split('.')
  const digits = intPartRaw + fracPart
  const point = intPartRaw.length + places
  if (point <= 0) {
    return `0.${'0'.repeat(-point)}${digits}`
  }
  if (point >= digits.length) {
    return digits + '0'.repeat(point - digits.length)
  }
  const shiftedInt = digits.slice(0, point).replace(/^0+(?=\d)/, '') || '0'
  const shiftedFrac = digits.slice(point)
  return `${shiftedInt}.${shiftedFrac}`
}
