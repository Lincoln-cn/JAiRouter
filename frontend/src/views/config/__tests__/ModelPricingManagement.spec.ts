/**
 * issue #1778：价格页的显示口径。
 *
 * - 单价展示精度（曾用 toFixed(4)，把 0.00015 显示成 0.0002）；
 * - 「已生效档位」指标（不是「当前生效」，同一组合可能有多条历史档）；
 * - 筛选无结果时只显示空态，不再出现「空表 + 空态」同屏；
 * - 删除按钮在请求飞行中禁止重复触发。
 */
import { describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { defineComponent } from 'vue'

const costApi = vi.hoisted(() => ({
  listPricing: vi.fn(),
  upsertPricing: vi.fn(),
  deletePricing: vi.fn()
}))
const messages = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), warning: vi.fn() }))
const routerMock = vi.hoisted(() => ({ replace: vi.fn() }))
const routeMock = vi.hoisted(() => ({ query: {} as Record<string, string> }))

vi.mock('@/api/cost', () => costApi)
vi.mock('vue-router', () => ({ useRoute: () => routeMock, useRouter: () => routerMock }))
vi.mock('@/utils/notifyFailure', () => ({ notifyFailure: vi.fn() }))
vi.mock('@/composables/usePermission', () => ({
  usePermission: () => ({ hasPermission: () => true })
}))
vi.mock('element-plus', () => ({
  ElMessage: messages,
  ElMessageBox: { confirm: vi.fn() }
}))

import { countEffectiveTiers, formatPricePerMillion } from '@/views/config/pricingFormat'
import ModelPricingManagement from '@/views/config/ModelPricingManagement.vue'
import zhMessages from '@/locales/zh-CN/modelPricing.json'

const i18n = createI18n({ legacy: false, locale: 'zh-CN', messages: { 'zh-CN': zhMessages } })

const SlotStub = (name: string, slots: string[] = []) =>
  defineComponent({
    name,
    template: `<div class="${name}">${slots.map(s => `<slot name="${s}" />`).join('')}<slot /></div>`
  })

const EmptyStub = defineComponent({
  name: 'EmptyState',
  props: {
    title: { type: String, default: '' },
    description: { type: String, default: '' },
    icon: { type: String, default: '' }
  },
  template: '<div class="empty-stub">{{ title }}</div>'
})

const TableStub = defineComponent({
  name: 'ElTable',
  props: { data: { type: Array, default: () => [] } },
  template: '<div class="table-stub" />'
})

const ConfirmStub = defineComponent({
  name: 'ConfirmAction',
  props: { loading: { type: Boolean, default: false } },
  emits: ['confirm'],
  template: '<button class="confirm-stub" @click="$emit(\'confirm\')">delete</button>'
})

const mountPage = async (rows: Array<Record<string, unknown>>) => {
  costApi.listPricing.mockResolvedValue(rows)
  const wrapper = mount(ModelPricingManagement, {
    global: {
      plugins: [i18n],
      directives: { loading: { mounted() {}, updated() {}, unmounted() {} }, permission: { mounted() {} } },
      stubs: {
        PageSkeleton: SlotStub('page-skeleton', ['title', 'actions', 'stats', 'toolbar']),
        MetricStrip: defineComponent({
          name: 'MetricStrip',
          props: { items: { type: Array, default: () => [] } },
          template: '<div class="metric-stub" />'
        }),
        EmptyState: EmptyStub,
        ConfirmAction: ConfirmStub,
        'el-table': TableStub,
        'el-table-column': true,
        'el-input': defineComponent({
          name: 'ElInput',
          props: { modelValue: { type: String, default: '' } },
          template: '<input class="input-stub" v-bind="$attrs" />'
        }),
        'el-button': defineComponent({ name: 'ElButton', template: '<button><slot /></button>' }),
        'el-alert': true,
        'el-drawer': true,
        'el-form': true,
        'el-form-item': true,
        'el-date-picker': true,
        'el-input-number': true,
        'el-select': true,
        'el-option': true,
        'el-pagination': true,
        'el-icon': true
      }
    }
  })
  await flushPromises()
  return wrapper
}

describe('pricingFormat', () => {
  it('单价最多保留 8 位小数并裁掉尾零', () => {
    expect(formatPricePerMillion(0.00015)).toBe('0.00015 / 1M')
    expect(formatPricePerMillion(0.00000015)).toBe('0.00000015 / 1M')
    expect(formatPricePerMillion(12)).toBe('12 / 1M')
    expect(formatPricePerMillion(0)).toBe('0 / 1M')
    expect(formatPricePerMillion(null)).toBe('')
  })

  it('已生效档位按 effectiveFrom 统计，不含未来档', () => {
    const now = Date.parse('2026-12-13T00:00:00')
    const rows = [
      { id: 1, effectiveFrom: '2026-01-01T00:00:00' },
      { id: 2, effectiveFrom: '2026-12-01T00:00:00' },
      { id: 3, effectiveFrom: '2027-01-01T00:00:00' }
    ] as never
    expect(countEffectiveTiers(rows, now)).toBe(2)
  })
})

