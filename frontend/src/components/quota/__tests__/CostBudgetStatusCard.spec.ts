/**
 * v3.11 B4（#2059）：配额监控页「成本预算状态」卡片。
 *
 * 覆盖：三种 level 的样式语义、金额/利用率/窗口/评估时间展示、
 * 按预算独立展示（不换算不跨币种合计）、空态/错误态、autoLoad 与 refresh。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import type { CostBudgetStatus } from '@/api/quota'

const quotaApi = vi.hoisted(() => ({
  getCostBudgetStatuses: vi.fn()
}))
vi.mock('@/api/quota', () => quotaApi)

import CostBudgetStatusCard from '@/components/quota/CostBudgetStatusCard.vue'
import zhMessages from '@/locales/zh-CN/quotaMonitoring.json'

const i18n = createI18n({ legacy: false, locale: 'zh-CN', messages: { 'zh-CN': zhMessages } })

const CardStub = defineComponent({
  name: 'ElCard',
  template: '<div class="card-stub"><slot name="header" /><slot /></div>'
})

const AlertStub = defineComponent({
  name: 'ElAlert',
  props: {
    title: { type: String, default: '' },
    description: { type: String, default: '' },
    type: { type: String, default: 'warning' }
  },
  template: '<div class="alert-stub" :data-type="type">{{ title }}|{{ description }}</div>'
})

const TagStub = defineComponent({
  name: 'ElTag',
  props: {
    type: { type: String, default: '' },
    size: { type: String, default: '' },
    effect: { type: String, default: '' }
  },
  template: '<span class="el-tag-stub" :data-type="type || \'default\'"><slot /></span>'
})

const ProgressStub = defineComponent({
  name: 'ElProgress',
  props: {
    percentage: { type: Number, default: 0 },
    status: { type: String, default: '' },
    showText: { type: Boolean, default: true },
    strokeWidth: { type: Number, default: 6 }
  },
  template: '<div class="progress-stub" :data-percentage="String(percentage)" :data-status="status || \'\'"></div>'
})

const TimeTextStub = defineComponent({
  name: 'TimeText',
  props: {
    value: { type: [String, Number, Date], default: null },
    mode: { type: String, default: 'relative' },
    precision: { type: String, default: 'minute' }
  },
  template: '<span class="time-stub">{{ value }}</span>'
})

const EmptyStateStub = defineComponent({
  name: 'EmptyState',
  props: {
    title: { type: String, default: '' },
    description: { type: String, default: '' }
  },
  template: '<div class="empty-stub">{{ title }}|{{ description }}</div>'
})

const stubs = {
  'el-card': CardStub,
  'el-skeleton': defineComponent({ name: 'ElSkeleton', template: '<div class="skeleton-stub" />' }),
  'el-alert': AlertStub,
  'el-tag': TagStub,
  'el-progress': ProgressStub,
  EmptyState: EmptyStateStub,
  TimeText: TimeTextStub
}

const baseStatus: Omit<CostBudgetStatus, 'budgetId' | 'currency' | 'spentAmount' | 'remainingAmount' | 'utilizationRatio' | 'level' | 'scopeType' | 'scopeId' | 'period' | 'enabled'> = {
  limitAmount: '100',
  windowStart: '2026-12-26T00:00:00',
  windowEnd: '2026-12-27T00:00:00',
  evaluatedAt: '2026-12-26T01:00:00'
}

const statuses: CostBudgetStatus[] = [
  {
    ...baseStatus,
    budgetId: 1,
    scopeType: 'GLOBAL',
    scopeId: '*',
    period: 'DAILY',
    currency: 'USD',
    limitAmount: '100',
    spentAmount: '25.5',
    remainingAmount: '74.5',
    utilizationRatio: '0.255',
    level: 'OK',
    enabled: true
  },
  {
    ...baseStatus,
    budgetId: 2,
    scopeType: 'API_KEY',
    scopeId: 'key-1',
    period: 'MONTHLY',
    currency: 'CNY',
    limitAmount: '100',
    spentAmount: '80',
    remainingAmount: '20',
    utilizationRatio: '0.8',
    level: 'WARNING',
    enabled: true
  },
  {
    ...baseStatus,
    budgetId: 3,
    scopeType: 'GLOBAL',
    scopeId: '*',
    period: 'DAILY',
    currency: 'EUR',
    limitAmount: '10',
    spentAmount: '12.5',
    remainingAmount: '0',
    utilizationRatio: '1.25',
    level: 'EXCEEDED',
    enabled: false
  }
]

const mountCard = async (data: CostBudgetStatus[] = statuses) => {
  quotaApi.getCostBudgetStatuses.mockResolvedValue(data)
  const wrapper = mount(CostBudgetStatusCard, {
    global: { plugins: [i18n], stubs }
  })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
  quotaApi.getCostBudgetStatuses.mockReset()
})

describe('CostBudgetStatusCard 状态展示', () => {
  it('三种 level 分别带样式 class、标签语义类与进度条状态', async () => {
    const wrapper = await mountCard()
    expect(quotaApi.getCostBudgetStatuses).toHaveBeenCalledTimes(1)

    const ok = wrapper.find('[data-testid="budget-status-item-1"]')
    const warning = wrapper.find('[data-testid="budget-status-item-2"]')
    const exceeded = wrapper.find('[data-testid="budget-status-item-3"]')

    expect(ok.classes()).toContain('level--ok')
    expect(warning.classes()).toContain('level--warning')
    expect(exceeded.classes()).toContain('level--exceeded')

    expect(ok.find('.el-tag-stub[data-type="success"]').exists()).toBe(true)
    expect(warning.find('.el-tag-stub[data-type="warning"]').exists()).toBe(true)
    expect(exceeded.find('.el-tag-stub[data-type="danger"]').exists()).toBe(true)

    expect(ok.text()).toContain('OK')
    expect(warning.text()).toContain('WARNING')
    expect(exceeded.text()).toContain('EXCEEDED')

    expect(ok.find('.progress-stub').attributes('data-status')).toBe('success')
    expect(warning.find('.progress-stub').attributes('data-status')).toBe('warning')
    expect(exceeded.find('.progress-stub').attributes('data-status')).toBe('exception')
  })

  it('展示已用/限额/剩余/利用率、币种、范围、周期、窗口起止与评估时间', async () => {
    const wrapper = await mountCard()
    const ok = wrapper.find('[data-testid="budget-status-item-1"]')
    const warning = wrapper.find('[data-testid="budget-status-item-2"]')
    const exceeded = wrapper.find('[data-testid="budget-status-item-3"]')

    expect(ok.find('[data-testid="budget-spent"]').text()).toBe('USD 25.5')
    expect(ok.find('[data-testid="budget-limit"]').text()).toBe('USD 100')
    expect(ok.find('[data-testid="budget-remaining"]').text()).toBe('USD 74.5')
    expect(ok.find('[data-testid="budget-utilization"]').text()).toBe('25.5%')
    expect(ok.text()).toContain('全平台')
    expect(ok.text()).toContain('按日')
    expect(ok.text()).toContain('USD')
    expect(ok.find('[data-testid="budget-status-item-1"] .budget-period').text()).toBe('按日')

    expect(warning.find('[data-testid="budget-spent"]').text()).toBe('CNY 80')
    expect(warning.find('[data-testid="budget-limit"]').text()).toBe('CNY 100')
    expect(warning.find('[data-testid="budget-remaining"]').text()).toBe('CNY 20')
    expect(warning.find('[data-testid="budget-utilization"]').text()).toBe('80%')
    expect(warning.text()).toContain('API Key key-1')
    expect(warning.text()).toContain('按月')

    expect(exceeded.find('[data-testid="budget-spent"]').text()).toBe('EUR 12.5')
    expect(exceeded.find('[data-testid="budget-limit"]').text()).toBe('EUR 10')
    expect(exceeded.find('[data-testid="budget-remaining"]').text()).toBe('EUR 0')
    expect(exceeded.find('[data-testid="budget-utilization"]').text()).toBe('125%')
    expect(exceeded.text()).toContain('已停用')

    // 窗口起止与评估时间通过 TimeText 渲染
    const times = ok.findAll('.time-stub').map(node => node.text())
    expect(times).toEqual([
      '2026-12-26T00:00:00',
      '2026-12-27T00:00:00',
      '2026-12-26T01:00:00'
    ])
  })

  it('每个预算独立展示：金额不换算、不跨币种合计', async () => {
    const wrapper = await mountCard()
    const spent = wrapper.findAll('[data-testid="budget-spent"]').map(node => node.text())
    const remaining = wrapper.findAll('[data-testid="budget-remaining"]').map(node => node.text())

    // 若把 USD/CNY/EUR 相加会得到 25.5+80+12.5=118、剩余 74.5+20+0=94.5；
    // 这些合计值不得出现在任何维度中。
    expect(spent).toEqual(['USD 25.5', 'CNY 80', 'EUR 12.5'])
    expect(remaining).toEqual(['USD 74.5', 'CNY 20', 'EUR 0'])
    expect(wrapper.text()).not.toContain('118')
    expect(wrapper.text()).not.toContain('94.5')
  })

  it('进度条百分比限制在 0–100，但利用率文字保留真实值（可超过 100%）', async () => {
    const wrapper = await mountCard()
    const progresses = wrapper.findAll('.progress-stub')
    expect(progresses.map(node => node.attributes('data-percentage'))).toEqual(['26', '80', '100'])
    expect(wrapper.find('[data-testid="budget-status-item-3"] [data-testid="budget-utilization"]').text()).toBe('125%')
  })

  it('金额按接口十进制字符串精确展示，8 位小数不被舍入', async () => {
    const wrapper = await mountCard([{
      ...statuses[0],
      budgetId: 9,
      limitAmount: '9999999999.99999999',
      spentAmount: '0.00000001',
      remainingAmount: '9999999999.99999998',
      utilizationRatio: '0.000000000000000001'
    }])
    const item = wrapper.find('[data-testid="budget-status-item-9"]')

    expect(item.find('[data-testid="budget-limit"]').text())
      .toBe('USD 9,999,999,999.99999999')
    expect(item.find('[data-testid="budget-spent"]').text()).toBe('USD 0.00000001')
    expect(item.find('[data-testid="budget-remaining"]').text())
      .toBe('USD 9,999,999,999.99999998')
  })

  it('空列表展示空态', async () => {
    const wrapper = await mountCard([])
    expect(wrapper.find('.empty-stub').text()).toContain('暂无成本预算状态')
    expect(wrapper.findAll('.budget-status-item')).toHaveLength(0)
  })

  it('加载失败展示告警错误信息，不渲染状态卡片', async () => {
    quotaApi.getCostBudgetStatuses.mockRejectedValueOnce(new Error('status boom'))
    const wrapper = mount(CostBudgetStatusCard, { global: { plugins: [i18n], stubs } })
    await flushPromises()

    const alert = wrapper.find('.alert-stub')
    expect(alert.exists()).toBe(true)
    expect(alert.text()).toContain('成本预算状态加载失败')
    expect(alert.text()).toContain('status boom')
    expect(wrapper.findAll('.budget-status-item')).toHaveLength(0)
  })
})

describe('CostBudgetStatusCard 加载控制', () => {
  it('autoLoad=false 时不发请求，refresh 手动加载', async () => {
    quotaApi.getCostBudgetStatuses.mockResolvedValue(statuses)
    const wrapper = mount(CostBudgetStatusCard, {
      props: { autoLoad: false },
      global: { plugins: [i18n], stubs }
    })
    await flushPromises()
    expect(quotaApi.getCostBudgetStatuses).not.toHaveBeenCalled()

    await (wrapper.vm as unknown as { refresh: () => Promise<void> }).refresh()
    await flushPromises()
    expect(quotaApi.getCostBudgetStatuses).toHaveBeenCalledTimes(1)
    expect(wrapper.findAll('.budget-status-item')).toHaveLength(3)
  })
})
