import { describe, expect, it } from 'vitest'
import { withShare } from '../dimensionShare'

/**
 * 维度排行换算：占比以本维度最大值为基准，Token 降序。
 *
 * <p>这条断言守的是「三个维度共用一套换算」这件事本身——把它们各自再抄一份，
 * 三处迟早会漂移成不同口径。</p>
 */
describe('withShare', () => {
  it('按 Token 降序排列', () => {
    const rows = withShare([
      { name: 'b', requestCount: 1, totalTokens: 10 },
      { name: 'a', requestCount: 3, totalTokens: 90 },
      { name: 'c', requestCount: 2, totalTokens: 50 }
    ])
    expect(rows.map(row => row.name)).toEqual(['a', 'c', 'b'])
  })

  it('占比以本维度最大值为 100%', () => {
    const rows = withShare([
      { name: 'a', requestCount: 1, totalTokens: 200 },
      { name: 'b', requestCount: 1, totalTokens: 50 }
    ])
    expect(rows[0]?.share).toBe(100)
    expect(rows[1]?.share).toBe(25)
  })

  it('全部为 0 时不除零，占比统一为 0', () => {
    const rows = withShare([
      { name: 'a', requestCount: 0, totalTokens: 0 },
      { name: 'b', requestCount: 0, totalTokens: 0 }
    ])
    expect(rows.map(row => row.share)).toEqual([0, 0])
  })

  it('不修改入参数组', () => {
    const input = [
      { name: 'a', requestCount: 1, totalTokens: 1 },
      { name: 'b', requestCount: 1, totalTokens: 9 }
    ]
    withShare(input)
    expect(input.map(row => row.name)).toEqual(['a', 'b'])
  })

  it('空数组返回空数组', () => {
    expect(withShare([])).toEqual([])
  })
})
