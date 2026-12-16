import { describe, expect, it } from 'vitest'
import { escapeCsvField, toCsv } from '../csv'

describe('escapeCsvField', () => {
  it('null/undefined 输出空串，普通文本保持原样', () => {
    expect(escapeCsvField(null)).toBe('')
    expect(escapeCsvField(undefined)).toBe('')
    expect(escapeCsvField('chat/completions')).toBe('chat/completions')
  })

  it('含逗号、引号、换行、回车时按 RFC 4180 加引号并翻倍引号', () => {
    expect(escapeCsvField('a,b')).toBe('"a,b"')
    expect(escapeCsvField('a"b')).toBe('"a""b"')
    expect(escapeCsvField('a\nb')).toBe('"a\nb"')
    expect(escapeCsvField('a\rb')).toBe('"a\rb"')
  })

  it('公式前缀（含前导空白后的前缀）前置单引号', () => {
    expect(escapeCsvField('=1+1')).toBe("'=1+1")
    expect(escapeCsvField('+SUM(A1)')).toBe("'+SUM(A1)")
    expect(escapeCsvField('-2+3')).toBe("'-2+3")
    expect(escapeCsvField('@cmd')).toBe("'@cmd")
    expect(escapeCsvField(' =1+1')).toBe("' =1+1")
    expect(escapeCsvField('\t=1+1')).toBe("'\t=1+1")
  })
})

describe('toCsv', () => {
  it('拼接表头与数据行并转义每个字段', () => {
    expect(toCsv(['a', 'b'], [['=1', 'x,y'], [null, 2]])).toBe("a,b\n'=1,\"x,y\"\n,2")
  })
})
