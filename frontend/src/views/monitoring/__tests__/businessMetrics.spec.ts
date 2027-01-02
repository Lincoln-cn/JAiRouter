/**
 * 业务指标分析页组件测试（v3.13 B3，#2161）。
 *
 * 覆盖：首屏请求参数与渲染、筛选/对比/币种/粒度与维度分布控件、
 * 分页与每页条数、空值与基线不可用提示、错误横幅、自定义范围校验、
 * 空指标拦截、竞态保护（慢的旧汇总不覆盖较新结果）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import zh from '@/locales/zh-CN/businessMetrics.json'

const apiMock = vi.hoisted(() => ({
  getBusinessMetricsCatalog: vi.fn(),
  getBusinessMetricsSummary: vi.fn(),
  getBusinessMetricsTimeseries: vi.fn(),
  getBusinessMetricsBreakdown: vi.fn()
}))
vi.mock('@/api/businessMetrics', () => apiMock)

const echartsMock = vi.hoisted(() => ({ init: vi.fn() }))
vi.mock('echarts', () => echartsMock)

vi.mock('@/composables/useChartSkin', async () => {
  const { ref } = await import('vue')
  return {
    useChartSkin: () => ({
      skin: ref({
        palette: ['#111111', '#222222', '#333333', '#444444'],
        emphasis: '#f56c6c',
        text: '#000000',
        textMuted: '#999999',
        border: '#eeeeee',
        surface: '#ffffff',
        grid: {},
        categoryAxis: {},
        valueAxis: {},
        tooltip: {},
        legend: {}
      })
    })
  }
})

import BusinessMetrics from '../BusinessMetrics.vue'

const i18n = createI18n({
  legacy: false,
  locale: 'zh-CN',
  messages: { 'zh-CN': { ...zh } }
})

const PageSkeletonStub = defineComponent({
  props: { title: { type: String, default: '' } },
  template: '<div class="page-skeleton"><h2>{{ title }}</h2><slot name="actions" /><slot name="toolbar" /><slot /></div>'
})
const Passthrough = defineComponent({
  template: '<div><slot /></div>'
})
const MetricStripStub = defineComponent({
  props: {
    items: { type: Array, default: () => [] },
    loading: { type: Boolean, default: false },
    columns: { type: Number, default: 4 }
  },
  template:
    '<div class="metric-strip" :data-columns="columns"><div v-for="item in items" :key="item.key" class="metric-item"><span class="metric-label">{{ item.label }}</span><span class="metric-value">{{ item.value }}</span><span v-if="item.hint" class="metric-hint">{{ item.hint }}</span></div></div>'
})
const ChartCardStub = defineComponent({
  props: {
    title: { type: String, default: '' },
    loading: { type: Boolean, default: false },
    empty: { type: Boolean, default: false },
    emptyTitle: { type: String, default: '' },
    emptyDescription: { type: String, default: '' },
    height: { type: Number, default: 300 }
  },
  template: '<div class="chart-card"><h3>{{ title }}</h3><slot /><div v-if="empty" class="chart-empty">{{ emptyTitle }}</div></div>'
})
const ButtonStub = defineComponent({
  emits: ['click'],
  template: '<button type="button" @click="$emit(\'click\')"><slot /></button>'
})
const FormStub = defineComponent({
  emits: ['submit'],
  template: '<form @submit.prevent="$emit(\'submit\')"><slot /></form>'
})
const FormItemStub = defineComponent({
  template: '<div class="form-item"><slot /></div>'
})
const InputStub = defineComponent({
  props: { modelValue: { type: String, default: '' } },
  emits: ['update:modelValue'],
  methods: {
    onInput(event: Event) {
      this.$emit('update:modelValue', (event.target as HTMLInputElement).value)
    }
  },
  template: '<input :value="modelValue" @input="onInput" />'
})
const OptionStub = defineComponent({
  props: { value: { type: [String, Number], default: '' }, label: { type: String, default: '' } },
  template: '<option :value="value">{{ label }}</option>'
})
const SelectStub = defineComponent({
  props: { modelValue: { type: [String, Array, Number], default: '' } },
  emits: ['update:modelValue', 'change'],
  methods: {
    onChange(event: Event) {
      const value = (event.target as HTMLSelectElement).value
      this.$emit('update:modelValue', value)
      this.$emit('change', value)
    }
  },
  template: '<select :value="modelValue" @change="onChange"><slot /></select>'
})
const RadioGroupStub = defineComponent({
  emits: ['update:modelValue', 'change'],
  methods: {
    pickCustom() {
      this.$emit('update:modelValue', 'custom')
      this.$emit('change', 'custom')
    }
  },
  template: '<div class="radio-group"><button type="button" class="preset-custom" @click="pickCustom">custom</button><slot /></div>'
})
const DatePickerStub = defineComponent({
  props: { modelValue: { type: String, default: '' } },
  emits: ['update:modelValue'],
  methods: {
    onInput(event: Event) {
      this.$emit('update:modelValue', (event.target as HTMLInputElement).value)
    }
  },
  template: '<input class="date-picker" :value="modelValue" @input="onInput" />'
})
const TableStub = defineComponent({
  props: {
    data: { type: Array, default: () => [] },
    emptyText: { type: String, default: '' }
  },
  template:
    '<div class="table-stub"><div v-for="(row, index) in data" :key="index" class="table-row">{{ row.key }}</div><div v-if="!data.length" class="table-empty">{{ emptyText }}</div></div>'
})
const PaginationStub = defineComponent({
  props: {
    total: { type: Number, default: 0 },
    currentPage: { type: Number, default: 1 },
    pageSize: { type: Number, default: 20 }
  },
  emits: ['current-change', 'size-change'],
  template:
    '<div class="pagination-stub" :data-total="total" :data-current="currentPage" :data-size="pageSize"><button type="button" class="page-next" @click="$emit(\'current-change\', 2)">next</button><button type="button" class="page-size-50" @click="$emit(\'size-change\', 50)">size</button></div>'
})

const stubs = {
  PageSkeleton: PageSkeletonStub,
  MetricStrip: MetricStripStub,
  ChartCard: ChartCardStub,
  FilterBar: Passthrough,
  'el-form': FormStub,
  'el-form-item': FormItemStub,
  'el-input': InputStub,
  'el-select': SelectStub,
  'el-option': OptionStub,
  'el-button': ButtonStub,
  'el-radio-group': RadioGroupStub,
  'el-radio-button': true,
  'el-date-picker': DatePickerStub,
  'el-table': TableStub,
  'el-table-column': true,
  'el-pagination': PaginationStub
}

const mountPage = () =>
  mount(BusinessMetrics, {
    global: { plugins: [i18n], stubs, directives: { loading: () => undefined } }
  })

const metricInfo = (key: string, unit: string) => ({
  key,
  name: key,
  unit,
  source: 'api_call_history',
  retentionDays: 30,
  dimensions: ['serviceType', 'model', 'provider', 'apiKeyId', 'userId'],
  requiresCurrency: unit.startsWith('currency'),
  derived: false,
  expression: '',
  note: ''
})

const CATALOG = [
  metricInfo('request_count', 'requests'),
  metricInfo('success_rate', 'percent'),
  metricInfo('error_rate', 'percent'),
  metricInfo('error_count', 'requests'),
  metricInfo('latency_avg_ms', 'ms'),
  metricInfo('prompt_tokens', 'tokens'),
  metricInfo('completion_tokens', 'tokens'),
  metricInfo('total_tokens', 'tokens'),
  metricInfo('cost_amount', 'currency'),
  metricInfo('cost_per_request', 'currency/request'),
  metricInfo('cost_per_1k_tokens', 'currency/1k_tokens')
]

const RANGE = {
  from: '2027-01-01T00:00:00',
  to: '2027-01-02T00:00:00',
  effectiveFrom: '2027-01-01T00:00:00',
  effectiveTo: '2027-01-02T00:00:00',
  clamped: false
}

const value = (v: number | null, unit: string, sampleCount = 10) => ({ value: v, sampleCount, unit })

const summaryFixture = (overrides: Record<string, unknown> = {}) => ({
  data: {
    range: { ...RANGE, clamped: true },
    currency: 'USD',
    metrics: {
      request_count: value(120, 'requests', 120),
      success_rate: value(98.5, 'percent', 100),
      latency_avg_ms: value(12.5, 'ms', 100),
      cost_amount: value(1.2345, 'currency', 10),
      cost_per_request: value(0.012345, 'currency/request', 10),
      cost_per_1k_tokens: value(0.5, 'currency/1k_tokens', 10)
    },
    comparison: {
      compare: 'prev_period',
      range: { ...RANGE, effectiveFrom: '2026-12-31T00:00:00', effectiveTo: '2027-01-01T00:00:00' },
      metrics: { request_count: { baseline: value(60, 'requests', 60), changePct: 100 } }
    },
    baselineClamped: true,
    baselineUnavailable: false,
    ...overrides
  },
  meta: { timezone: 'Asia/Shanghai', serverTimezone: 'Asia/Shanghai', generatedAt: '2027-01-02T12:00:00' }
})

const timeseriesFixture = (overrides: Record<string, unknown> = {}) => ({
  data: {
    range: { ...RANGE, clamped: true },
    currency: 'USD',
    bucket: 'auto',
    series: {
      request_count: [
        {
          bucketStart: '2027-01-01T00:00:00',
          bucketEnd: '2027-01-01T01:00:00',
          value: 10,
          sampleCount: 10,
          baselineValue: 5,
          changePct: 100
        },
        {
          bucketStart: '2027-01-01T01:00:00',
          bucketEnd: '2027-01-01T02:00:00',
          value: null,
          sampleCount: 0,
          baselineValue: null,
          changePct: null
        }
      ],
      success_rate: [
        { bucketStart: '2027-01-01T00:00:00', bucketEnd: '2027-01-01T01:00:00', value: 99, sampleCount: 10, baselineValue: null }
      ],
      latency_avg_ms: [
        { bucketStart: '2027-01-01T00:00:00', bucketEnd: '2027-01-01T01:00:00', value: 12, sampleCount: 10, baselineValue: null }
      ],
      cost_amount: [
        { bucketStart: '2027-01-01T00:00:00', bucketEnd: '2027-01-01T01:00:00', value: 0.5, sampleCount: 10, baselineValue: null }
      ]
    },
    comparison: { compare: 'prev_period', range: { ...RANGE } },
    baselineClamped: true,
    baselineUnavailable: false,
    ...overrides
  },
  meta: { timezone: 'Asia/Shanghai', serverTimezone: 'Asia/Shanghai' }
})

const breakdownFixture = (overrides: Record<string, unknown> = {}) => ({
  data: {
    range: { ...RANGE, clamped: true },
    currency: 'USD',
    groupBy: 'model',
    rows: [
      {
        key: 'gpt-4o',
        label: 'gpt-4o',
        values: {
          request_count: value(100, 'requests', 100),
          success_rate: value(99, 'percent', 100),
          latency_avg_ms: value(10, 'ms', 100),
          cost_amount: value(1, 'currency', 10)
        }
      }
    ],
    totalElements: 1,
    totalPages: 1,
    page: 0,
    size: 20,
    ...overrides
  },
  meta: { timezone: 'Asia/Shanghai' }
})

let chartMock: { setOption: ReturnType<typeof vi.fn>; resize: ReturnType<typeof vi.fn>; dispose: ReturnType<typeof vi.fn> }

beforeEach(() => {
  vi.clearAllMocks()
  chartMock = { setOption: vi.fn(), resize: vi.fn(), dispose: vi.fn() }
  echartsMock.init.mockReturnValue(chartMock as never)
  apiMock.getBusinessMetricsCatalog.mockResolvedValue(CATALOG)
  apiMock.getBusinessMetricsSummary.mockResolvedValue(summaryFixture())
  apiMock.getBusinessMetricsTimeseries.mockResolvedValue(timeseriesFixture())
  apiMock.getBusinessMetricsBreakdown.mockResolvedValue(breakdownFixture())
})

describe('BusinessMetrics（#2161）', () => {
  it('首屏并发拉取目录/汇总/趋势/分布并按契约传参，渲染指标、基线、提示条与图表', async () => {
    const wrapper = mountPage()
    await flushPromises()
    await flushPromises()

    expect(apiMock.getBusinessMetricsCatalog).toHaveBeenCalledTimes(1)

    const summaryCall = apiMock.getBusinessMetricsSummary.mock.calls[0][0]
    expect(summaryCall.metrics).toEqual([
      'request_count',
      'success_rate',
      'latency_avg_ms',
      'cost_amount',
      'cost_per_request',
      'cost_per_1k_tokens'
    ])
    expect(summaryCall.filters).toEqual([])
    expect(summaryCall.currency).toBe('USD')
    expect(summaryCall.compare).toBeUndefined()
    expect(typeof summaryCall.from).toBe('string')
    expect(typeof summaryCall.to).toBe('string')
    expect(summaryCall.from < summaryCall.to).toBe(true)

    const timeseriesCall = apiMock.getBusinessMetricsTimeseries.mock.calls[0][0]
    expect(timeseriesCall.metrics).toEqual(summaryCall.metrics)
    expect(timeseriesCall.bucket).toBe('auto')
    expect(timeseriesCall.compare).toBeUndefined()

    const breakdownCall = apiMock.getBusinessMetricsBreakdown.mock.calls[0][0]
    expect(breakdownCall).toMatchObject({
      metrics: ['request_count', 'success_rate', 'latency_avg_ms', 'cost_amount'],
      filters: [],
      currency: 'USD',
      groupBy: 'model',
      sortBy: 'value',
      sortOrder: 'desc',
      page: 0,
      size: 20
    })

    expect(wrapper.find('h2').text()).toContain('业务指标分析')
    const text = wrapper.text()
    expect(text).toContain('请求量')
    expect(text).toContain('120 次')
    expect(text).toContain('98.50%')
    expect(text).toContain('单次请求成本')
    expect(text).toContain('0.012345 USD/次')
    expect(text).toContain('0.5 USD/千 Token')
    expect(text).toContain('基线 60 次 (+100.00%)')
    expect(text).toContain('服务器时区：Asia/Shanghai')
    expect(text).toContain('窗口已按数据保留期/当前时间裁剪')
    expect(text).toContain('对比基线窗口已裁剪')
    expect(text).toContain('数据来自已落库的调用历史与 Token 用量表')
    expect(text).toContain('暂不提供分位延迟、QPS 与缓存命中率')

    expect(echartsMock.init).toHaveBeenCalledTimes(1)
    expect(chartMock.setOption).toHaveBeenCalled()
    const option = chartMock.setOption.mock.calls.at(-1)![0] as {
      series: Array<{ name?: string }>
      yAxis: unknown[]
      xAxis: { data: string[] }
    }
    expect(option.series).toHaveLength(5)
    expect(option.series.map((item) => item.name)).toContain('请求量')
    expect(option.series.map((item) => item.name)).toContain('请求量（基线）')
    expect(option.xAxis.data).toEqual(['2027-01-01 00:00', '2027-01-01 01:00'])
    expect(option.yAxis).toHaveLength(4)

    const strips = wrapper.findAllComponents(MetricStripStub)
    expect(strips).toHaveLength(2)
    const summaryItems = strips[0].props('items') as Array<{ key: string; value: string }>
    expect(summaryItems[0]).toMatchObject({ key: 'request_count', value: '120 次' })
    const unitCostItems = strips[1].props('items') as Array<{ key: string; value: string }>
    expect(unitCostItems.map((item) => item.key)).toEqual(['cost_per_request', 'cost_per_1k_tokens'])
    expect(unitCostItems[0].value).toBe('0.012345 USD/次')

    expect(wrapper.findAll('.table-row')).toHaveLength(1)
    expect(wrapper.find('.table-row').text()).toContain('gpt-4o')
  })

  it('筛选/粒度/对比/币种改动后点查询按新参数请求，维度分布控件变化自动重拉', async () => {
    const wrapper = mountPage()
    await flushPromises()
    apiMock.getBusinessMetricsSummary.mockClear()
    apiMock.getBusinessMetricsTimeseries.mockClear()
    apiMock.getBusinessMetricsBreakdown.mockClear()

    const inputs = wrapper.findAll('input')
    expect(inputs).toHaveLength(5)
    await inputs[0].setValue('  llm  ')

    const selects = wrapper.findAll('select')
    expect(selects).toHaveLength(7)
    await selects[1].setValue('day')
    await selects[2].setValue('prev_period')
    await selects[3].setValue('EUR')

    await flushPromises()

    const summaryCall = apiMock.getBusinessMetricsSummary.mock.calls.at(-1)![0]
    expect(summaryCall).toMatchObject({
      filters: ['serviceType:llm'],
      compare: 'prev_period',
      currency: 'EUR'
    })
    const timeseriesCall = apiMock.getBusinessMetricsTimeseries.mock.calls.at(-1)![0]
    expect(timeseriesCall).toMatchObject({
      filters: ['serviceType:llm'],
      compare: 'prev_period',
      currency: 'EUR',
      bucket: 'day'
    })

    const breakdownCall = apiMock.getBusinessMetricsBreakdown.mock.calls.at(-1)![0]
    expect(breakdownCall).toMatchObject({
      metrics: ['request_count', 'success_rate', 'latency_avg_ms', 'cost_amount'],
      filters: ['serviceType:llm'],
      currency: 'EUR',
      groupBy: 'model',
      sortBy: 'value',
      sortOrder: 'desc',
      page: 0
    })

    apiMock.getBusinessMetricsBreakdown.mockClear()
    const selectsBefore = wrapper.findAll('select')
    await selectsBefore[4].setValue('provider')
    await flushPromises()
    expect(apiMock.getBusinessMetricsBreakdown.mock.calls.at(-1)![0]).toMatchObject({
      groupBy: 'provider',
      filters: ['serviceType:llm'],
      currency: 'EUR',
      page: 0
    })

    apiMock.getBusinessMetricsBreakdown.mockClear()
    await wrapper.findAll('select')[5].setValue('name')
    await flushPromises()
    expect(apiMock.getBusinessMetricsBreakdown.mock.calls.at(-1)![0]).toMatchObject({ sortBy: 'name' })

    apiMock.getBusinessMetricsBreakdown.mockClear()
    await wrapper.findAll('select')[6].setValue('asc')
    await flushPromises()
    expect(apiMock.getBusinessMetricsBreakdown.mock.calls.at(-1)![0]).toMatchObject({ sortOrder: 'asc' })
  })

  it('分页与每页条数：当前页转 0 基、改每页大小重置回第一页', async () => {
    const wrapper = mountPage()
    await flushPromises()
    apiMock.getBusinessMetricsBreakdown.mockClear()

    await wrapper.find('.page-next').trigger('click')
    await flushPromises()
    expect(apiMock.getBusinessMetricsBreakdown.mock.calls.at(-1)![0]).toMatchObject({ page: 1, size: 20 })

    await wrapper.find('.page-size-50').trigger('click')
    await flushPromises()
    expect(apiMock.getBusinessMetricsBreakdown.mock.calls.at(-1)![0]).toMatchObject({ page: 0, size: 50 })
  })

  it('基线不可用与全空数据：显示 — 与提示条，图表与表格进入空态，不渲染分页', async () => {
    apiMock.getBusinessMetricsSummary.mockResolvedValue(
      summaryFixture({
        range: { ...RANGE, clamped: false },
        metrics: {
          request_count: value(null, 'requests', 0),
          success_rate: value(null, 'percent', 0),
          latency_avg_ms: value(null, 'ms', 0),
          cost_amount: value(null, 'currency', 0),
          cost_per_request: value(null, 'currency/request', 0),
          cost_per_1k_tokens: value(null, 'currency/1k_tokens', 0)
        },
        comparison: null,
        baselineClamped: false,
        baselineUnavailable: true
      })
    )
    apiMock.getBusinessMetricsTimeseries.mockResolvedValue(
      timeseriesFixture({
        series: {
          request_count: [
            { bucketStart: '2027-01-01T00:00:00', bucketEnd: '2027-01-01T01:00:00', value: null, sampleCount: 0 }
          ],
          success_rate: [],
          latency_avg_ms: [],
          cost_amount: []
        },
        comparison: null,
        baselineClamped: false,
        baselineUnavailable: true
      })
    )
    apiMock.getBusinessMetricsBreakdown.mockResolvedValue(breakdownFixture({ rows: [], totalElements: 0, totalPages: 0 }))

    const wrapper = mountPage()
    await flushPromises()
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('对比基线落在数据保留期之外，本次无对比结果')
    expect(wrapper.find('.metric-value').text()).toBe('—')
    expect(wrapper.find('.chart-empty').text()).toContain('暂无趋势数据')
    expect(wrapper.find('.table-empty').text()).toContain('暂无分组数据')
    expect(wrapper.find('.pagination-stub').exists()).toBe(false)
  })

  it('维度分布请求失败时显示错误横幅，不清空已有汇总', async () => {
    const wrapper = mountPage()
    await flushPromises()
    apiMock.getBusinessMetricsBreakdown.mockRejectedValueOnce(new Error('boom'))

    await wrapper.find('.page-next').trigger('click')
    await flushPromises()

    expect(wrapper.find('.bm-error').text()).toContain('业务指标加载失败：boom')
    expect(wrapper.text()).toContain('120 次')
  })

  it('自定义范围缺值或起止颠倒时不发请求并提示；合法的自定义范围按 from/to 查询', async () => {
    const wrapper = mountPage()
    await flushPromises()
    apiMock.getBusinessMetricsSummary.mockClear()
    apiMock.getBusinessMetricsTimeseries.mockClear()
    apiMock.getBusinessMetricsBreakdown.mockClear()

    await wrapper.find('.preset-custom').trigger('click')
    await flushPromises()
    const dates = wrapper.findAll('.date-picker')
    expect(dates).toHaveLength(2)

    await dates[0].setValue('2027-01-02T10:00:00')
    expect(apiMock.getBusinessMetricsSummary).not.toHaveBeenCalled()
    await dates[1].setValue('2027-01-02T09:00:00')
    await flushPromises()
    expect(wrapper.find('.bm-error').text()).toContain('时间范围无效')
    expect(apiMock.getBusinessMetricsSummary).not.toHaveBeenCalled()

    await dates[1].setValue('2027-01-03T00:00:00')
    await flushPromises()
    expect(apiMock.getBusinessMetricsSummary.mock.calls.at(-1)![0]).toMatchObject({
      from: '2027-01-02T10:00:00',
      to: '2027-01-03T00:00:00'
    })
    expect(apiMock.getBusinessMetricsTimeseries.mock.calls.at(-1)![0]).toMatchObject({
      from: '2027-01-02T10:00:00',
      to: '2027-01-03T00:00:00'
    })
  })

  it('清空指标后查询被拦截并提示至少选择一个指标', async () => {
    const wrapper = mountPage()
    await flushPromises()
    apiMock.getBusinessMetricsSummary.mockClear()

    const selects = wrapper.findAllComponents(SelectStub)
    selects[0].vm.$emit('update:modelValue', [])
    await flushPromises()

    const apply = wrapper.findAll('button').find((button) => button.text().includes('查询'))
    expect(apply).toBeDefined()
    await apply!.trigger('click')
    await flushPromises()

    expect(wrapper.find('.bm-error').text()).toContain('至少选择一个指标')
    expect(apiMock.getBusinessMetricsSummary).not.toHaveBeenCalled()
  })

  it('较慢的旧汇总请求返回后不覆盖较新的结果', async () => {
    let resolveFirst!: (value: unknown) => void
    const first = new Promise((resolve) => {
      resolveFirst = resolve
    })
    apiMock.getBusinessMetricsSummary.mockReset()
    apiMock.getBusinessMetricsSummary.mockReturnValueOnce(first).mockResolvedValue(
      summaryFixture({
        metrics: {
          request_count: value(999, 'requests', 1),
          success_rate: value(99, 'percent', 1),
          latency_avg_ms: value(1, 'ms', 1),
          cost_amount: value(1, 'currency', 1),
          cost_per_request: value(1, 'currency/request', 1),
          cost_per_1k_tokens: value(1, 'currency/1k_tokens', 1)
        }
      })
    )

    const wrapper = mountPage()
    await flushPromises()

    const refresh = wrapper.findAll('button').find((button) => button.text().includes('刷新'))
    expect(refresh).toBeDefined()
    await refresh!.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('999 次')

    resolveFirst(summaryFixture())
    await flushPromises()

    expect(wrapper.text()).toContain('999 次')
    expect(wrapper.text()).not.toContain('120 次')
  })
})
