import {defineConfig} from 'vite'
import vue from '@vitejs/plugin-vue'
import {resolve} from 'path'
import AutoImport from 'unplugin-auto-import/vite'
import Components from 'unplugin-vue-components/vite'
import {ElementPlusResolver} from 'unplugin-vue-components/resolvers'

// https://vitejs.dev/config/
export default defineConfig({
  plugins: [
    vue(),
    // importStyle 一律关掉：src/main.ts 已全量引入 element-plus/dist/index.css
    // （配 element-plus/theme-chalk/dark/css-vars.css），按需 resolver 再注入
    // element-plus/es/components/<x>/style/css 属于重复加载，而且每进入一个
    // 尚未访问过的页面都会让 vite 依赖优化器发现「新依赖」→ 打印
    // "optimized dependencies changed. reloading" → 强制整页 reload
    // （用户可见现象：快速跨一级菜单点击时回到「正在加载管理界面」占位页）。
    AutoImport({
      resolvers: [ElementPlusResolver({ importStyle: false })],
      imports: ['vue', 'vue-router', 'pinia'],
      dirs: ['src/stores'],
      dts: 'auto-imports.d.ts'
    }),
    Components({
      resolvers: [ElementPlusResolver({ importStyle: false })],
      dirs: ['src/components'],
      dts: 'components.d.ts'
    }),
  ],
  base: '/admin/',
  build: {
    outDir: 'dist',
    assetsDir: 'assets',
    sourcemap: false,
    minify: 'terser',
    chunkSizeWarningLimit: 1000, // 增加块大小警告限制
    rollupOptions: {
      output: {
        // Vite v8 requires manualChunks to be a function
        manualChunks: (id) => {
          // 核心框架
          if (id.includes('node_modules/vue/dist/') || id.includes('node_modules\\vue\\dist\\')) {
            return 'vue'
          }
          if (id.includes('node_modules/vue-router/dist/') || id.includes('node_modules\\vue-router\\dist\\')) {
            return 'vue-router'
          }
          if (id.includes('node_modules/pinia/dist/') || id.includes('node_modules\\pinia\\dist\\')) {
            return 'pinia'
          }
          // UI框架
          if (id.includes('node_modules/element-plus/') || id.includes('node_modules\\element-plus\\')) {
            return 'element-plus'
          }
          if (id.includes('node_modules/@element-plus/icons-vue/') || id.includes('node_modules\\@element-plus\\icons-vue\\')) {
            return 'element-plus-icons'
          }
          // 图表库
          if (id.includes('node_modules/echarts/') || id.includes('node_modules\\echarts\\')) {
            return 'echarts'
          }
          // 网络请求
          if (id.includes('node_modules/axios/') || id.includes('node_modules\\axios\\')) {
            return 'axios'
          }
          // 国际化
          if (id.includes('node_modules/vue-i18n/') || id.includes('node_modules\\vue-i18n\\')) {
            return 'vue-i18n'
          }
          // 其他 node_modules 放入 vendor
          if (id.includes('node_modules/')) {
            return 'vendor'
          }
        }
      }
    }
  },
  // 依赖优化器默认只扫 index.html，即只预构建首屏依赖。本项目按页面懒加载，
  // 首次进入某个尚未访问过的页面时，其引入的 Element Plus 组件样式会被当成
  // 「新依赖」，一次重新 optimize 就会让 vite 强制整页 reload ——
  // 现象 = 快速跨一级菜单点击时页面回到 index.html 的启动占位、重新加载。
  // 扫全部源码入口并显式纳入大依赖，让预构建在启动时一次做完，运行时不再 reload。
  optimizeDeps: {
    entries: ['index.html', 'src/**/*.{ts,vue}'],
    include: [
      'vue',
      'vue-router',
      'pinia',
      'vue-i18n',
      'axios',
      'element-plus',
      'element-plus/es',
      '@element-plus/icons-vue',
      'echarts',
      'marked',
      'highlight.js',
      'dompurify',
      'sortablejs',
      '@vueuse/core'
    ]
  },
  resolve: {
    alias: {
      '@': resolve(__dirname, 'src')
    }
  },
  server: {
    host: '0.0.0.0',
    port: 3000,
    proxy: {
      '/api': {
        target: process.env.VITE_API_URL || 'http://127.0.0.1:9900',
        changeOrigin: true,
        secure: false,
        configure: (proxy, options) => {
          // 添加请求日志
          proxy.on('proxyReq', (proxyReq, req, _res) => {
            console.log(`[Vite Proxy] Request: ${req.method} ${req.url} -> ${options.target}${req.url}`)
          });
          // 添加响应日志
          proxy.on('proxyRes', (proxyRes, req, _res) => {
            console.log(`[Vite Proxy] Response: ${req.method} ${req.url} -> Status: ${proxyRes.statusCode}`)
          });
          // 添加错误日志
          proxy.on('error', (err, req, _res) => {
            console.error(`[Vite Proxy] Error: ${req.method} ${req.url} ->`, err.message)
          });
        }
      },
      '/v1': {
        target: process.env.VITE_API_URL || 'http://127.0.0.1:9900',
        changeOrigin: true,
        secure: false,
        configure: (proxy, options) => {
          proxy.on('proxyReq', (proxyReq, req, _res) => {
            console.log(`[Vite Proxy] Request: ${req.method} ${req.url} -> ${options.target}${req.url}`)
          });
          proxy.on('proxyRes', (proxyRes, req, _res) => {
            console.log(`[Vite Proxy] Response: ${req.method} ${req.url} -> Status: ${proxyRes.statusCode}`)
          });
          proxy.on('error', (err, req, _res) => {
            console.error(`[Vite Proxy] Error: ${req.method} ${req.url} ->`, err.message)
          });
        }
      }
    }
  },
  define: {
    __VUE_OPTIONS_API__: true,
    __VUE_PROD_DEVTOOLS__: false
  }
})