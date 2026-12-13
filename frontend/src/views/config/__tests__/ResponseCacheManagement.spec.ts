/* eslint-disable vue/require-prop-types -- 下方 stubs 是测试夹具：props 数组只声明要透传的
 * 属性名，不构成任何真实组件的对外契约，逐项补 type 只会让夹具更难读。 */
/**
 * ResponseCacheManagement 加载态区分（#1769）与统计展示（#1783）。
 *
 * 断言点：
 * ① 500 渲染「加载失败」错误条，而不是「未就绪」或空数据；
 * ② 404 仍按「未就绪」渲染；
 * ③ 成功时把 hits/misses/hitRatio 渲染出来（此前只渲染开关）。
 */
import { describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { createPinia } from 'pinia'
import { defineComponent } from 'vue'

import zh from '@/locales/zh-CN/responseCache.json'

const apiMock = vi.hoisted(() => ({
  getCacheStatus: vi.fn(),
  getSemanticCacheStatus: vi.fn(),
  invalidateCache: vi.fn(),
  updateCacheConfig: vi.fn()
}))

vi.mock('@/api/responseCache', () => apiMock)

vi.mock('element-plus', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warning: vi.fn() }
}))

vi.mock('@element-plus/icons-vue', () => ({
  Delete: { template: '<i />' }
}))

import ResponseCacheManagement from '../ResponseCacheManagement.vue'

const i18n = createI18n({
  legacy: false,
  locale: 'zh-CN',
  messages: { 'zh-CN': zh }
})

const snapshot = {
  enabled: true,
  ttlSeconds: 300,
  maxSize: 1000,
  size: 7,
  skipStreaming: true,
  onlyDeterministic: true,
  hits: 2,
  misses: 1,
  hitRatio: 0.6667,
  userIsolation: 'optional'
}

const stubs = {
  ConfigPageShell: defineComponent({
    props: ['title', 'loading', 'saving', 'savingLabel', 'dirtyCount', 'canWrite', 'savePermission'],
    emits: ['refresh', 'save', 'discard'],
    template: '<div class="shell"><slot /></div>'
  }),
  ConfigSectionCard: defineComponent({
    props: ['title', 'error'],
    template: '<div class="section"><slot /><slot name="actions" /></div>'
  }),
  SettingsSwitch: defineComponent({
    props: ['modelValue', 'disabled', 'immediateHint', 'submit'],
    emits: ['update:modelValue'],
    template: '<span class="switch" />'
  }),
  ConfirmAction: defineComponent({
    props: ['title', 'confirmText', 'cancelText', 'type', 'disabled', 'loading'],
    emits: ['confirm'],
    template: '<div class="confirm"><slot /></div>'
  }),
  'el-alert': defineComponent({
    props: ['title', 'description', 'type'],
    template: '<div class="alert" :data-type="type">{{ title }}|{{ description }}<slot /></div>'
  }),
  'el-button': defineComponent({
    emits: ['click'],
    template: '<button @click="$emit(\'click\')"><slot /></button>'
  }),
  'el-input-number': defineComponent({
    props: ['modelValue', 'precision', 'min', 'max', 'step', 'disabled'],
    template: '<input class="ttl-input" :value="modelValue" :data-precision="String(precision)" />'
  }),
  'el-input': defineComponent({ props: ['modelValue'], template: '<input />' }),
  'el-select': defineComponent({ props: ['modelValue'], template: '<div class="select"><slot /></div>' }),
  'el-option': defineComponent({ props: ['label', 'value'], template: '<span class="option">{{ label }}</span>' }),
  'el-tag': defineComponent({ template: '<span class="tag"><slot /></span>' }),
  'el-divider': defineComponent({ template: '<hr />' }),
  'el-descriptions': defineComponent({ template: '<div><slot /></div>' }),
  'el-descriptions-item': defineComponent({ props: ['label'], template: '<div><slot /></div>' })
}

const mountPage = () =>
  mount(ResponseCacheManagement, {
    global: {
      plugins: [i18n, createPinia()],
      stubs,
      directives: { permission: {} }
    }
  })

beforeEach(() => {
  apiMock.getCacheStatus.mockReset()
  apiMock.getSemanticCacheStatus.mockReset()
  apiMock.getSemanticCacheStatus.mockResolvedValue(null)
})

describe('ResponseCacheManagement 加载态', () => {
  it('500 时显示加载失败，而不是「未就绪」或空数据', async () => {
    apiMock.getCacheStatus.mockRejectedValue(
      Object.assign(new Error('boom'), { response: { status: 500 } })
    )

    const wrapper = mountPage()
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('缓存状态加载失败')
    expect(text).toContain('重试')
    expect(text).not.toContain('缓存状态暂未就绪')
  })

  it('404 时按「未就绪」渲染', async () => {
    apiMock.getCacheStatus.mockRejectedValue(
      Object.assign(new Error('not found'), { response: { status: 404 } })
    )

    const wrapper = mountPage()
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('缓存状态暂未就绪')
    expect(text).not.toContain('缓存状态加载失败')
  })

  it('语义缓存接口 500 不冒充「已禁用」，而是给出读取失败提示（issue #1822）', async () => {
    apiMock.getCacheStatus.mockResolvedValue(snapshot)
    apiMock.getSemanticCacheStatus.mockRejectedValue(
      Object.assign(new Error('boom'), { response: { status: 500 } })
    )

    const wrapper = mountPage()
    await flushPromises()

    expect(wrapper.text()).toContain('语义缓存状态读取失败')
    expect(wrapper.findAll('.tag').some((tag) => tag.text().trim() === '-')).toBe(true)
  })

  it('语义缓存接口 404 按「未就绪」显示 -，不显示「已禁用」（issue #1822）', async () => {
    apiMock.getCacheStatus.mockResolvedValue(snapshot)
    apiMock.getSemanticCacheStatus.mockRejectedValue(
      Object.assign(new Error('not found'), { response: { status: 404 } })
    )

    const wrapper = mountPage()
    await flushPromises()

    expect(wrapper.text()).not.toContain('语义缓存状态读取失败')
    expect(wrapper.findAll('.tag').some((tag) => tag.text().trim() === '-')).toBe(true)
  })

  it('成功时渲染命中次数、未命中与命中率', async () => {
    apiMock.getCacheStatus.mockResolvedValue(snapshot)

    const wrapper = mountPage()
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('命中次数: 2')
    expect(text).toContain('未命中: 1')
    expect(text).toContain('66.7%')
  })
})

describe('ResponseCacheManagement 参数约束（#1783）', () => {
  it('TTL 输入框限制为整数', async () => {
    apiMock.getCacheStatus.mockResolvedValue(snapshot)

    const wrapper = mountPage()
    await flushPromises()

    expect(wrapper.find('.ttl-input').attributes('data-precision')).toBe('0')
  })

  it('按服务类型失效只列出会产生缓存的三种类型', async () => {
    apiMock.getCacheStatus.mockResolvedValue(snapshot)

    const wrapper = mountPage()
    await flushPromises()

    const options = wrapper
      .find('.service-type-select')
      .findAll('.option')
      .map((node) => node.text())
    expect(options).toEqual(['chat', 'embedding', 'rerank'])
  })
})
