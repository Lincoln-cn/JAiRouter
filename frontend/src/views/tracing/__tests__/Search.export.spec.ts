/**
 * issue #1972：追踪搜索页的列表级导出按钮必须把后端返回的导出内容落成下载，
 * 不能只调用接口再提示“导出请求已提交”。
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

const exportPayload = '{"traces":[{"traceId":"trace-1"}]}'

const ElButtonStub = defineComponent({
  props: { disabled: Boolean, loading: Boolean },
  emits: ['click'],
  template: '<button @click="$emit(\'click\')"><slot /></button>'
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
            '<div><slot name="header" /><slot name="actions" /><slot name="filters" /><slot /></div>'
        },
        FilterBar: { template: '<div><slot /></div>' },
        TimeText: true,
        'el-button': ElButtonStub
      },
      directives: { loading: {} }
    }
  })

describe('tracing Search 列表导出（issue #1972）', () => {
  let clickSpy: ReturnType<typeof vi.spyOn>
  let createObjectURL: ReturnType<typeof vi.fn>
  let revokeObjectURL: ReturnType<typeof vi.fn>

  beforeEach(() => {
    apiMock.getServiceStats.mockResolvedValue({ data: { data: [{ name: 'gateway' }] } })
    apiMock.getRecentTraces.mockResolvedValue({
      data: {
        data: [
          {
            traceId: 'trace-1',
            serviceName: 'gateway',
            operationName: 'GET /v1/chat',
            duration: 12,
            startTime: '2026-12-19T00:00:00Z',
            hasError: false
          }
        ]
      }
    })
    apiMock.exportTraces.mockResolvedValue({
      data: {
        success: true,
        data: {
          recordCount: 1,
          format: 'json',
          data: exportPayload,
          startTime: null,
          endTime: null,
          exportedAt: '2026-12-19T00:00:01Z'
        }
      }
    })
    clickSpy = vi
      .spyOn(HTMLAnchorElement.prototype, 'click')
      .mockImplementation(() => undefined)
    createObjectURL = vi.fn(() => 'blob:trace-export')
    revokeObjectURL = vi.fn()
    Object.defineProperty(URL, 'createObjectURL', {
      configurable: true,
      writable: true,
      value: createObjectURL
    })
    Object.defineProperty(URL, 'revokeObjectURL', {
      configurable: true,
      writable: true,
      value: revokeObjectURL
    })
  })

  afterEach(() => {
    clickSpy.mockRestore()
    vi.clearAllMocks()
  })

  it('点击导出后触发文件下载并写入后端导出的内容', async () => {
    const wrapper = mountPage()
    await flushPromises()
    const exportButton = wrapper.findAll('button').find(button => button.text().trim() === '导出')
    expect(exportButton).toBeTruthy()
    messageMock.success.mockClear()
    messageMock.error.mockClear()

    await exportButton!.trigger('click')
    await flushPromises()

    expect(apiMock.exportTraces).toHaveBeenCalledTimes(1)
    expect(clickSpy).toHaveBeenCalledTimes(1)
    const anchor = clickSpy.mock.instances[0] as unknown as HTMLAnchorElement
    expect(anchor.download).toMatch(/^traces-\d{4}-\d{2}-\d{2}\.json$/)
    expect(anchor.href).toBe('blob:trace-export')
    expect(createObjectURL).toHaveBeenCalledTimes(1)
    const blob = createObjectURL.mock.calls[0][0] as Blob
    expect(blob.type).toContain('application/json')
    expect(await blob.text()).toBe(exportPayload)
    expect(revokeObjectURL).toHaveBeenCalledWith('blob:trace-export')
    expect(messageMock.success).toHaveBeenCalled()
    wrapper.unmount()
  })

  it('后端导出内容缺失时不触发下载并提示失败', async () => {
    const consoleErrorSpy = vi.spyOn(console, 'error').mockImplementation(() => undefined)
    apiMock.exportTraces.mockResolvedValueOnce({
      data: { success: true, data: { recordCount: 0, format: 'json' } }
    })
    const wrapper = mountPage()
    await flushPromises()
    const exportButton = wrapper.findAll('button').find(button => button.text().trim() === '导出')
    messageMock.success.mockClear()
    messageMock.error.mockClear()

    await exportButton!.trigger('click')
    await flushPromises()

    expect(clickSpy).not.toHaveBeenCalled()
    expect(createObjectURL).not.toHaveBeenCalled()
    expect(messageMock.error).toHaveBeenCalled()
    expect(messageMock.success).not.toHaveBeenCalled()
    wrapper.unmount()
    consoleErrorSpy.mockRestore()
  })

  it('CSV 导出按响应格式生成 csv 文件', async () => {
    apiMock.exportTraces.mockResolvedValueOnce({
      data: {
        success: true,
        data: { recordCount: 1, format: 'csv', data: 'traceId,serviceName\ntrace-1,gateway\n' }
      }
    })
    const wrapper = mountPage()
    await flushPromises()
    const exportButton = wrapper.findAll('button').find(button => button.text().trim() === '导出')
    messageMock.success.mockClear()
    messageMock.error.mockClear()

    await exportButton!.trigger('click')
    await flushPromises()

    const anchor = clickSpy.mock.instances[0] as unknown as HTMLAnchorElement
    expect(anchor.download).toMatch(/^traces-\d{4}-\d{2}-\d{2}\.csv$/)
    const blob = createObjectURL.mock.calls[0][0] as Blob
    expect(blob.type).toContain('text/csv')
    expect(await blob.text()).toBe('traceId,serviceName\ntrace-1,gateway\n')
    wrapper.unmount()
  })

  it('导出请求沿用当前搜索的 serviceName、traceId 与 hasError（issue #1984）', async () => {
    const wrapper = mountPage()
    await flushPromises()
    const vm = wrapper.vm as unknown as {
      searchForm: { serviceName: string; traceId: string; hasError: boolean | null }
    }
    vm.searchForm.serviceName = 'gateway'
    vm.searchForm.traceId = 'trace-1'
    vm.searchForm.hasError = true

    const exportButton = wrapper.findAll('button').find(button => button.text().trim() === '导出')
    expect(exportButton).toBeTruthy()
    await exportButton!.trigger('click')
    await flushPromises()

    expect(apiMock.exportTraces).toHaveBeenCalledTimes(1)
    const payload = apiMock.exportTraces.mock.calls[0][0]
    expect(payload).toMatchObject({
      serviceName: 'gateway',
      traceId: 'trace-1',
      hasError: true,
      format: 'json'
    })
    wrapper.unmount()
  })
})
