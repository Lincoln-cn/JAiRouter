import { describe, expect, it } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'

/**
 * 语言包键覆盖守卫。
 *
 * 背景：2026-12 的新页面（模型价格表、路由行为配置）曾出现「页面文案全部显示成 i18n 键名」——
 * 原因是模型价格表的 JSON 少了命名空间包裹、路由行为配置的命名空间文件根本不存在，
 * 而既有门闩（vue-tsc / vitest 组件用例）都不检查「视图用到的键是否存在」。
 *
 * 判据：视图源码里出现的字面量 t('ns.key') / $t('ns.key') 必须能在 zh-CN 与 en-US 两套语言包里解析到字符串。
 * 只校验字面量：模板字符串与运行时拼接的键无法静态判定，跳过即可（本仓视图均使用字面量）。
 */

const ROOT = path.resolve(__dirname, '../../..')
const LOCALES = path.join(ROOT, 'src/locales')
const LANGS = ['zh-CN', 'en-US'] as const

function loadMessages(lang: string): Record<string, unknown> {
  const dir = path.join(LOCALES, lang)
  const merged: Record<string, unknown> = {}
  for (const file of fs.readdirSync(dir)) {
    if (!file.endsWith('.json')) continue
    Object.assign(merged, JSON.parse(fs.readFileSync(path.join(dir, file), 'utf-8')))
  }
  return merged
}

function walk(dir: string, out: string[] = []): string[] {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    if (entry.name === '__tests__' || entry.name === 'node_modules') continue
    const full = path.join(dir, entry.name)
    if (entry.isDirectory()) walk(full, out)
    else if (/\.(vue|ts)$/.test(entry.name)) out.push(full)
  }
  return out
}

const KEY_PATTERN = /(?:\$t|(?<![\w.])t)\(\s*'([A-Za-z0-9_.]+)'/g

function collectUsedKeys(): Map<string, string[]> {
  const used = new Map<string, string[]>()
  for (const file of walk(path.join(ROOT, 'src'))) {
    const source = fs.readFileSync(file, 'utf-8')
    for (const match of source.matchAll(KEY_PATTERN)) {
      const key = match[1]
      const rel = path.relative(ROOT, file).replace(/\\/g, '/')
      used.set(key, [...(used.get(key) ?? []), rel])
    }
  }
  return used
}

function resolveKey(messages: Record<string, unknown>, key: string): unknown {
  return key.split('.').reduce<unknown>((node, part) => {
    if (node && typeof node === 'object' && part in (node as Record<string, unknown>)) {
      return (node as Record<string, unknown>)[part]
    }
    return undefined
  }, messages)
}

describe('语言包键覆盖', () => {
  const used = collectUsedKeys()
  const messages = Object.fromEntries(LANGS.map(lang => [lang, loadMessages(lang)]))

  it('扫描到足够多的视图键（反空转：扫描逻辑失效时必须失败）', () => {
    expect(used.size).toBeGreaterThan(300)
  })

  it.each(LANGS)('%s 语言包覆盖全部视图键', lang => {
    const missing: string[] = []
    for (const [key, files] of used) {
      if (typeof resolveKey(messages[lang], key) !== 'string') {
        missing.push(`${key}  (${[...new Set(files)].slice(0, 2).join(', ')})`)
      }
    }
    expect(missing.sort(), `${lang} 缺失 ${missing.length} 个键`).toEqual([])
  })

  it('中英语言包键集合一致', () => {
    const keysOf = (lang: string) => {
      const out: string[] = []
      const flat = (node: unknown, prefix: string) => {
        if (!node || typeof node !== 'object') return
        for (const [k, v] of Object.entries(node as Record<string, unknown>)) {
          const key = prefix ? `${prefix}.${k}` : k
          if (typeof v === 'string') out.push(key)
          else flat(v, key)
        }
      }
      flat(messages[lang], '')
      return new Set(out)
    }
    const zh = keysOf('zh-CN')
    const en = keysOf('en-US')
    expect([...zh].filter(k => !en.has(k))).toEqual([])
    expect([...en].filter(k => !zh.has(k))).toEqual([])
  })
})
