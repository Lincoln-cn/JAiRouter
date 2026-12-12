import { describe, expect, it } from 'vitest'
import { existsSync, readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * Token 用量页的维度覆盖守卫。
 *
 * <p>后端 `/api/token-usage/statistics` 一直返回 `byApiKey` / `byUser` / `byProvider`
 * 三个维度（`TokenUsageStatisticsDTO`），但页面长期只画了「按模型 + 按服务类型」，
 * 于是「按 API Key 聚合」这个能力只存在于 API 里、控制台上看不到。这条守卫把
 * 「三个维度都要被消费」钉住，并顺带守住「三个 tab 用一份模板渲染」，避免以后
 * 复制出三份会各自漂移的表格。</p>
 *
 * <p>这是源码级断言，不 mount 组件：该页依赖 echarts 与图表皮肤，mount 成本高、
 * 且断言会退化成「能渲染」而不是「维度被消费」。</p>
 */

const frontendRoot = ((): string => {
  const cwd = process.cwd()
  if (existsSync(join(cwd, 'src', 'views'))) {
    return cwd
  }
  return join(cwd, 'frontend')
})()

const readText = (relative: string): string =>
  readFileSync(join(frontendRoot, ...relative.split('/')), 'utf8')

const pageSource = readText('src/views/callHistory/TokenUsageStatistics.vue')

const dimensionSection = (lang: string): Record<string, string> => {
  const dict = JSON.parse(readText(`src/locales/${lang}/callHistory.json`)) as {
    callHistory: { tokenUsage: { dimension: Record<string, string> } }
  }
  return dict.callHistory.tokenUsage.dimension
}

describe('Token 用量页：维度覆盖', () => {
  it('byApiKey / byUser / byProvider 三个维度都被页面消费', () => {
    // 用带单词边界的正则而不是 toContain：`byApiKey` 是 `byApiKeyX` 的子串，
    // 子串断言会把「字段名打错」判成通过（本轮 A/B 实测过这一点）。
    for (const field of ['byApiKey', 'byUser', 'byProvider']) {
      expect(pageSource).toMatch(new RegExp(`statistics\\.value\\.${field}\\b`))
    }
  })

  it('三个 tab 由 v-for 用同一份模板渲染', () => {
    expect(pageSource).toContain('v-for="tab in dimensionTabs"')
    expect(pageSource.match(/<el-table v-else :data="tab.rows"/g)?.length).toBe(1)
  })

  it('中文与英文词典的 dimension 段键集合完全一致', () => {
    const zh = Object.keys(dimensionSection('zh-CN')).sort()
    const en = Object.keys(dimensionSection('en-US')).sort()
    expect(zh).toEqual(en)
    expect(zh.length).toBeGreaterThanOrEqual(15)
  })

  it('页面引用的每个 dimension 文案键都存在于词典', () => {
    const referenced = [...pageSource.matchAll(/tokenUsage\.dimension\.(\w+)/g)].map(match => match[1])
    expect(referenced.length).toBeGreaterThan(0)
    const zh = dimensionSection('zh-CN')
    for (const key of referenced) {
      expect(zh, `缺少词典键 dimension.${key}`).toHaveProperty(key)
    }
  })
})
