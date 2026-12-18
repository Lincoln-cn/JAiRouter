/**
 * issue #1974：追踪搜索列表的 startTime / endTime 必须按后端接口契约
 * 下发毫秒时间戳，而不是日期选择器产出的本地时间字符串。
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

const ElDatePickerStub = defineComponent({
  name: 'ElDatePickerStub',
  props: { modelValue: { type: Array, default: () => [] } },
  emits: ['update:modelValue'],
  template: '<div class="trace-date-range-picker" />'
})

const elStubs = Object.fromEntries(
  [
    'el-card',
    'el-checkbox',
    'el-descriptions',
    'el-descriptions-item',
    'el-dialog',
    'el-icon',
    'el-input',
    'el-link',
    'el-option',
    'el-pagination',
    'el-select',
    'el-table',
    'el-table-column',
    'el-tag',
    'el-text'
  ].map(name => [name, { template: '<div />' }])
)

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
            '<div><slot name="header" /><slot name="actions" /><slot name="filters" /><slot name="toolbar" /><slot /></div>'
        },
        FilterBar: { template: '<div><slot /></div>' },
        TimeText: true,
        'el-button': ElButtonStub,
        'el-date-picker': ElDatePickerStub,
        'el-form': { template: '<form><slot /></form>' },
        'el-form-item': { template: '<div><slot /></div>' }
      },
      directives: { loading: {} }
    }
  })

describe('tracing Search 时间范围参数（issue #1974）', () => {
  beforeEach(() => {
    apiMock.searchTraces.mockResolvedValue({
      data: { success: true, data: { traces: [], total: 0, totalPages: 0 } }
    })
    apiMock.getServiceStats.mockResolvedValue({ data: { data: [{ name: 'gateway' }] } })
    apiMock.getRecentTraces.mockResolvedValue({ data: { data: [] } })
  })

  afterEach(() => {
    vi.clearAllMocks()
  })

  it('把日期选择器的本地时间字符串转换为毫秒时间戳下发', async () => {
    const wrapper = mountPage()
    await flushPromises()
    apiMock.searchTraces.mockClear()

    const startText = '2026-12-18 00:00:00'
    const endText = '2026-12-18 01:30:15'
    const datePicker = wrapper.findComponent({ name: 'ElDatePickerStub' })
    await datePicker.vm.$emit('update:modelValue', [startText, endText])
    const searchButton = wrapper.findAll('button').find(button => button.text().trim() === '搜索')
    expect(searchButton).toBeTruthy()

    await searchButton!.trigger('click')
    await flushPromises()

    expect(apiMock.searchTraces).toHaveBeenCalledTimes(1)
    const params = apiMock.searchTraces.mock.calls[0][0]
    expect(params.startTime).toBe(new Date(2026, 11, 18, 0, 0, 0).getTime())
    expect(params.endTime).toBe(new Date(2026, 11, 18, 1, 30, 15).getTime())
    expect(typeof params.startTime).toBe('number')
    expect(typeof params.endTime).toBe('number')

    await datePicker.vm.$emit('update:modelValue', [])
    apiMock.searchTraces.mockClear()
    await searchButton!.trigger('click')
    await flushPromises()
    expect(apiMock.searchTraces.mock.calls[0][0]).not.toHaveProperty('startTime')
    expect(apiMock.searchTraces.mock.calls[0][0]).not.toHaveProperty('endTime')
    wrapper.unmount()
  })
})
