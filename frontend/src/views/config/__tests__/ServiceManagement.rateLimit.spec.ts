/**
 * 服务级限流配置保存回归测试（#2041、#2075）。
 *
 * 页面先 PUT 通用服务配置，再 PUT 独立的 canonical 限流端点；第二次 PUT 会整体替换
 * 服务端的 rateLimit 块。本文件锁定：
 * ① 开启限流后把「客户端 IP 开关」打开/关闭，第二次 PUT 仍显式下发对应的布尔值；
 * ② 界面未展示但服务端原始 map 中已有的字段（如 warmUpPeriod、keyDimension）不会被第二次 PUT 抹掉；
 * ③ 关闭总开关时两次 PUT 仍携带完整参数与额外字段，仅把 enabled 置为 false，
 *    确保之后重新启用不会回到缺省限流参数（#2075）。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { defineComponent } from 'vue'

import zh from '@/locales/zh-CN/service.json'
import zhServiceTypes from '@/locales/zh-CN/serviceTypes.json'

const apiMock = vi.hoisted(() => ({
  getAllServicesWithConfig: vi.fn(),
  getServiceConfig: vi.fn(),
  createService: vi.fn(),
  updateServiceConfig: vi.fn(),
  deleteService: vi.fn(),
  getAdapters: vi.fn(),
  getServiceRateLimit: vi.fn(),
  updateServiceRateLimit: vi.fn()
}))

vi.mock('@/api/service', () => apiMock)

vi.mock('element-plus', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warning: vi.fn() },
  ElNotification: vi.fn()
}))

vi.mock('vue-router', () => ({
  useRoute: () => ({ query: {} }),
  useRouter: () => ({ push: vi.fn() })
}))

import ServiceManagement from '../ServiceManagement.vue'

const i18n = createI18n({
  legacy: false,
  locale: 'zh-CN',
  messages: { 'zh-CN': { ...zh, ...zhServiceTypes } }
})

const DrawerStub = defineComponent({
  name: 'ElDrawerStub',
  props: { modelValue: Boolean },
  emits: ['update:modelValue'],
  template: '<div class="drawer-stub"><slot /></div>'
})

const FormStub = defineComponent({
  name: 'ElFormStub',
  methods: {
    validate: () => Promise.resolve(true),
    clearValidate: () => undefined
  },
  template: '<form><slot /></form>'
})

const elementStubs = [
  'el-alert', 'el-button', 'el-col', 'el-divider', 'el-form-item', 'el-icon',
  'el-input', 'el-input-number', 'el-option', 'el-pagination', 'el-row', 'el-select',
  'el-skeleton', 'el-skeleton-item', 'el-switch', 'el-table', 'el-table-column', 'el-tag', 'el-tooltip'
]

const stubs: Record<string, unknown> = {
  PageSkeleton: true,
  ConfirmAction: true,
  EmptyState: true,
  MetricStrip: true,
  OnboardingSteps: true,
  Plus: true,
  Search: true,
  Refresh: true,
  Document: true,
  'router-link': true,
  'el-drawer': DrawerStub,
  'el-form': FormStub
}
elementStubs.forEach((name) => {
  stubs[name] = true
})

const rateLimit = {
  enabled: true,
  algorithm: 'token-bucket',
  capacity: 100,
  rate: 10,
  scope: 'service',
  key: '',
  clientIpEnable: false
}

interface ServiceManagementVm {
  form: {
    rateLimit: {
      enabled: boolean
      algorithm: string
      capacity: number
      rate: number
      scope: string
      key: string
      clientIpEnable: boolean
    }
  }
  handleEdit: (row: { type: string; adapter: string; loadBalanceType: string }) => Promise<void>
  handleSave: () => Promise<void>
  submitError: string
}

const editRow = { type: 'chat', adapter: 'openai', loadBalanceType: 'random' }

const mountAndEdit = async (serverRateLimit: Record<string, unknown>) => {
  apiMock.getServiceRateLimit.mockResolvedValue({ data: { data: serverRateLimit } })
  const wrapper = mount(ServiceManagement, {
    global: {
      plugins: [i18n],
      stubs,
      directives: { permission: {}, loading: {} }
    }
  })
  const vm = wrapper.vm as unknown as ServiceManagementVm
  await vm.handleEdit(editRow)
  await flushPromises()
  return { wrapper, vm }
}

const lastCanonicalPayload = () => {
  const calls = apiMock.updateServiceRateLimit.mock.calls
  expect(calls.length).toBeGreaterThan(0)
  return calls[calls.length - 1][1] as Record<string, unknown>
}

beforeEach(() => {
  // 页面加载/保存完成后的 fetchServices 抖动、高亮滚动都是 setTimeout；冻结它们避免测试尾音干扰下一例。
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
  Object.values(apiMock).forEach((fn) => fn.mockReset())
  apiMock.getAllServicesWithConfig.mockResolvedValue({ data: { success: true, data: {} } })
  apiMock.getAdapters.mockResolvedValue({ data: { success: true, data: [] } })
  apiMock.getServiceConfig.mockResolvedValue({
    data: { success: true, data: { adapter: 'openai', loadBalance: { type: 'random' }, rateLimit: {} } }
  })
  apiMock.getServiceRateLimit.mockResolvedValue({ data: { data: {} } })
  apiMock.updateServiceConfig.mockResolvedValue({ data: { success: true, data: {} } })
  apiMock.updateServiceRateLimit.mockResolvedValue({ data: { success: true, data: {} } })
})

afterEach(() => {
  vi.useRealTimers()
})

describe('ServiceManagement 服务级限流保存（#2041）', () => {
  it('开启限流并打开客户端 IP 开关后，第二次 PUT 携带 clientIpEnable: true', async () => {
    const { wrapper, vm } = await mountAndEdit(rateLimit)
    vm.form.rateLimit.clientIpEnable = true

    await vm.handleSave()
    await flushPromises()

    expect(apiMock.updateServiceRateLimit).toHaveBeenCalledTimes(1)
    expect(lastCanonicalPayload()).toMatchObject({
      enabled: true,
      algorithm: 'token-bucket',
      capacity: 100,
      rate: 10,
      scope: 'service',
      key: '',
      clientIpEnable: true
    })
    // 第一次通用 PUT 也未受影响
    const genericPayload = apiMock.updateServiceConfig.mock.calls[0][1] as {
      rateLimit: { clientIpEnable: boolean }
    }
    expect(genericPayload.rateLimit.clientIpEnable).toBe(true)
    wrapper.unmount()
  })

  it('开启限流后把客户端 IP 开关关掉，第二次 PUT 仍显式携带 clientIpEnable: false', async () => {
    const { wrapper, vm } = await mountAndEdit({ ...rateLimit, clientIpEnable: true })
    expect(vm.form.rateLimit.clientIpEnable).toBe(true)
    vm.form.rateLimit.clientIpEnable = false

    await vm.handleSave()
    await flushPromises()

    expect(apiMock.updateServiceRateLimit).toHaveBeenCalledTimes(1)
    expect(lastCanonicalPayload()).toMatchObject({ enabled: true, clientIpEnable: false })
    expect(Object.hasOwn(lastCanonicalPayload(), 'clientIpEnable')).toBe(true)
    wrapper.unmount()
  })

  it('关闭限流总开关时，两次 PUT 仍保留全部参数与界面未展示字段，只把 enabled 置为 false', async () => {
    const { wrapper, vm } = await mountAndEdit({
      ...rateLimit,
      capacity: 321,
      rate: 45,
      scope: 'key',
      key: 'team-a',
      clientIpEnable: true,
      warmUpPeriod: 30,
      keyDimension: 'user'
    })
    vm.form.rateLimit.enabled = false

    await vm.handleSave()
    await flushPromises()

    expect(apiMock.updateServiceRateLimit).toHaveBeenCalledTimes(1)
    const expected = {
      enabled: false,
      algorithm: 'token-bucket',
      capacity: 321,
      rate: 45,
      scope: 'key',
      key: 'team-a',
      clientIpEnable: true,
      warmUpPeriod: 30,
      keyDimension: 'user'
    }
    expect(lastCanonicalPayload()).toEqual(expected)
    const genericPayload = apiMock.updateServiceConfig.mock.calls[0][1] as {
      rateLimit: Record<string, unknown>
    }
    expect(genericPayload.rateLimit).toEqual(expected)
    wrapper.unmount()
  })

  it('保留界面未展示的限流字段（warmUpPeriod / keyDimension），只改界面可编辑字段', async () => {
    const { wrapper, vm } = await mountAndEdit({
      ...rateLimit,
      algorithm: 'token-bucket',
      clientIpEnable: true,
      warmUpPeriod: 3600,
      keyDimension: 'api-key'
    })
    vm.form.rateLimit.capacity = 120

    await vm.handleSave()
    await flushPromises()

    expect(apiMock.updateServiceRateLimit).toHaveBeenCalledTimes(1)
    expect(lastCanonicalPayload()).toMatchObject({
      enabled: true,
      algorithm: 'token-bucket',
      capacity: 120,
      rate: 10,
      scope: 'service',
      key: '',
      clientIpEnable: true,
      warmUpPeriod: 3600,
      keyDimension: 'api-key'
    })
    wrapper.unmount()
  })

  it('容量非正时在通用 PUT 之前拦截并显示错误（#2101）', async () => {
    const { wrapper, vm } = await mountAndEdit(rateLimit)
    vm.form.rateLimit.capacity = 0

    await vm.handleSave()
    await flushPromises()

    expect(apiMock.updateServiceConfig).not.toHaveBeenCalled()
    expect(apiMock.updateServiceRateLimit).not.toHaveBeenCalled()
    expect(vm.submitError).toContain('容量必须大于 0')
    wrapper.unmount()
  })

  it('warm-up 缺少正预热期时在通用 PUT 之前拦截（#2101）', async () => {
    const { wrapper, vm } = await mountAndEdit({ ...rateLimit, algorithm: 'warm-up' })
    expect(vm.form.rateLimit.algorithm).toBe('warm-up')

    await vm.handleSave()
    await flushPromises()

    expect(apiMock.updateServiceConfig).not.toHaveBeenCalled()
    expect(apiMock.updateServiceRateLimit).not.toHaveBeenCalled()
    expect(vm.submitError).toContain('预热期')
    wrapper.unmount()
  })

  it('合法 warm-up 配置携带已保存的预热期正常提交（#2101）', async () => {
    const { wrapper, vm } = await mountAndEdit({
      ...rateLimit,
      algorithm: 'warm-up',
      warmUpPeriod: 30
    })

    await vm.handleSave()
    await flushPromises()

    expect(apiMock.updateServiceConfig).toHaveBeenCalledTimes(1)
    expect(apiMock.updateServiceRateLimit).toHaveBeenCalledTimes(1)
    expect(lastCanonicalPayload()).toMatchObject({ algorithm: 'warm-up', warmUpPeriod: 30 })
    expect(vm.submitError).toBe('')
    wrapper.unmount()
  })
})
