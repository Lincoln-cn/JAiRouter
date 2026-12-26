/**
 * v3.11 B4（#2059）：配额配置页「成本预算」管理卡片。
 *
 * 覆盖：权限显隐、列表展示、新建/编辑参数、表单校验、停用/删除后的刷新与提示。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, defineComponent, h, inject, nextTick, provide } from 'vue'
import type { ComputedRef, PropType } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import type { CostBudget } from '@/api/quota'

const quotaApi = vi.hoisted(() => ({
  getCostBudgets: vi.fn(),
  createCostBudget: vi.fn(),
  updateCostBudget: vi.fn(),
  deleteCostBudget: vi.fn()
}))
const permissionState = vi.hoisted(() => ({ canWrite: true }))
const messages = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn() }))

vi.mock('@/api/quota', () => quotaApi)
vi.mock('@/composables/usePermission', () => ({
  usePermission: () => ({ hasPermission: () => permissionState.canWrite })
}))
vi.mock('element-plus', () => ({ ElMessage: messages }))

import CostBudgetManagementCard from '@/components/quota/CostBudgetManagementCard.vue'
import zhMessages from '@/locales/zh-CN/quotaConfig.json'

const i18n = createI18n({ legacy: false, locale: 'zh-CN', messages: { 'zh-CN': zhMessages } })

const TABLE_DATA = 'CostBudgetTableData'

const SlotStub = (name: string, slots: string[] = []) =>
  defineComponent({
    name,
    template: `<div class="${name}">${slots.map(s => `<slot name="${s}" />`).join('')}<slot /></div>`
  })

const ConfigSectionCardStub = defineComponent({
  name: 'ConfigSectionCard',
  props: {
    title: { type: String, default: '' },
    description: { type: String, default: '' },
    error: { type: String, default: '' }
  },
  template: `<div class="config-section-stub">
    <div class="section-title">{{ title }}</div>
    <div class="section-error">{{ error }}</div>
    <slot name="actions" />
    <slot />
  </div>`
})

const ButtonStub = defineComponent({
  name: 'ElButton',
  props: {
    type: { type: String, default: 'button' },
    size: { type: String, default: '' },
    disabled: Boolean,
    loading: Boolean,
    link: Boolean
  },
  emits: ['click'],
  template: '<button :disabled="disabled" @click="$emit(\'click\', $event)"><slot /></button>'
})

const TableStub = defineComponent({
  name: 'ElTable',
  props: {
    data: { type: Array as PropType<Record<string, unknown>[]>, default: () => [] }
  },
  setup(props, { slots }) {
    provide(TABLE_DATA, computed(() => props.data))
    return () =>
      h('div', { class: 'table-stub' }, [
        ...(slots.default ? slots.default() : []),
        ...(props.data.length === 0 && slots.empty ? slots.empty() : [])
      ])
  }
})

const TableColumnStub = defineComponent({
  name: 'ElTableColumn',
  props: {
    label: { type: String, default: '' },
    prop: { type: String, default: '' },
    width: { type: [String, Number], default: '' },
    minWidth: { type: [String, Number], default: '' },
    align: { type: String, default: '' },
    fixed: { type: [String, Boolean], default: false }
  },
  setup(props, { slots }) {
    const rows = inject<ComputedRef<Record<string, unknown>[]>>(
      TABLE_DATA,
      computed(() => [])
    )
    return () =>
      h(
        'div',
        { class: 'table-column-stub', 'data-label': props.label },
        rows.value.map((row, index) =>
          h(
            'div',
            { class: 'table-cell', 'data-row-index': index },
            slots.default
              ? slots.default({ row, $index: index })
              : String(row[props.prop] ?? '')
          )
        )
      )
  }
})

const ConfirmActionStub = defineComponent({
  name: 'ConfirmAction',
  props: {
    title: { type: String, default: '' },
    width: { type: Number, default: 0 },
    confirmText: { type: String, default: '' },
    cancelText: { type: String, default: '' },
    type: { type: String, default: 'primary' },
    disabled: Boolean,
    loading: Boolean
  },
  emits: ['confirm'],
  template: `<span class="confirm-action-stub" :data-title="title" :data-disabled="String(disabled)" :data-loading="String(loading)">
    <slot />
    <button class="confirm-delete-btn" :disabled="disabled || loading" @click="$emit('confirm')">confirm</button>
  </span>`
})

const DetailDrawerStub = defineComponent({
  name: 'DetailDrawer',
  props: {
    modelValue: Boolean,
    title: { type: String, default: '' },
    width: { type: [String, Number], default: 480 },
    loading: Boolean
  },
  emits: ['update:modelValue'],
  template: `<div v-if="modelValue" class="detail-drawer-stub">
    <div class="drawer-title">{{ title }}</div>
    <slot />
    <slot name="footer" />
  </div>`
})

const EmptyStateStub = defineComponent({
  name: 'EmptyState',
  props: {
    icon: { type: String, default: '' },
    title: { type: String, default: '' },
    description: { type: String, default: '' }
  },
  template: '<div class="empty-stub">{{ title }}|{{ description }}</div>'
})

const stubs = {
  ConfigSectionCard: ConfigSectionCardStub,
  ConfirmAction: ConfirmActionStub,
  DetailDrawer: DetailDrawerStub,
  EmptyState: EmptyStateStub,
  'el-button': ButtonStub,
  'el-skeleton': defineComponent({ name: 'ElSkeleton', template: '<div class="skeleton-stub" />' }),
  'el-table': TableStub,
  'el-table-column': TableColumnStub,
  'el-tag': SlotStub('el-tag'),
  'el-form': SlotStub('el-form'),
  'el-form-item': defineComponent({
    name: 'ElFormItem',
    props: { label: { type: String, default: '' } },
    template: '<div class="form-item-stub"><span class="form-item-label">{{ label }}</span><slot /></div>'
  }),
  'el-select': defineComponent({
    name: 'ElSelect',
    props: { modelValue: { type: [String, Array, Boolean], default: '' } },
    emits: ['update:modelValue', 'change'],
    template: `<select :value="modelValue" @change="$emit('update:modelValue', $event.target.value); $emit('change', $event.target.value)"><slot /></select>`
  }),
  'el-option': defineComponent({
    name: 'ElOption',
    props: { label: { type: String, default: '' }, value: { type: [String, Number, Boolean], default: '' } },
    template: '<option :value="value">{{ label }}</option>'
  }),
  'el-input': defineComponent({
    name: 'ElInput',
    props: { modelValue: { type: String, default: '' }, placeholder: { type: String, default: '' } },
    emits: ['update:modelValue'],
    template: `<input :value="modelValue" :placeholder="placeholder" @input="$emit('update:modelValue', $event.target.value)" />`
  }),
  'el-switch': defineComponent({
    name: 'ElSwitch',
    props: { modelValue: Boolean },
    emits: ['update:modelValue'],
    template: `<input type="checkbox" class="switch-stub" :checked="modelValue" @change="$emit('update:modelValue', $event.target.checked)" />`
  })
}

const sampleBudgets: CostBudget[] = [
  {
    id: 1,
    scopeType: 'GLOBAL',
    scopeId: '*',
    period: 'DAILY',
    currency: 'USD',
    limitAmount: '100',
    enabled: true,
    createdAt: '2026-12-26T00:00:00',
    updatedAt: '2026-12-26T00:00:00'
  },
  {
    id: 2,
    scopeType: 'API_KEY',
    scopeId: 'key-1',
    period: 'MONTHLY',
    currency: 'CNY',
    limitAmount: '1234.5',
    enabled: false,
    createdAt: '2026-12-26T00:00:00',
    updatedAt: '2026-12-26T00:00:00'
  }
]

interface BudgetFormVm {
  scopeType: string
  scopeId: string
  period: string
  currency: string
  limitAmount: string
  enabled: boolean
}

interface ComponentVm {
  form: BudgetFormVm
  editorVisible: boolean
  formError: string
  openCreate: () => void
  openEdit: (row: CostBudget) => void
  saveBudget: () => Promise<void>
  toggleEnabled: (row: CostBudget) => Promise<void>
  deleteBudget: (row: CostBudget) => Promise<void>
  handleScopeTypeChange: (value: string) => void
}

const mountCard = async () => {
  const wrapper = mount(CostBudgetManagementCard, {
    global: { plugins: [i18n], stubs }
  })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
  permissionState.canWrite = true
  quotaApi.getCostBudgets.mockReset()
  quotaApi.getCostBudgets.mockResolvedValue(sampleBudgets)
  quotaApi.createCostBudget.mockReset()
  quotaApi.createCostBudget.mockResolvedValue(sampleBudgets[0])
  quotaApi.updateCostBudget.mockReset()
  quotaApi.updateCostBudget.mockImplementation(async (id: number, patch: Partial<CostBudget>) => ({
    ...(sampleBudgets.find(item => item.id === id) ?? sampleBudgets[0]),
    ...patch
  }))
  quotaApi.deleteCostBudget.mockReset()
  quotaApi.deleteCostBudget.mockResolvedValue(undefined)
})

describe('CostBudgetManagementCard 权限与列表', () => {
  it('无 config:quota:write 权限时隐藏所有写入口，仍能只读查看预算且写方法被守卫拒绝', async () => {
    permissionState.canWrite = false
    const wrapper = await mountCard()
    const vm = wrapper.vm as unknown as ComponentVm

    expect(quotaApi.getCostBudgets).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="budget-create"]').exists()).toBe(false)
    expect(wrapper.findAll('[data-testid="budget-edit"]')).toHaveLength(0)
    expect(wrapper.findAll('[data-testid="budget-toggle"]')).toHaveLength(0)
    expect(wrapper.findAll('[data-testid="budget-delete"]')).toHaveLength(0)
    expect(wrapper.find('[data-label="操作"]').exists()).toBe(false)

    // 只读用户仍能看到真实列表内容
    const text = wrapper.find('.table-stub').text()
    expect(text).toContain('全平台')
    expect(text).toContain('API Key key-1')
    expect(text).toContain('USD')
    expect(text).toContain('CNY')
    expect(text).toContain('1,234.5')
    expect(text).toContain('已启用')
    expect(text).toContain('已停用')

    // 直接调用写方法也必须被权限守卫拦住
    vm.openCreate()
    expect(vm.editorVisible).toBe(false)
    await vm.saveBudget()
    await vm.toggleEnabled(sampleBudgets[0])
    await vm.deleteBudget(sampleBudgets[0])
    expect(quotaApi.createCostBudget).not.toHaveBeenCalled()
    expect(quotaApi.updateCostBudget).not.toHaveBeenCalled()
    expect(quotaApi.deleteCostBudget).not.toHaveBeenCalled()
  })

  it('有写权限时显示新建/编辑/启停/删除入口', async () => {
    permissionState.canWrite = true
    const wrapper = await mountCard()

    expect(wrapper.find('[data-testid="budget-create"]').exists()).toBe(true)
    expect(wrapper.findAll('[data-testid="budget-edit"]')).toHaveLength(2)
    expect(wrapper.findAll('[data-testid="budget-toggle"]')).toHaveLength(2)
    expect(wrapper.findAll('[data-testid="budget-delete"]')).toHaveLength(2)
    expect(wrapper.findAll('[data-testid="budget-toggle"]')[0].text()).toBe('停用')
    expect(wrapper.findAll('[data-testid="budget-toggle"]')[1].text()).toBe('启用')
    expect(wrapper.text()).toContain('全平台')
    expect(wrapper.text()).toContain('API Key key-1')
    expect(wrapper.text()).toContain('按日')
    expect(wrapper.text()).toContain('按月')
  })

  it('加载列表失败时在分区展示错误并落到空态', async () => {
    quotaApi.getCostBudgets.mockRejectedValueOnce(new Error('budget-load-boom'))
    const wrapper = await mountCard()

    expect(wrapper.find('.section-error').text()).toContain('budget-load-boom')
    expect(wrapper.find('.empty-stub').text()).toContain('暂无成本预算')
  })
})

describe('CostBudgetManagementCard 新建与编辑', () => {
  it('新建默认 GLOBAL：提交 scopeId="*"、字符串限额与周期/币种，成功后关闭抽屉并刷新列表', async () => {
    const wrapper = await mountCard()
    await wrapper.find('[data-testid="budget-create"]').trigger('click')
    await nextTick()
    expect(wrapper.find('.drawer-title').text()).toContain('新建成本预算')

    const vm = wrapper.vm as unknown as ComponentVm
    expect(vm.form.scopeType).toBe('GLOBAL')
    expect(vm.form.scopeId).toBe('*')
    Object.assign(vm.form, {
      period: 'MONTHLY',
      currency: 'EUR',
      limitAmount: '12.34567891',
      enabled: true
    })
    await nextTick()
    quotaApi.getCostBudgets.mockClear()
    await vm.saveBudget()
    await flushPromises()

    expect(quotaApi.createCostBudget).toHaveBeenCalledWith({
      scopeType: 'GLOBAL',
      scopeId: '*',
      period: 'MONTHLY',
      currency: 'EUR',
      limitAmount: '12.34567891',
      enabled: true
    })
    expect(quotaApi.getCostBudgets).toHaveBeenCalledTimes(1)
    expect(messages.success).toHaveBeenCalledWith('成本预算已创建')
    expect(vm.editorVisible).toBe(false)
  })

  it('API_KEY 作用域：切到 API_KEY 清空 *，提交前 trim scopeId 并保留 enabled=false', async () => {
    const wrapper = await mountCard()
    await wrapper.find('[data-testid="budget-create"]').trigger('click')
    await nextTick()
    const vm = wrapper.vm as unknown as ComponentVm

    vm.handleScopeTypeChange('API_KEY')
    await nextTick()
    expect(vm.form.scopeId).toBe('')
    Object.assign(vm.form, {
      scopeId: '  key-abc  ',
      limitAmount: ' 5 ',
      enabled: false
    })
    await nextTick()
    await vm.saveBudget()
    await flushPromises()

    expect(quotaApi.createCostBudget).toHaveBeenCalledWith({
      scopeType: 'API_KEY',
      scopeId: 'key-abc',
      period: 'DAILY',
      currency: 'USD',
      limitAmount: '5',
      enabled: false
    })
  })

  it('表单校验：非法限额与缺少 API Key ID 时不发请求，修正后可提交', async () => {
    const wrapper = await mountCard()
    await wrapper.find('[data-testid="budget-create"]').trigger('click')
    await nextTick()
    const vm = wrapper.vm as unknown as ComponentVm

    const invalidLimits = ['', '0', '0.00000000', '-1', '1e3', '1.123456789', '10000000000', 'abc']
    for (const limit of invalidLimits) {
      vm.form.scopeType = 'GLOBAL'
      vm.form.scopeId = '*'
      vm.form.limitAmount = limit
      await nextTick()
      await vm.saveBudget()
      expect(vm.formError).not.toBe('')
      expect(quotaApi.createCostBudget).not.toHaveBeenCalled()
      expect(vm.editorVisible).toBe(true)
    }
    expect(wrapper.find('[data-testid="budget-form-error"]').exists()).toBe(true)

    vm.form.scopeType = 'API_KEY'
    vm.form.scopeId = '   '
    vm.form.limitAmount = '10'
    await nextTick()
    await vm.saveBudget()
    expect(vm.formError).toContain('API Key ID')
    expect(wrapper.find('[data-testid="budget-form-error"]').text()).toContain('API Key ID')
    expect(quotaApi.createCostBudget).not.toHaveBeenCalled()

    vm.form.scopeId = 'key-1'
    await nextTick()
    expect(wrapper.find('[data-testid="budget-form-error"]').exists()).toBe(false)
    await vm.saveBudget()
    await flushPromises()
    expect(quotaApi.createCostBudget).toHaveBeenCalledTimes(1)
    expect(vm.formError).toBe('')
  })

  it('编辑：预填当前配置，提交 updateCostBudget(id, payload) 且不调用新建', async () => {
    const wrapper = await mountCard()
    const vm = wrapper.vm as unknown as ComponentVm
    vm.openEdit(sampleBudgets[1])
    await nextTick()

    expect(wrapper.find('.drawer-title').text()).toContain('编辑成本预算')
    expect(vm.form.scopeType).toBe('API_KEY')
    expect(vm.form.scopeId).toBe('key-1')
    expect(vm.form.period).toBe('MONTHLY')
    expect(vm.form.currency).toBe('CNY')
    expect(vm.form.limitAmount).toBe('1234.5')
    expect(vm.form.enabled).toBe(false)

    Object.assign(vm.form, { period: 'DAILY', limitAmount: '2000.00000001' })
    await nextTick()
    quotaApi.getCostBudgets.mockClear()
    await vm.saveBudget()
    await flushPromises()

    expect(quotaApi.createCostBudget).not.toHaveBeenCalled()
    expect(quotaApi.updateCostBudget).toHaveBeenCalledWith(2, {
      scopeType: 'API_KEY',
      scopeId: 'key-1',
      period: 'DAILY',
      currency: 'CNY',
      limitAmount: '2000.00000001',
      enabled: false
    })
    expect(quotaApi.getCostBudgets).toHaveBeenCalledTimes(1)
    expect(messages.success).toHaveBeenCalledWith('成本预算已更新')
    expect(vm.editorVisible).toBe(false)
  })

  it('大额与极小限额以十进制字符串原样提交，不经 Number 舍入', async () => {
    const wrapper = await mountCard()
    const vm = wrapper.vm as unknown as ComponentVm
    await wrapper.find('[data-testid="budget-create"]').trigger('click')
    await nextTick()

    vm.form.limitAmount = '9999999999.99999999'
    await vm.saveBudget()
    await flushPromises()
    expect(quotaApi.createCostBudget).toHaveBeenLastCalledWith(expect.objectContaining({
      limitAmount: '9999999999.99999999'
    }))

    await wrapper.find('[data-testid="budget-create"]').trigger('click')
    await nextTick()
    vm.form.limitAmount = '0.00000001'
    await vm.saveBudget()
    await flushPromises()
    expect(quotaApi.createCostBudget).toHaveBeenLastCalledWith(expect.objectContaining({
      limitAmount: '0.00000001'
    }))

    vm.openEdit({ ...sampleBudgets[0], limitAmount: '0.00000001' })
    await nextTick()
    expect(vm.form.limitAmount).toBe('0.00000001')
  })
})

describe('CostBudgetManagementCard 停用与删除', () => {
  it('停用：只 PUT {enabled:false}，成功后刷新列表并切换为可「启用」状态', async () => {
    const wrapper = await mountCard()
    quotaApi.getCostBudgets.mockClear()
    quotaApi.getCostBudgets.mockResolvedValue([
      { ...sampleBudgets[0], enabled: false },
      sampleBudgets[1]
    ])

    await wrapper.findAll('[data-testid="budget-toggle"]')[0].trigger('click')
    await flushPromises()

    expect(quotaApi.updateCostBudget).toHaveBeenCalledWith(1, { enabled: false })
    expect(quotaApi.getCostBudgets).toHaveBeenCalledTimes(1)
    expect(messages.success).toHaveBeenCalledWith('成本预算已停用')
    expect(wrapper.findAll('[data-testid="budget-toggle"]')[0].text()).toBe('启用')
  })

  it('停用失败时提示错误且不刷新列表', async () => {
    quotaApi.updateCostBudget.mockRejectedValueOnce(new Error('toggle boom'))
    const wrapper = await mountCard()

    await wrapper.findAll('[data-testid="budget-toggle"]')[0].trigger('click')
    await flushPromises()

    expect(messages.error).toHaveBeenCalledWith('toggle boom')
    expect(quotaApi.getCostBudgets).toHaveBeenCalledTimes(1)
  })

  it('删除：点击删除按钮不会直接删；经 ConfirmAction 确认后才 DELETE 并刷新列表', async () => {
    const wrapper = await mountCard()
    const actions = wrapper.findAll('.confirm-action-stub')
    expect(actions).toHaveLength(2)
    expect(actions[0].attributes('data-title')).toContain('全平台')

    await wrapper.findAll('[data-testid="budget-delete"]')[0].trigger('click')
    expect(quotaApi.deleteCostBudget).not.toHaveBeenCalled()

    quotaApi.getCostBudgets.mockClear()
    await wrapper.findAll('.confirm-delete-btn')[0].trigger('click')
    await flushPromises()

    expect(quotaApi.deleteCostBudget).toHaveBeenCalledWith(1)
    expect(quotaApi.getCostBudgets).toHaveBeenCalledTimes(1)
    expect(messages.success).toHaveBeenCalledWith('成本预算已删除')
  })

  it('删除失败时提示错误且不刷新列表', async () => {
    quotaApi.deleteCostBudget.mockRejectedValueOnce(new Error('delete boom'))
    const wrapper = await mountCard()

    await wrapper.findAll('.confirm-delete-btn')[0].trigger('click')
    await flushPromises()

    expect(messages.error).toHaveBeenCalledWith('delete boom')
    expect(quotaApi.getCostBudgets).toHaveBeenCalledTimes(1)
  })

  it('保存失败时保留抽屉并展示后端错误文案', async () => {
    quotaApi.createCostBudget.mockRejectedValueOnce(new Error('scopeId already exists'))
    const wrapper = await mountCard()
    await wrapper.find('[data-testid="budget-create"]').trigger('click')
    await nextTick()
    const vm = wrapper.vm as unknown as ComponentVm
    vm.form.limitAmount = '10'
    await nextTick()

    await vm.saveBudget()
    await flushPromises()

    expect(vm.editorVisible).toBe(true)
    expect(vm.formError).toContain('scopeId already exists')
    expect(wrapper.find('[data-testid="budget-form-error"]').text()).toContain('scopeId already exists')
    expect(quotaApi.getCostBudgets).toHaveBeenCalledTimes(1)
  })
})
