/**
 * 自定义告警规则页组件测试（v3.13 A4，#2166）。
 *
 * 覆盖：首屏列表与指标目录请求、筛选/重置、分页与每页条数、启停、
 * 删除确认与取消、写权限控制、历史对话框过滤与分页、新建/编辑表单校验与提交、
 * 成本指标切换币种、错误横幅。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import zh from '@/locales/zh-CN/alertRules.json'

const apiMock = vi.hoisted(() => ({
  listAlertRules: vi.fn(),
  createAlertRule: vi.fn(),
  deleteAlertRule: vi.fn(),
  disableAlertRule: vi.fn(),
  enableAlertRule: vi.fn(),
  getAlertRuleHistory: vi.fn(),
  getAlertRuleMetrics: vi.fn(),
  updateAlertRule: vi.fn()
}))
vi.mock('@/api/alertRules', () => apiMock)

const messages = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), warning: vi.fn() }))
vi.mock('element-plus', () => ({ ElMessage: messages }))
vi.mock('@element-plus/icons-vue', () => ({ Plus: {}, Refresh: {} }))

const permissionMock = vi.hoisted(() => ({ hasPermission: vi.fn() }))
vi.mock('@/composables/usePermission', () => ({ usePermission: () => permissionMock }))

import AlertRules from '../AlertRules.vue'

const i18n = createI18n({
  legacy: false,
  locale: 'zh-CN',
  messages: { 'zh-CN': { ...zh } }
})

const PageSkeletonStub = defineComponent({
  props: { title: { type: String, default: '' } },
  template:
    '<div class="page-skeleton"><h2>{{ title }}</h2><slot name="actions" /><slot name="stats" /><slot name="toolbar" /><slot /></div>'
})
const Passthrough = defineComponent({ template: '<div><slot /></div>' })
const FormStub = defineComponent({
  emits: ['submit'],
  template: '<form @submit.prevent="$emit(\'submit\')"><slot /></form>'
})
const FormItemStub = defineComponent({ template: '<div class="form-item"><slot /></div>' })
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
const InputNumberStub = defineComponent({
  props: { modelValue: { type: [Number, String], default: null } },
  emits: ['update:modelValue'],
  methods: {
    onInput(event: Event) {
      const raw = (event.target as HTMLInputElement).value
      this.$emit('update:modelValue', raw === '' ? undefined : Number(raw))
    }
  },
  template: '<input class="number-input" type="number" :value="modelValue ?? \'\'" @input="onInput" />'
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
const SwitchStub = defineComponent({
  props: {
    modelValue: { type: Boolean, default: false },
    disabled: { type: Boolean, default: false },
    loading: { type: Boolean, default: false }
  },
  emits: ['change'],
  template:
    '<button type="button" class="switch-stub" :disabled="disabled" :data-checked="modelValue" @click="$emit(\'change\', !modelValue)"></button>'
})
const ButtonStub = defineComponent({
  emits: ['click'],
  template: '<button type="button" @click="$emit(\'click\')"><slot /></button>'
})
const DatePickerStub = defineComponent({
  props: { modelValue: { type: String, default: '' } },
  emits: ['update:modelValue'],
  template: '<input class="date-picker-stub" :value="modelValue" />'
})
const CardStub = defineComponent({ template: '<div class="el-card-stub"><slot /></div>' })
const TagStub = defineComponent({ template: '<span class="el-tag-stub"><slot /></span>' })
const DrawerStub = defineComponent({
  props: { modelValue: { type: Boolean, default: false }, title: { type: String, default: '' } },
  template:
    '<div v-if="modelValue" class="drawer-stub"><h3 class="drawer-title">{{ title }}</h3><slot /><slot name="footer" /></div>'
})
const DetailDrawerStub = defineComponent({
  props: { modelValue: { type: Boolean, default: false }, title: { type: String, default: '' } },
  emits: ['update:modelValue'],
  template:
    '<div v-if="modelValue" class="detail-drawer-stub"><h3 class="detail-drawer-title">{{ title }}</h3><slot /><slot name="footer" /></div>'
})
const ConfirmActionStub = defineComponent({
  props: { title: { type: String, default: '' }, disabled: { type: Boolean, default: false } },
  emits: ['confirm'],
  template:
    '<span class="confirm-action-stub" :data-title="title"><button type="button" class="confirm-trigger" :disabled="disabled" @click="$emit(\'confirm\')"></button><slot /></span>'
})
const EmptyStateStub = defineComponent({
  props: { title: { type: String, default: '' }, description: { type: String, default: '' } },
  template: '<div class="empty-state-stub"><p>{{ title }}</p><p>{{ description }}</p><slot name="actions" /></div>'
})
const MetricStripStub = defineComponent({
  props: { items: { type: Array, default: () => [] } },
  template:
    '<div class="metric-strip-stub"><span v-for="item in items" :key="item.key" class="metric-stub-item">{{ item.label }}:{{ item.value }}</span></div>'
})
const TableStub = defineComponent({
  props: { data: { type: Array, default: () => [] }, emptyText: { type: String, default: '' } },
  provide() {
    return { tableRows: this }
  },
  template:
    '<div class="el-table-stub"><slot /><div v-if="!data.length" class="el-table-empty">{{ emptyText }}</div></div>'
})
const ColumnStub = defineComponent({
  inject: { tableRows: { from: 'tableRows', default: null } },
  props: { label: { type: String, default: '' } },
  render() {
    const rows: Array<Record<string, unknown>> =
      ((this as unknown as { tableRows?: { data?: Array<Record<string, unknown>> } }).tableRows?.data) ?? []
    const slot = (this.$slots as { default?: (props: { row: Record<string, unknown> }) => unknown }).default
    return h(
      'div',
      { class: 'el-table-column-stub', 'data-label': (this as unknown as { label: string }).label },
      rows.map((row, index) =>
        h('div', { class: 'el-table-cell', key: index }, slot ? (slot({ row }) as never) : '')
      )
    )
  }
})
const PaginationStub = defineComponent({
  props: {
    total: { type: Number, default: 0 },
    currentPage: { type: Number, default: 1 },
    pageSize: { type: Number, default: 20 }
  },
  emits: ['current-change', 'size-change'],
  template:
    '<div class="pagination-stub" :data-total="total" :data-current="currentPage" :data-size="pageSize"><button type="button" class="page-next" @click="$emit(\'current-change\', 2)">next</button><button type="button" class="page-size-50" @click="$emit(\'size-change\', 50)">50</button></div>'
})

const stubs = {
  PageSkeleton: PageSkeletonStub,
  FilterBar: Passthrough,
  'el-form': FormStub,
  'el-form-item': FormItemStub,
  'el-date-picker': DatePickerStub,
  'el-input': InputStub,
  'el-input-number': InputNumberStub,
  'el-select': SelectStub,
  'el-option': OptionStub,
  'el-switch': SwitchStub,
  'el-button': ButtonStub,
  'el-card': CardStub,
  'el-tag': TagStub,
  'el-drawer': DrawerStub,
  'el-table': TableStub,
  'el-table-column': ColumnStub,
  'el-pagination': PaginationStub,
  DetailDrawer: DetailDrawerStub,
  ConfirmAction: ConfirmActionStub,
  EmptyState: EmptyStateStub,
  MetricStrip: MetricStripStub
}

const mountPage = () =>
  mount(AlertRules, {
    global: { plugins: [i18n], stubs, directives: { loading: () => undefined } }
  })

const RULE = {
  id: 7,
  name: '错误率过高',
  description: '线上错误率',
  metric: 'ERROR_RATE',
  operator: 'GTE',
  threshold: 5,
  windowSeconds: 300,
  forSeconds: 60,
  severity: 'CRITICAL',
  enabled: true,
  scopeType: 'MODEL',
  scopeValue: 'gpt-4o',
  cooldownSeconds: 600,
  currency: null,
  createdBy: 'admin',
  updatedBy: 'admin',
  createdAt: '2027-01-01T00:00:00',
  updatedAt: '2027-01-01T00:00:00',
  version: 3,
  state: 'FIRING',
  lastValue: 8.5,
  lastEvaluatedAt: '2027-01-02T11:59:00'
}

const pageFixture = (overrides: Record<string, unknown> = {}) => ({
  content: [RULE],
  totalElements: 1,
  totalPages: 1,
  number: 0,
  size: 20,
  ...overrides
})

const HISTORY_ROW = {
  id: 11,
  ruleId: 7,
  ruleName: '错误率过高',
  severity: 'CRITICAL',
  metric: 'ERROR_RATE',
  operator: 'GTE',
  threshold: 5,
  metricValue: 8.5,
  windowSeconds: 300,
  forSeconds: 60,
  scopeType: 'MODEL',
  scopeValue: 'gpt-4o',
  currency: null,
  windowStart: '2027-01-02T11:55:00',
  windowEnd: '2027-01-02T12:00:00',
  occurredAt: '2027-01-02T12:00:00',
  eventType: 'FIRING',
  reason: 'recovered'
}

const historyFixture = (overrides: Record<string, unknown> = {}) => ({
  content: [HISTORY_ROW],
  totalElements: 1,
  totalPages: 1,
  number: 0,
  size: 20,
  ...overrides
})

const METRICS = [
  { key: 'REQUEST_COUNT', name: '请求量', unit: 'requests', source: 'api_call_history', aggregation: 'COUNT', retentionDays: 30, requiresCurrency: false },
  { key: 'ERROR_RATE', name: '错误率', unit: 'percent', source: 'api_call_history', aggregation: 'RATE', retentionDays: 30, requiresCurrency: false },
  { key: 'LATENCY_AVG_MS', name: '平均延迟', unit: 'ms', source: 'api_call_history', aggregation: 'AVG', retentionDays: 30, requiresCurrency: false },
  { key: 'TOKEN_TOTAL', name: '总 Token', unit: 'tokens', source: 'token_usage', aggregation: 'SUM', retentionDays: 90, requiresCurrency: false },
  { key: 'COST_AMOUNT', name: '成本', unit: 'currency', source: 'token_usage', aggregation: 'SUM', retentionDays: 90, requiresCurrency: true }
]

const byText = (wrapper: ReturnType<typeof mountPage>, text: string) =>
  wrapper.findAll('button').find((button) => button.text().trim() === text)

beforeEach(() => {
  vi.clearAllMocks()
  apiMock.listAlertRules.mockResolvedValue(pageFixture())
  apiMock.getAlertRuleMetrics.mockResolvedValue(METRICS)
  apiMock.getAlertRuleHistory.mockResolvedValue(historyFixture())
  apiMock.enableAlertRule.mockResolvedValue({ ...RULE, enabled: true })
  apiMock.disableAlertRule.mockResolvedValue({ ...RULE, enabled: false })
  apiMock.createAlertRule.mockResolvedValue({ ...RULE, id: 9 })
  apiMock.updateAlertRule.mockResolvedValue(RULE)
  apiMock.deleteAlertRule.mockResolvedValue(undefined)
  permissionMock.hasPermission.mockReturnValue(true)
})

describe('AlertRules（#2166）', () => {
  it('首屏加载指标目录与规则列表，渲染名称、条件、范围、状态、时间与操作按钮', async () => {
    const wrapper = mountPage()
    await flushPromises()

    expect(apiMock.getAlertRuleMetrics).toHaveBeenCalledTimes(1)
    expect(apiMock.listAlertRules).toHaveBeenCalledWith({ page: 0, size: 20 })

    expect(wrapper.find('h2').text()).toContain('自定义告警规则')
    const text = wrapper.text()
    expect(text).toContain('错误率过高')
    expect(text).toContain('线上错误率')
    expect(text).toContain('错误率 大于等于 5%')
    expect(text).toContain('严重')
    expect(text).toContain('模型: gpt-4o')
    expect(text).toContain('触发中')
    expect(text).toContain('2027-01-02 11:59')
    expect(text).not.toContain('—')

    expect(wrapper.find('.ar-error').exists()).toBe(false)
    expect(wrapper.find('.metric-strip-stub').text()).toContain('规则总数:1')
    expect(wrapper.find('.metric-strip-stub').text()).toContain('本页触发中:1')
    expect(byText(wrapper, '新建规则')).toBeDefined()
    expect(byText(wrapper, '编辑')).toBeDefined()
    expect(byText(wrapper, '删除')).toBeDefined()
    expect(byText(wrapper, '历史')).toBeDefined()
    expect(wrapper.find('.pagination-stub').attributes('data-total')).toBe('1')
  })

  it('空列表时渲染 EmptyState 且不显示分页', async () => {
    apiMock.listAlertRules.mockResolvedValue(
      pageFixture({ content: [], totalElements: 0, totalPages: 0 })
    )
    const wrapper = mountPage()
    await flushPromises()

    const empty = wrapper.find('.empty-state-stub')
    expect(empty.exists()).toBe(true)
    expect(empty.text()).toContain('暂无告警规则')
    expect(empty.text()).toContain('新建规则')
    expect(wrapper.find('.pagination-stub').exists()).toBe(false)
  })

  it('筛选条件按契约传参（keyword trim、enabled 字符串转 boolean），重置清空筛选', async () => {
    const wrapper = mountPage()
    await flushPromises()
    apiMock.listAlertRules.mockClear()

    await wrapper.find('input').setValue('  错误  ')
    const selects = wrapper.findAll('select')
    expect(selects).toHaveLength(3)
    await selects[0].setValue('true')
    await selects[1].setValue('CRITICAL')
    await selects[2].setValue('ERROR_RATE')
    await flushPromises()
    expect(apiMock.listAlertRules).not.toHaveBeenCalled()

    await byText(wrapper, '查询')!.trigger('click')
    await flushPromises()
    expect(apiMock.listAlertRules).toHaveBeenCalledWith({
      page: 0,
      size: 20,
      keyword: '错误',
      enabled: true,
      severity: 'CRITICAL',
      metric: 'ERROR_RATE'
    })

    apiMock.listAlertRules.mockClear()
    await byText(wrapper, '重置')!.trigger('click')
    await flushPromises()
    expect(apiMock.listAlertRules).toHaveBeenCalledWith({ page: 0, size: 20 })
  })

  it('分页：当前页转 0 基，改每页条数重置回第一页', async () => {
    const wrapper = mountPage()
    await flushPromises()
    apiMock.listAlertRules.mockClear()

    await wrapper.find('.page-next').trigger('click')
    await flushPromises()
    expect(apiMock.listAlertRules.mock.calls.at(-1)![0]).toMatchObject({ page: 1, size: 20 })

    apiMock.listAlertRules.mockClear()
    await wrapper.find('.page-size-50').trigger('click')
    await flushPromises()
    expect(apiMock.listAlertRules.mock.calls.at(-1)![0]).toMatchObject({ page: 0, size: 50 })
  })

  it('启停开关：先启用后停用，成功后提示并重新加载列表', async () => {
    apiMock.listAlertRules.mockResolvedValueOnce(
      pageFixture({ content: [{ ...RULE, enabled: false, state: 'OK' }] })
    )
    const wrapper = mountPage()
    await flushPromises()

    const toggle = wrapper.find('.switch-stub')
    expect(toggle.attributes('data-checked')).toBe('false')
    await toggle.trigger('click')
    await flushPromises()
    expect(apiMock.enableAlertRule).toHaveBeenCalledWith(7)
    expect(messages.success).toHaveBeenCalledWith('规则已启用')
    expect(apiMock.listAlertRules).toHaveBeenCalledTimes(2)

    const toggleAgain = wrapper.find('.switch-stub')
    expect(toggleAgain.attributes('data-checked')).toBe('true')
    await toggleAgain.trigger('click')
    await flushPromises()
    expect(apiMock.disableAlertRule).toHaveBeenCalledWith(7)
    expect(messages.success).toHaveBeenCalledWith('规则已停用')
  })

  it('删除：需经 ConfirmAction 确认后才调用删除接口并重新加载列表', async () => {
    const wrapper = mountPage()
    await flushPromises()

    const confirmAction = wrapper.find('.confirm-action-stub')
    expect(confirmAction.attributes('data-title')).toContain('错误率过高')
    expect(apiMock.deleteAlertRule).not.toHaveBeenCalled()

    apiMock.listAlertRules.mockClear()
    await confirmAction.find('.confirm-trigger').trigger('click')
    await flushPromises()
    expect(apiMock.deleteAlertRule).toHaveBeenCalledWith(7)
    expect(messages.success).toHaveBeenCalledWith('规则已删除')
    expect(apiMock.listAlertRules).toHaveBeenCalled()
  })

  it('只读权限：隐藏新建/编辑/删除按钮并禁用启停开关，历史仍可查看', async () => {
    permissionMock.hasPermission.mockImplementation((code: string) => code !== 'monitoring:alertrules:write')
    const wrapper = mountPage()
    await flushPromises()

    expect(permissionMock.hasPermission).toHaveBeenCalledWith('monitoring:alertrules:write')
    expect(byText(wrapper, '新建规则')).toBeUndefined()
    expect(byText(wrapper, '编辑')).toBeUndefined()
    expect(byText(wrapper, '删除')).toBeUndefined()
    expect(wrapper.find('.confirm-action-stub').exists()).toBe(false)
    expect(byText(wrapper, '历史')).toBeDefined()
    expect(wrapper.find('.switch-stub').attributes('disabled')).toBeDefined()
  })

  it('历史对话框：按规则 ID 与近 7 天范围请求，事件类型过滤与分页生效，渲染历史行', async () => {
    const wrapper = mountPage()
    await flushPromises()

    await byText(wrapper, '历史')!.trigger('click')
    await flushPromises()
    expect(apiMock.getAlertRuleHistory).toHaveBeenCalledTimes(1)
    const [params, ruleId] = apiMock.getAlertRuleHistory.mock.calls[0]
    expect(ruleId).toBe(7)
    expect(params).toMatchObject({ page: 0, size: 20 })
    expect(typeof params.from).toBe('string')
    expect(typeof params.to).toBe('string')
    expect(params.from < params.to).toBe(true)
    expect(params.eventType).toBeUndefined()

    const dialog = wrapper.find('.detail-drawer-stub')
    expect(dialog.exists()).toBe(true)
    expect(dialog.find('.detail-drawer-title').text()).toContain('错误率过高')
    expect(dialog.find('.detail-drawer-title').text()).toContain('告警历史')
    const text = dialog.text()
    expect(text).toContain('触发')
    expect(text).toContain('2027-01-02 12:00')
    expect(text).toContain('8.5%')
    expect(text).toContain('指标恢复')

    await dialog.find('select').setValue('RESOLVED')
    apiMock.getAlertRuleHistory.mockClear()
    await dialog.findAll('button').find((button) => button.text().trim() === '查询')!.trigger('click')
    await flushPromises()
    const [filtered] = apiMock.getAlertRuleHistory.mock.calls.at(-1)!
    expect(filtered).toMatchObject({ eventType: 'RESOLVED', page: 0, size: 20 })

    apiMock.getAlertRuleHistory.mockClear()
    await dialog.find('.pagination-stub .page-next').trigger('click')
    await flushPromises()
    const [paged] = apiMock.getAlertRuleHistory.mock.calls.at(-1)!
    expect(paged).toMatchObject({ page: 1, size: 20 })
  })

  it('历史请求失败时在抽屉内显示错误横幅', async () => {
    const wrapper = mountPage()
    await flushPromises()
    apiMock.getAlertRuleHistory.mockRejectedValueOnce(new Error('history boom'))

    await byText(wrapper, '历史')!.trigger('click')
    await flushPromises()

    expect(wrapper.find('.detail-drawer-stub .ar-error').text()).toContain('告警历史加载失败：history boom')
  })

  it('新建：空名称被拦截；填好后提交构造正确请求体并关闭抽屉', async () => {
    const wrapper = mountPage()
    await flushPromises()
    await byText(wrapper, '新建规则')!.trigger('click')
    await flushPromises()

    const dialog = wrapper.find('.drawer-stub')
    expect(dialog.find('.drawer-title').text()).toBe('新建告警规则')

    await dialog.findAll('button').find((button) => button.text().trim() === '保存')!.trigger('click')
    await flushPromises()
    expect(dialog.find('.ar-error').text()).toBe('请填写规则名')
    expect(apiMock.createAlertRule).not.toHaveBeenCalled()

    const inputs = dialog.findAll('input')
    expect(inputs).toHaveLength(6)
    await inputs[0].setValue('请求量过高')
    await inputs[1].setValue(' 说明 ')
    await inputs[2].setValue('250')
    await dialog.findAll('button').find((button) => button.text().trim() === '保存')!.trigger('click')
    await flushPromises()

    expect(apiMock.createAlertRule).toHaveBeenCalledWith({
      name: '请求量过高',
      description: '说明',
      metric: 'REQUEST_COUNT',
      operator: 'GT',
      threshold: 250,
      windowSeconds: 300,
      forSeconds: 0,
      severity: 'WARNING',
      scopeType: 'GLOBAL',
      scopeValue: null,
      cooldownSeconds: 0,
      currency: null
    })
    expect(messages.success).toHaveBeenCalledWith('规则已保存')
    expect(wrapper.find('.drawer-stub').exists()).toBe(false)
    expect(apiMock.listAlertRules).toHaveBeenCalled()
  })

  it('编辑：表单回填带 version 的规则字段，保存调用 updateAlertRule 且带乐观锁版本号', async () => {
    const wrapper = mountPage()
    await flushPromises()
    await byText(wrapper, '编辑')!.trigger('click')
    await flushPromises()

    const dialog = wrapper.find('.drawer-stub')
    expect(dialog.find('.drawer-title').text()).toBe('编辑告警规则')
    const inputs = dialog.findAll('input')
    expect(inputs).toHaveLength(7)
    expect((inputs[0].element as HTMLInputElement).value).toBe('错误率过高')
    await inputs[0].setValue('错误率过高-改')

    await dialog.findAll('button').find((button) => button.text().trim() === '保存')!.trigger('click')
    await flushPromises()
    expect(apiMock.updateAlertRule).toHaveBeenCalledTimes(1)
    const [id, payload] = apiMock.updateAlertRule.mock.calls[0]
    expect(id).toBe(7)
    expect(payload).toMatchObject({
      name: '错误率过高-改',
      description: '线上错误率',
      metric: 'ERROR_RATE',
      operator: 'GTE',
      threshold: 5,
      windowSeconds: 300,
      forSeconds: 60,
      severity: 'CRITICAL',
      scopeType: 'MODEL',
      scopeValue: 'gpt-4o',
      cooldownSeconds: 600,
      currency: null,
      version: 3
    })
  })

  it('表单切到成本指标时出现币种选择，未选币种被拦截，选后按币种提交', async () => {
    const wrapper = mountPage()
    await flushPromises()
    await byText(wrapper, '编辑')!.trigger('click')
    await flushPromises()

    const dialog = wrapper.find('.drawer-stub')
    const selects = dialog.findAll('select')
    expect(selects).toHaveLength(4)
    await selects[0].setValue('COST_AMOUNT')
    await flushPromises()
    expect(dialog.findAll('select')).toHaveLength(5)

    await dialog.findAll('button').find((button) => button.text().trim() === '保存')!.trigger('click')
    await flushPromises()
    expect(dialog.find('.ar-error').text()).toBe('成本指标必须选择币种')
    expect(apiMock.updateAlertRule).not.toHaveBeenCalled()

    await dialog.findAll('select')[4].setValue('USD')
    await dialog.findAll('button').find((button) => button.text().trim() === '保存')!.trigger('click')
    await flushPromises()
    expect(apiMock.updateAlertRule).toHaveBeenCalledTimes(1)
    expect(apiMock.updateAlertRule.mock.calls[0][1]).toMatchObject({
      metric: 'COST_AMOUNT',
      currency: 'USD',
      version: 3
    })
  })
})
