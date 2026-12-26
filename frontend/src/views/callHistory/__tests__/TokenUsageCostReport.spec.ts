/**
 * v3.11 B3（#2058）：Token 使用统计页的成本（按币种）区块。
 *
 * 后端 /api/token-usage/cost-report 给出每币种的金额/请求数/token 数、未定价用量
 * 与本人视图的截断标记。这里锁四件事：报表驱动区块而不是旧 byCostCurrency、
 * 币种桶不相加、未定价/截断必须有可见提示、筛选时间范围原样传给成本接口。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'

const tokenUsageApi = vi.hoisted(() => ({
  getTokenUsageStatistics: vi.fn(),
  getCostReport: vi.fn(),
  getRecentUsage: vi.fn()
}))
const messages = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), warning: vi.fn() }))

vi.mock('@/api/tokenUsage', () => tokenUsageApi)
vi.mock('element-plus', () => ({
  ElMessage: messages
}))
vi.mock('echarts', () => ({ init: vi.fn() }))
vi.mock('@/composables/useChartAutoRefresh', () => ({ useChartAutoRefresh: () => {} }))
vi.mock('@/composables/useChartSkin', () => ({
  useChartSkin: () => ({ skin: { value: { palette: ['#000'] } } })
}))

import TokenUsageStatistics from '@/views/callHistory/TokenUsageStatistics.vue'
import zhMessages from '@/locales/zh-CN/callHistory.json'

const i18n = createI18n({ legacy: false, locale: 'zh-CN', messages: { 'zh-CN': zhMessages } })

const SlotStub = (name: string, slots: string[] = []) =>
  defineComponent({
    name,
    template: `<div class="${name}">${slots.map(s => `<slot name="${s}" />`).join('')}<slot /></div>`
  })

const EmptyStateStub = defineComponent({
  name: 'EmptyState',
  props: {
    title: { type: String, default: '' },
    description: { type: String, default: '' }
  },
  template: '<div class="empty-stub"><span class="empty-title">{{ title }}</span><span class="empty-desc">{{ description }}</span></div>'
})

const TableStub = defineComponent({
  name: 'ElTable',
  props: { data: { type: Array, default: () => [] } },
  setup(props) {
    return () => h('div', { class: 'table-stub' },
      props.data.map((row: unknown, index: number) =>
        h('div', { class: 'table-row', 'data-row-index': index }, JSON.stringify(row))))
  }
})

const stubs = {
  ListPageLayout: SlotStub('list-page-layout', ['header', 'filters']),
  FilterBar: SlotStub('filter-bar'),
  MetricStrip: defineComponent({ name: 'MetricStrip', template: '<div class="metric-stub" />' }),
  ChartCard: defineComponent({ name: 'ChartCard', template: '<div class="chart-card-stub" />' }),
  EmptyState: EmptyStateStub,
  TimeText: defineComponent({ name: 'TimeText', template: '<span />' }),
  'el-row': SlotStub('el-row'),
  'el-col': SlotStub('el-col'),
  'el-form': SlotStub('el-form'),
  'el-form-item': SlotStub('el-form-item'),
  'el-date-picker': defineComponent({ name: 'ElDatePicker', template: '<div class="date-picker-stub" />' }),
  'el-button': defineComponent({ name: 'ElButton', template: '<button><slot /></button>' }),
  'el-card': SlotStub('el-card', ['header']),
  'el-progress': true,
  'el-tabs': SlotStub('el-tabs'),
  'el-tab-pane': SlotStub('el-tab-pane'),
  'el-tag': SlotStub('el-tag'),
  'el-table': TableStub,
  'el-table-column': true
}

const baseStatistics = {
  startTime: '',
  endTime: '',
  totalRequests: 0,
  successfulRequests: 0,
  failedRequests: 0,
  totalTokens: 0,
  totalPromptTokens: 0,
  totalCompletionTokens: 0,
  avgResponseTimeMs: 0,
  successRate: 0,
  byModel: [],
  byServiceType: [],
  byProvider: [],
  byDay: [],
  byWeek: [],
  byMonth: [],
  byHour: [],
  byApiKey: [],
  byUser: [],
  byCostCurrency: []
}

const baseReport = {
  startTime: '2026-12-25T00:00:00',
  endTime: '2026-12-26T00:00:00',
  byCurrency: [],
  unpricedRequestCount: 0,
  unpricedTotalTokens: 0,
  truncated: false
}

const mountPage = async (report: Record<string, unknown> = {},
                         statistics: Record<string, unknown> = {}) => {
  tokenUsageApi.getTokenUsageStatistics.mockResolvedValue({ ...baseStatistics, ...statistics })
  tokenUsageApi.getCostReport.mockResolvedValue({ ...baseReport, ...report })
  tokenUsageApi.getRecentUsage.mockResolvedValue([])
  const wrapper = mount(TokenUsageStatistics, {
    global: { plugins: [i18n], stubs }
  })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
})

describe('TokenUsageStatistics 成本（按币种）区块 #2058', () => {
  it('由 cost-report 驱动：按金额降序展示每个币种，每行带金额、请求数与 token 数', async () => {
    const wrapper = await mountPage(
      {
        byCurrency: [
          { currency: 'CNY', totalCost: '20', requestCount: 3, totalTokens: 300 },
          { currency: 'USD', totalCost: '25', requestCount: 1, totalTokens: 50 }
        ]
      },
      // 旧统计响应里即便带了 byCostCurrency，也不应再是成本区块的数据源
      { byCostCurrency: [{ currency: 'EUR', totalCost: 999 }] }
    )

    const rows = wrapper.findAll('.table-stub .table-row')
    expect(rows).toHaveLength(2)
    expect(rows[0].text()).toContain('USD')
    expect(rows[0].text()).toContain('25')
    expect(rows[0].text()).toContain('1')
    expect(rows[0].text()).toContain('50')
    expect(rows[1].text()).toContain('CNY')
    expect(rows[1].text()).toContain('20')
    expect(rows[1].text()).toContain('300')
    expect(wrapper.text()).not.toContain('EUR')
    // 不同币种不相加
    expect(wrapper.text()).not.toContain('45')
    expect(wrapper.find('[data-testid="cost-unpriced-hint"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="cost-truncated-hint"]').exists()).toBe(false)
  })

  it('未定价用量单独提示，不并入任何币种行', async () => {
    const wrapper = await mountPage({
      byCurrency: [{ currency: 'USD', totalCost: '1.5', requestCount: 1, totalTokens: 100 }],
      unpricedRequestCount: 3,
      unpricedTotalTokens: 75
    })

    const rows = wrapper.findAll('.table-stub .table-row')
    expect(rows).toHaveLength(1)
    expect(rows[0].text()).toContain('USD')
    const hint = wrapper.find('[data-testid="cost-unpriced-hint"]')
    expect(hint.exists()).toBe(true)
    expect(hint.text()).toContain('3 条请求')
    expect(hint.text()).toContain('75 tokens')
    expect(hint.text()).toContain('未定价')
    expect(hint.text()).toContain('未计入以上金额')
    expect(wrapper.find('[data-testid="cost-truncated-hint"]').exists()).toBe(false)
  })

  it('本人视图截断显示提示；只有未定价用量时仍显示未定价提示与空态', async () => {
    const truncated = await mountPage({
      byCurrency: [{ currency: 'USD', totalCost: '2', requestCount: 2, totalTokens: 20 }],
      truncated: true
    })
    const truncatedHint = truncated.find('[data-testid="cost-truncated-hint"]')
    expect(truncatedHint.exists()).toBe(true)
    expect(truncatedHint.text()).toContain('已截断')
    expect(truncatedHint.text()).toContain('最近的部分用量')
    expect(truncatedHint.text()).toContain('金额可能不完整')

    const unpricedOnly = await mountPage({
      byCurrency: [],
      unpricedRequestCount: 2,
      unpricedTotalTokens: 15,
      truncated: true
    })
    const emptyTitles = unpricedOnly.findAll('.empty-title').map(title => title.text())
    expect(emptyTitles.some(title => title.includes('暂无成本数据'))).toBe(true)
    expect(unpricedOnly.find('[data-testid="cost-unpriced-hint"]').text()).toContain('2 条请求')
    expect(unpricedOnly.find('[data-testid="cost-unpriced-hint"]').text()).toContain('15 tokens')
    expect(unpricedOnly.find('[data-testid="cost-truncated-hint"]').exists()).toBe(true)
    expect(unpricedOnly.findAll('.table-stub .table-row')).toHaveLength(0)
  })

  it('筛选时间范围同时传给统计与成本报表接口，保留 ISO-8601 格式', async () => {
    const wrapper = await mountPage()
    const vm = wrapper.vm as unknown as {
      dateRange: [string, string] | null
      loadData: () => Promise<void>
    }
    vi.clearAllMocks()
    tokenUsageApi.getTokenUsageStatistics.mockResolvedValue({ ...baseStatistics })
    tokenUsageApi.getCostReport.mockResolvedValue({ ...baseReport })
    tokenUsageApi.getRecentUsage.mockResolvedValue([])

    vm.dateRange = ['2026-12-01 00:00:00', '2026-12-02 00:00:00']
    await vm.loadData()
    await flushPromises()

    expect(tokenUsageApi.getCostReport).toHaveBeenLastCalledWith(
      '2026-12-01T00:00:00', '2026-12-02T00:00:00')
    expect(tokenUsageApi.getTokenUsageStatistics).toHaveBeenLastCalledWith(
      '2026-12-01T00:00:00', '2026-12-02T00:00:00')
    expect(tokenUsageApi.getRecentUsage).toHaveBeenLastCalledWith(50)
  })

  it('金额排序按十进制字符串精确比较：超出 Number 安全精度时仍能区分大小', async () => {
    const wrapper = await mountPage({
      byCurrency: [
        { currency: 'EUR', totalCost: '9999999999.99999998', requestCount: 1, totalTokens: 1 },
        { currency: 'USD', totalCost: '9999999999.99999999', requestCount: 1, totalTokens: 1 }
      ]
    })
    const rows = wrapper.findAll('.table-stub .table-row')
    expect(rows).toHaveLength(2)
    expect(rows[0].text()).toContain('USD')
    expect(rows[0].text()).toContain('9999999999.99999999')
    expect(rows[1].text()).toContain('EUR')
    expect(rows[1].text()).toContain('9999999999.99999998')
  })

  it('成本报表接口失败时给出错误提示，不抛出未处理异常', async () => {
    const consoleError = vi.spyOn(console, 'error').mockImplementation(() => {})
    tokenUsageApi.getTokenUsageStatistics.mockResolvedValue({ ...baseStatistics })
    tokenUsageApi.getCostReport.mockRejectedValue(new Error('cost-report boom'))
    tokenUsageApi.getRecentUsage.mockResolvedValue([])
    const wrapper = mount(TokenUsageStatistics, { global: { plugins: [i18n], stubs } })
    await flushPromises()

    expect(messages.error).toHaveBeenCalled()
    expect(wrapper.find('[data-testid="cost-unpriced-hint"]').exists()).toBe(false)
    consoleError.mockRestore()
  })
})
