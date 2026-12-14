/**
 * 页面访问热度页的失败态、竞态保护与空值防护（#1867）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import zh from '@/locales/zh-CN/pageAccessHeat.json'

const apiMock = vi.hoisted(() => ({ getPageViewSummary: vi.fn() }))
vi.mock('@/api/uiAccess', () => apiMock)

import PageAccessHeat from '../PageAccessHeat.vue'

const i18n = createI18n({
  legacy: false,
  locale: 'zh-CN',
  messages: { 'zh-CN': { ...zh } }
})

const Passthrough = defineComponent({
  template: '<div><slot name="actions" /><slot name="stats" /><slot name="toolbar" /><slot /></div>'
})
const EmptyStateStub = defineComponent({
  props: { title: { type: String, default: '' }, description: { type: String, default: '' } },
  template: '<div class="empty"><span class="empty-title">{{ title }}</span><span class="empty-desc">{{ description }}</span><slot name="actions" /></div>'
})
const ButtonStub = defineComponent({
  emits: ['click'],
  template: '<button class="btn" @click="$emit(\'click\')"><slot /></button>'
})
const TableStub = defineComponent({
  props: { data: { type: Array, default: () => [] } },
  template: '<div class="table"><div v-for="(row, index) in data" :key="index" class="row">{{ row.path }}/{{ row.role }}/{{ row.views }}</div><slot v-if="!data.length" name="empty" /></div>'
})

const stubs = {
  PageSkeleton: Passthrough,
  MetricStrip: true,
  EmptyState: EmptyStateStub,
  'el-button': ButtonStub,
  'el-icon': true,
  'el-select': true,
  'el-option': true,
  'el-input': true,
  'el-alert': true,
  'el-table': TableStub,
  'el-table-column': true
}

const mountPage = () => mount(PageAccessHeat, { global: { plugins: [i18n], stubs } })

beforeEach(() => {
  apiMock.getPageViewSummary.mockReset()
})

describe('PageAccessHeat（#1867）', () => {
  it('加载失败显示错误态与重试按钮，而不是伪装成空数据', async () => {
    apiMock.getPageViewSummary.mockRejectedValueOnce(new Error('boom'))
    const wrapper = mountPage()
    await flushPromises()

    expect(wrapper.find('.empty-title').text()).toContain('页面访问热度加载失败')
    expect(wrapper.find('.empty-desc').text()).toContain('boom')
    expect(wrapper.find('.btn').exists()).toBe(true)

    apiMock.getPageViewSummary.mockResolvedValueOnce([
      { path: '/system/page-heat', role: 'admin', views: 3, users: 1 }
    ])
    await wrapper.find('.btn').trigger('click')
    await flushPromises()

    expect(wrapper.find('.empty').exists()).toBe(false)
    expect(wrapper.text()).toContain('/system/page-heat')
  })

  it('较慢的旧请求返回后不覆盖较新的结果', async () => {
    let resolveFirst!: (value: unknown[]) => void
    const first = new Promise<unknown[]>((resolve) => {
      resolveFirst = resolve
    })
    apiMock.getPageViewSummary.mockReturnValueOnce(first).mockResolvedValueOnce([
      { path: '/newer', role: 'admin', views: 2, users: 1 }
    ])

    const wrapper = mountPage()
    await flushPromises()
    const refreshButton = wrapper.findAll('button')[0]
    await refreshButton.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('/newer')

    resolveFirst([{ path: '/older', role: 'admin', views: 1, users: 1 }])
    await flushPromises()

    expect(wrapper.text()).toContain('/newer')
    expect(wrapper.text()).not.toContain('/older')
  })

  it('path/role 为 null 的记录不会让过滤逻辑抛错', async () => {
    apiMock.getPageViewSummary.mockResolvedValue([
      { path: null, role: null, views: 1, users: 1 }
    ])
    const wrapper = mountPage()
    await flushPromises()

    expect(wrapper.find('.empty').exists()).toBe(false)
    expect(wrapper.text()).toContain('/1')
  })
})
