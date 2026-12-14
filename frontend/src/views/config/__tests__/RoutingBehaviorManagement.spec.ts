/**
 * issue #1781：标签头路由页的「总闸」开关曾被双写 —— 模板上既有
 * `@update:model-value="onEnabledChange"` 又有 `:submit="submitEnabled"`，
 * 拨动一次会提交两次配置。这里把「一次拨动 = 一次 PUT」钉住，并覆盖
 * 取消确认不发请求、提交失败回弹、只改前缀走保存按钮三种路径。
 */
import { describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { defineComponent } from 'vue'

const routingApi = vi.hoisted(() => ({
  getTagsHeaderConfig: vi.fn(),
  updateTagsHeaderConfig: vi.fn()
}))
const messageMocks = vi.hoisted(() => ({
  success: vi.fn(),
  error: vi.fn(),
  warning: vi.fn()
}))
const confirmMock = vi.hoisted(() => vi.fn())

vi.mock('@/api/routing', () => routingApi)
vi.mock('@/composables/usePermission', () => ({
  usePermission: () => ({ hasPermission: (code: string) => code === 'config:routing:write' })
}))
vi.mock('element-plus', () => ({
  ElMessage: messageMocks,
  ElMessageBox: { confirm: confirmMock }
}))

import RoutingBehaviorManagement from '@/views/config/RoutingBehaviorManagement.vue'
import zhRouting from '@/locales/zh-CN/routing.json'

const i18n = createI18n({
  legacy: false,
  locale: 'zh-CN',
  messages: { 'zh-CN': zhRouting, 'en-US': zhRouting }
})

const ShellStub = defineComponent({
  name: 'ConfigPageShell',
  props: {
    title: { type: String, default: '' },
    saving: { type: Boolean, default: false },
    dirtyCount: { type: Number, default: 0 },
    canWrite: { type: Boolean, default: false }
  },
  emits: ['refresh', 'save', 'discard'],
  template: '<div class="shell-stub"><slot /></div>'
})

const SectionStub = defineComponent({
  name: 'ConfigSectionCard',
  props: {
    title: { type: String, default: '' },
    error: { type: String, default: '' }
  },
  template: '<div class="section-stub"><slot /></div>'
})

/** 真实 SettingsSwitch 依赖的 el-switch：点击即翻转，模拟用户拨动 */
const ElSwitchStub = defineComponent({
  name: 'ElSwitch',
  props: {
    modelValue: { type: Boolean, default: false },
    disabled: { type: Boolean, default: false },
    loading: { type: Boolean, default: false }
  },
  emits: ['update:modelValue'],
  template:
    '<button class="el-switch-stub" :disabled="disabled" @click="$emit(\'update:modelValue\', !modelValue)">toggle</button>'
})

const mountPage = async (
  snapshot: {
    enabled: boolean
    allowedPrefix: string
    source?: 'persisted' | 'default' | 'unreadable'
  } = { enabled: true, allowedPrefix: 'x-' },
  reject = false
) => {
  if (reject) {
    routingApi.getTagsHeaderConfig.mockRejectedValue(
      Object.assign(new Error('boom'), { response: { status: 500 } })
    )
  } else {
    routingApi.getTagsHeaderConfig.mockResolvedValue(snapshot)
  }
  const wrapper = mount(RoutingBehaviorManagement, {
    global: {
      plugins: [i18n],
      stubs: {
        ConfigPageShell: ShellStub,
        ConfigSectionCard: SectionStub,
        'el-switch': ElSwitchStub,
        'el-alert': { props: ['title'], template: '<div>{{ title }}<slot /></div>' },
        'el-divider': true,
        'el-input': { template: '<input />' }
      }
    }
  })
  await flushPromises()
  return wrapper
}

describe('RoutingBehaviorManagement 标签头总闸', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    confirmMock.mockResolvedValue('confirm')
    routingApi.updateTagsHeaderConfig.mockImplementation((payload: { enabled?: boolean }) =>
      Promise.resolve({ enabled: payload.enabled ?? true, allowedPrefix: 'x-' })
    )
  })

  it('挂载后读取快照', async () => {
    const wrapper = await mountPage()
    expect(routingApi.getTagsHeaderConfig).toHaveBeenCalledTimes(1)
    expect(wrapper.findComponent(ElSwitchStub).props('modelValue')).toBe(true)
  })

  it('读取失败时给出错误条，不静默显示默认值（issue #1822）', async () => {
    const wrapper = await mountPage(undefined as never, true)
    expect(wrapper.text()).toContain('标签头配置加载失败')
  })

  it('source=unreadable 时显示存储不可读提示，而不是 default（issue #1824）', async () => {
    const wrapper = await mountPage({
      enabled: true,
      allowedPrefix: 'x-',
      source: 'unreadable'
    })

    expect(wrapper.text()).toContain('读取网关存储失败')
    expect(wrapper.text()).not.toContain('还没有在控制台改过')
  })

  it('source=persisted 时显示已持久化提示', async () => {
    const wrapper = await mountPage({
      enabled: true,
      allowedPrefix: 'x-',
      source: 'persisted'
    })

    expect(wrapper.text()).toContain('已保存到网关存储')
  })

  it('一次拨动只提交一次（回归：旧模板 @@update:model-value 与 :submit 双写）', async () => {
    const wrapper = await mountPage()
    confirmMock.mockResolvedValue('confirm')

    await wrapper.findComponent(ElSwitchStub).trigger('click')
    await flushPromises()

    expect(routingApi.updateTagsHeaderConfig).toHaveBeenCalledTimes(1)
    expect(routingApi.updateTagsHeaderConfig).toHaveBeenCalledWith({ enabled: false })
    expect(confirmMock).toHaveBeenCalledTimes(1)
  })

  it('取消二次确认时不发请求', async () => {
    const wrapper = await mountPage()
    confirmMock.mockRejectedValue(new Error('cancel'))

    await wrapper.findComponent(ElSwitchStub).trigger('click')
    await flushPromises()

    expect(routingApi.updateTagsHeaderConfig).not.toHaveBeenCalled()
    expect(wrapper.findComponent(ElSwitchStub).props('modelValue')).toBe(true)
  })

  it('提交失败时开关回弹并留下错误文案', async () => {
    const wrapper = await mountPage()
    routingApi.updateTagsHeaderConfig.mockRejectedValueOnce(new Error('boom'))

    await wrapper.findComponent(ElSwitchStub).trigger('click')
    await flushPromises()

    expect(wrapper.findComponent(ElSwitchStub).props('modelValue')).toBe(true)
    expect(wrapper.findComponent(SectionStub).props('error')).toContain('boom')
  })

  it('只改前缀时走页脚保存，不动总闸', async () => {
    const wrapper = await mountPage()
    routingApi.updateTagsHeaderConfig.mockResolvedValue({
      enabled: true,
      allowedPrefix: 'y-'
    })

    ;(wrapper.vm as unknown as { form: { allowedPrefix: string } }).form.allowedPrefix = 'y-'
    await wrapper.findComponent(ShellStub).vm.$emit('save')
    await flushPromises()

    expect(routingApi.updateTagsHeaderConfig).toHaveBeenCalledTimes(1)
    expect(routingApi.updateTagsHeaderConfig).toHaveBeenCalledWith({ allowedPrefix: 'y-' })
    expect(messageMocks.success).toHaveBeenCalled()
  })
})
