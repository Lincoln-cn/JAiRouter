/**
 * issue #1976：默认「最近追踪」列表的客户端分页不能在翻页/改每页条数时
 * 漂移成全量搜索接口，否则会丢掉归档合并结果与自观测排除口径。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { defineComponent } from 'vue'

import zhTracing from '@/locales/zh-CN/tracing.json'

const messageMock = vi.hoisted(() => {
  const fn = vi.fn()
  return Object.assign(fn, {
    success: vi.fn(),
    error: vi.fn(),
    warning: vi.fn(),
    info: vi.fn()
  })
})

const apiMock = vi.hoisted(() => ({
  searchTraces: vi.fn(),
  getRecentTraces: vi.fn(),
  getArchivedRecentTraces: vi.fn(),
  getTraceChain: vi.fn(),
  getServiceStats: vi.fn(),
  exportTraces: vi.fn()
}))

vi.mock('element-plus', () => ({ ElMessage: messageMock }))
vi.mock('@element-plus/icons-vue', () => ({
  Refresh: { template: '<i />' },
  Search: { template: '<i />' }
}))
vi.mock('vue-router', () => ({ useRoute: () => ({ query: {} }) }))
vi.mock('echarts', () => ({ init: vi.fn() }))
vi.mock('@/composables/useChartTheme', () => ({
  useChartTheme: () => ({ getChartTheme: () => ({}) })
}))
vi.mock('@/composables/useChartAutoRefresh', () => ({ useChartAutoRefresh: vi.fn() }))
vi.mock('@/api/tracing', () => apiMock)

import Search from '../Search.vue'

const ElButtonStub = defineComponent({
  props: { disabled: Boolean, loading: Boolean },
  emits: ['click'],
  template: '<button @click="$emit(\'click\')"><slot /></button>'
})

const ElPaginationStub = defineComponent({
  name: 'ElPaginationStub',
  props: {
    currentPage: { type: Number, default: 1 },
    pageSize: { type: Number, default: 20 },
    total: { type: Number, default: 0 }
  },
  emits: ['size-change', 'current-change'],
  template: '<div class="el-pagination-stub" />'
})

const elStubs = Object.fromEntries(
  [
    'el-card',
    'el-checkbox',
    'el-date-picker',
    'el-descriptions',
    'el-descriptions-item',
    'el-dialog',
    'el-form',
    'el-form-item',
    'el-icon',
    'el-input',
    'el-link',
    'el-option',
    'el-select',
    'el-tag',
    'el-text'
  ].map(name => [name, { template: '<div><slot /></div>' }])
)
// 表格列模板需要真实的 scoped row，这里不渲染表格内部，聚焦接口调用口径。
elStubs['el-table'] = { template: '<div />' }
elStubs['el-table-column'] = { template: '<div />' }

const mountPage = () =>
  mount(Search, {
    global: {
      plugins: [
        createI18n({
          legacy: false,
          locale: 'zh-CN',
          missingWarn: false,
          fallbackWarn: false,
          messages: { 'zh-CN': zhTracing }
        })
      ],
      stubs: {
        ...elStubs,
        ListPageLayout: {
          template:
            '<div><slot name="header" /><slot name="actions" /><slot name="filters" /><slot name="toolbar" /><slot /><slot name="footer" /><slot name="drawer" /></div>'
        },
        FilterBar: { template: '<div><slot /></div>' },
        TimeText: true,
        'el-button': ElButtonStub,
        'el-pagination': ElPaginationStub
      },
      directives: { loading: {} }
    }
  })

const row = (traceId: string) => ({
  traceId,
  serviceName: 'gateway',
  operationName: 'GET /v1/chat/completions',
  startTime: '2026-12-18T12:00:00Z',
  duration: 12,
  hasError: false,
  spanCount: 2
})

describe('tracing Search 最近追踪分页口径（issue #1976）', () => {
  beforeEach(() => {
    apiMock.searchTraces.mockResolvedValue({
      data: { success: true, data: { traces: [row('search-row')], total: 1, totalPages: 1 } }
    })
    apiMock.getServiceStats.mockResolvedValue({ data: { data: [{ name: 'gateway' }] } })
    const recent = Array.from({ length: 25 }, (_, index) => row(`recent-${index + 1}`))
    apiMock.getRecentTraces.mockResolvedValue({ data: { data: recent } })
    apiMock.getArchivedRecentTraces.mockResolvedValue({ data: { data: [] } })
  })

  afterEach(() => {
    vi.clearAllMocks()
  })

  it('最近列表翻到第 2 页仍走最近列表快照，不改调全量搜索', async () => {
    const wrapper = mountPage()
    await flushPromises()
    expect(apiMock.getRecentTraces).toHaveBeenCalledTimes(1)
    expect(apiMock.searchTraces).not.toHaveBeenCalled()

    const pagination = wrapper.findComponent({ name: 'ElPaginationStub' })
    expect(pagination.exists()).toBe(true)
    await pagination.vm.$emit('current-change', 2)
    await flushPromises()

    expect(apiMock.searchTraces).not.toHaveBeenCalled()
    expect(apiMock.getRecentTraces).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('最近列表修改每页条数按新页大小重取最近列表，不改调全量搜索', async () => {
    const wrapper = mountPage()
    await flushPromises()
    expect(apiMock.getRecentTraces).toHaveBeenCalledWith(100)

    const pagination = wrapper.findComponent({ name: 'ElPaginationStub' })
    await pagination.vm.$emit('size-change', 50)
    await flushPromises()

    expect(apiMock.searchTraces).not.toHaveBeenCalled()
    expect(apiMock.getRecentTraces).toHaveBeenLastCalledWith(250)
    wrapper.unmount()
  })

  it('搜索模式分页仍调用带条件的分页搜索接口', async () => {
    const wrapper = mountPage()
    await flushPromises()
    apiMock.searchTraces.mockClear()

    const searchButton = wrapper.findAll('button').find(button => button.text().trim() === '搜索')
    expect(searchButton).toBeTruthy()
    await searchButton!.trigger('click')
    await flushPromises()
    expect(apiMock.searchTraces).toHaveBeenCalledTimes(1)
    expect(apiMock.searchTraces.mock.calls[0][0]).toMatchObject({ page: 1, size: 20 })

    const pagination = wrapper.findComponent({ name: 'ElPaginationStub' })
    await pagination.vm.$emit('current-change', 2)
    await flushPromises()
    expect(apiMock.searchTraces).toHaveBeenCalledTimes(2)
    expect(apiMock.searchTraces.mock.calls[1][0]).toMatchObject({ page: 2, size: 20 })
    wrapper.unmount()
  })
})