describe('ModelPricingManagement (#1778)', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    routeMock.query = {}
  })

  it('输入框回车触发查询', async () => {
    const wrapper = await mountPage([])
    const vm = wrapper.vm as unknown as { filters: { provider: string } }
    vm.filters.provider = 'deepseek'

    await wrapper.findAll('.input-stub')[0].trigger('keyup.enter')
    await flushPromises()

    expect(costApi.listPricing).toHaveBeenLastCalledWith({ provider: 'deepseek', modelName: '' })
  })

  it('查询把筛选与页码写进 URL，便于刷新复现', async () => {
    const wrapper = await mountPage([])
    const vm = wrapper.vm as unknown as { filters: { provider: string }; handleQuery: () => void }
    vm.filters.provider = 'openai'

    vm.handleQuery()
    await flushPromises()

    expect(routerMock.replace).toHaveBeenLastCalledWith({ query: { provider: 'openai' } })
  })

  it('分页只切展示：25 行第一页 20、第二页 5', async () => {
    const rows = Array.from({ length: 25 }, (_, index) => ({
      id: index + 1,
      provider: 'openai',
      modelName: `gpt-${index}`,
      inputPricePerMillion: 1,
      outputPricePerMillion: 2,
      currency: 'USD',
      effectiveFrom: '2026-01-01T00:00:00'
    }))
    const wrapper = await mountPage(rows)
    const vm = wrapper.vm as unknown as { page: number; pagedRows: unknown[] }

    expect(vm.pagedRows.length).toBe(20)
    vm.page = 2
    await flushPromises()
    expect(vm.pagedRows.length).toBe(5)
  })

  it('改页大小回到第一页并写 URL', async () => {
    const wrapper = await mountPage([])
    const vm = wrapper.vm as unknown as {
      page: number
      pageSize: number
      handleSizeChange: () => void
    }
    vm.page = 3
    vm.pageSize = 50

    vm.handleSizeChange()
    await flushPromises()

    expect(vm.page).toBe(1)
    expect(routerMock.replace).toHaveBeenLastCalledWith({ query: { size: '50' } })
  })

  it('从 URL 恢复筛选与分页', async () => {
    routeMock.query = { provider: 'openai', page: '2', size: '50' }
    const wrapper = await mountPage([])
    const vm = wrapper.vm as unknown as {
      filters: { provider: string }
      page: number
      pageSize: number
    }

    expect(vm.filters.provider).toBe('openai')
    expect(vm.page).toBe(2)
    expect(vm.pageSize).toBe(50)
  })

  it('无数据且未筛选时只显示未配置空态', async () => {
    const wrapper = await mountPage([])
    expect(wrapper.find('.table-stub').exists()).toBe(false)
    expect(wrapper.find('.empty-stub').text()).toContain('暂无可读价格')
  })

  it('有数据时渲染表格', async () => {
    const wrapper = await mountPage([
      { id: 1, provider: 'openai', modelName: 'gpt-4o', inputPricePerMillion: 2.5, outputPricePerMillion: 10, currency: 'USD', effectiveFrom: '2026-01-01T00:00:00' }
    ])
    expect(wrapper.find('.table-stub').exists()).toBe(true)
  })

  it('筛选无结果时不出现「空表 + 空态」同屏', async () => {
    const wrapper = await mountPage([])
    const vm = wrapper.vm as unknown as { filters: { modelName: string }; loadRows: () => Promise<void> }
    vm.filters.modelName = 'not-exist'
    await vm.loadRows()
    await flushPromises()

    expect(wrapper.find('.table-stub').exists()).toBe(false)
    expect(wrapper.find('.empty-stub').text()).toContain('没有匹配')
  })

  it('删除请求飞行中重复确认只发一次 DELETE', async () => {
    let release: (value: void) => void = () => {}
    const wrapper = await mountPage([
      { id: 7, provider: 'openai', modelName: 'gpt-4o', inputPricePerMillion: 1, outputPricePerMillion: 2, currency: 'USD', effectiveFrom: '2026-01-01T00:00:00' }
    ])
    costApi.deletePricing.mockImplementation(() => new Promise<void>((resolve) => { release = resolve }))

    const vm = wrapper.vm as unknown as { handleDelete: (row: { id: number }) => Promise<void> }
    const row = { id: 7 } as never
    void vm.handleDelete(row)
    void vm.handleDelete(row)
    await flushPromises()

    expect(costApi.deletePricing).toHaveBeenCalledTimes(1)

    release()
    await flushPromises()
  })

  it('先发的慢请求不会覆盖后发的响应（#1820）', async () => {
    type Row = {
      id: number
      provider: string
      modelName: string
      inputPricePerMillion: number
      outputPricePerMillion: number
      currency: string
      effectiveFrom: string
    }
    type Deferred<T> = { promise: Promise<T>, resolve: (value: T) => void }
    const deferred = <T,>(): Deferred<T> => {
      let resolve!: (value: T) => void
      const promise = new Promise<T>((r) => { resolve = r })
      return { promise, resolve }
    }
    const slow = deferred<Row[]>()
    const fast = deferred<Row[]>()

    const wrapper = await mountPage([])
    costApi.listPricing
      .mockReturnValueOnce(slow.promise)
      .mockReturnValueOnce(fast.promise)

    const vm = wrapper.vm as unknown as {
      handleQuery: () => void
      rows: Row[]
      loading: boolean
    }
    vm.handleQuery()  // 慢请求
    vm.handleQuery()  // 快请求

    fast.resolve([])
    await flushPromises()
    slow.resolve([{ id: 9, provider: 'openai', modelName: 'gpt-4o', inputPricePerMillion: 1, outputPricePerMillion: 2, currency: 'USD', effectiveFrom: '2026-01-01T00:00:00' }])
    await flushPromises()

    expect(vm.rows).toEqual([])
    expect(vm.loading).toBe(false)
  })
})
