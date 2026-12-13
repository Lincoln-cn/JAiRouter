import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

// vite.config.ts 是构建期配置，无法在运行时断言其行为，因此这里做静态守卫：
// 一旦有人把 importStyle 改回按需注入、或删掉 optimizeDeps 的全源码扫描，
// 开发服务器就会在进入新页面时重新优化依赖并强制整页 reload
// （现象：快速跨一级菜单点击时回到「正在加载 JAiRouter 管理界面」占位页）。
// vitest 的 cwd 即 frontend/，用它定位配置文件（import.meta.url 在 vite 转换后不可靠）。
const configSource = readFileSync(resolve(process.cwd(), 'vite.config.ts'), 'utf-8')

describe('vite 开发服务器配置守卫', () => {
  it('Element Plus 的按需 resolver 必须关闭样式注入', () => {
    // src/main.ts 已全量引入 element-plus/dist/index.css，
    // 按需再注入 element-plus/es/components/<x>/style/css 属重复加载，
    // 且每注入一个新组件样式都会触发一次依赖重优化 + 整页 reload。
    const closed = configSource.match(/ElementPlusResolver\(\{\s*importStyle:\s*false\s*\}\)/g) ?? []
    const bare = configSource.match(/ElementPlusResolver\(\s*\)/g) ?? []
    expect(closed.length).toBe(2)
    expect(bare.length).toBe(0)
  })

  it('optimizeDeps 必须扫描全部源码入口，避免运行时发现新依赖', () => {
    expect(configSource).toMatch(/optimizeDeps\s*:\s*\{/)
    expect(configSource).toMatch(/src\/\*\*\/\*\.\{ts,vue\}/)
    // 大依赖显式纳入预构建，避免首屏之后再触发 optimize
    for (const dep of ['element-plus', 'vue', 'vue-router', 'pinia', 'echarts']) {
      expect(configSource).toContain(`'${dep}'`)
    }
  })
})
