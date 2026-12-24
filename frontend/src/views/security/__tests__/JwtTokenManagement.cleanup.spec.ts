/**
 * 手动清理过期令牌后的提示文案（#2040）。
 *
 * 后端 CleanupResult 使用 removedTokens / removedBlacklistEntries；旧前端读取
 * cleanedTokens / cleanedBlacklistEntries，导致成功提示出现 undefined。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import zhMessages from '@/locales/zh-CN/jwtTokens.json'

const mocks = vi.hoisted(() => ({
  success: vi.fn(),
  error: vi.fn(),
  warning: vi.fn(),
  cleanupExpiredTokens: vi.fn(),
  getTokens: vi.fn()
}))

vi.mock('element-plus', () => ({
  ElMessage: {
    success: mocks.success,
    error: mocks.error,
    warning: mocks.warning
  }
}))

vi.mock('@element-plus/icons-vue', () => ({
  Delete: { template: '<i />' },
  Refresh: { template: '<i />' },
  Search: { template: '<i />' },
  Warning: { template: '<i />' }
}))

vi.mock('@/api/jwtToken', () => ({
  cleanupExpiredTokens: () => mocks.cleanupExpiredTokens(),
  getTokens: () => mocks.getTokens(),
  getTokenDetails: vi.fn(),
  revokeToken: vi.fn(),
  revokeTokensBatch: vi.fn()
}))

vi.mock('@/api/blacklist', () => ({
  addToBlacklist: vi.fn()
}))

import JwtTokenManagement from '@/views/security/JwtTokenManagement.vue'

interface JwtPageVm {
  handleCleanupExpiredTokens: () => Promise<void>
}

const i18n = createI18n({
  legacy: false,
  locale: 'zh-CN',
  missingWarn: false,
  fallbackWarn: false,
  messages: { 'zh-CN': zhMessages }
})

const elStubs = [
  'el-alert', 'el-button', 'el-descriptions', 'el-descriptions-item', 'el-drawer',
  'el-dropdown', 'el-dropdown-menu', 'el-dropdown-item', 'el-form', 'el-form-item',
  'el-icon', 'el-input', 'el-option', 'el-pagination', 'el-select', 'el-table',
  'el-table-column', 'el-tag'
]
const stubs = Object.fromEntries([
  ...elStubs.map(component => [component, true]),
  ['PageSkeleton', true],
  ['MetricStrip', true],
  ['EmptyState', true],
  ['ConfirmAction', true],
  ['DetailDrawer', true]
])

async function mountPage() {
  const wrapper = mount(JwtTokenManagement, {
    global: {
      plugins: [i18n],
      stubs,
      directives: { permission: {}, loading: {} }
    }
  })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.getTokens.mockResolvedValue({
    content: [],
    totalElements: 0,
    totalPages: 0,
    size: 20,
    page: 0,
    first: true,
    last: true,
    hasNext: false,
    hasPrevious: false
  })
})

describe('JwtTokenManagement 清理结果提示', () => {
  it('成功时使用真实删除数量渲染提示且不刷新 undefined', async () => {
    mocks.cleanupExpiredTokens.mockResolvedValue({
      removedTokens: 5,
      removedBlacklistEntries: 3,
      startTime: '2026-12-24T19:00:00',
      endTime: '2026-12-24T19:00:01',
      durationMs: 1000,
      success: true
    })
    const wrapper = await mountPage()
    const vm = wrapper.vm as unknown as JwtPageVm

    await vm.handleCleanupExpiredTokens()

    expect(mocks.success).toHaveBeenCalledWith(
      '清理完成！清理了 5 个过期令牌和 3 个黑名单条目'
    )
    expect(mocks.error).not.toHaveBeenCalled()
    expect(mocks.getTokens).toHaveBeenCalledTimes(2)
  })

  it('后端返回 success=false 时不显示清理成功', async () => {
    mocks.cleanupExpiredTokens.mockResolvedValue({
      removedTokens: 0,
      removedBlacklistEntries: 0,
      startTime: '2026-12-24T19:00:00',
      endTime: '2026-12-24T19:00:01',
      durationMs: 1000,
      success: false,
      errorMessage: 'Partial cleanup failure - Token: FAILED, Blacklist: SUCCESS'
    })
    const wrapper = await mountPage()
    const vm = wrapper.vm as unknown as JwtPageVm

    await vm.handleCleanupExpiredTokens()

    expect(mocks.success).not.toHaveBeenCalled()
    expect(mocks.error).toHaveBeenCalledWith(
      '清理过期令牌失败: Partial cleanup failure - Token: FAILED, Blacklist: SUCCESS'
    )
  })
})
