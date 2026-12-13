import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

// vite.config.ts 是构建期配置，无法在运行时断言其行为，因此这里做静态守卫：
// 一旦有人把 importStyle 改回按需注入、或删掉 optimizeDeps 的全源码扫描，
// 开发服务器就会在进入新页面时重新优化依赖并强制整页 reload
// （现象：快速跨一级菜单点击时回到「正在加载 JAiRouter 管理界面」占位页）。
// vitest 的 cwd 即 frontend/，用它定位配置文件（import.meta.url 在 vite 转换后不可靠）。
const configSource = readFileSync(resolve(process.cwd(), 'vite.config.ts'), 'utf-8')
const mainSource = readFileSync(resolve(process.cwd(), 'src/main.ts'), 'utf-8')

describe('vite 开发服务器配置守卫', () => {
  it('Element Plus 的按需 resolver 必须关闭样式注入', () => {
    // src/main.ts 已全量引入 element-plus/dist/index.css，
    // 按需再注入 element-plus/es/components/<x>/style/css 属重复加载，
    // 且每注入一个新组件样式都会触发一次依赖重优化 + 整页 reload。
    const closed = configSource.match(/ElementPlusResolver\(\{\s*importStyle:\s*false\s*\}\)/g) ?? []
    const bare = configSource.match(/ElementPlusResolver\(\s*\)/g) ?? []
    expect(closed.length).toBe(2)
    expect(bare.length).toBe(0)
    // 显式写 importStyle: true 同样会重新开启按需注入，与全量样式入口重复
    expect(configSource).not.toMatch(/importStyle:\s*true/)
  })

  it('optimizeDeps 必须扫描全部源码入口，避免运行时发现新依赖', () => {
    expect(configSource).toMatch(/optimizeDeps\s*:\s*\{/)
    expect(configSource).toMatch(/src\/\*\*\/\*\.\{ts,vue\}/)
    // 大依赖显式纳入预构建，避免首屏之后再触发 optimize
    for (const dep of ['element-plus', 'vue', 'vue-router', 'pinia', 'echarts']) {
      expect(configSource).toContain(`'${dep}'`)
    }
  })

  it('main.ts 必须保留 Element Plus 全量样式入口（与 importStyle:false 成对）', () => {
    // importStyle:false 的前提是样式由 main.ts 一次性全量引入；
    // 若这里被删掉，组件样式会整体丢失，而构建与单测都不会报错。
    expect(mainSource).toMatch(/element-plus\/dist\/index\.css/)
  })

  it('optimizeDeps 不得把大依赖排除在预构建之外', () => {
    // 排除 element-plus 会让首次进入新页面时重新 optimize 并强制整页 reload。
    expect(configSource).not.toMatch(/exclude\s*:\s*\[[^\]]*['"]element-plus['"]/)
  })
})
