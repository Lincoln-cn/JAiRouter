import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useUserStore } from '@/stores/user'

/**
 * #1780：空权限不放行 + 多标签页令牌同步。
 *
 * 前半守「前端权限判定与后端 DENY_ALL 同口径」；后半守「任一标签页刷新令牌后，
 * 其它标签页跟随新令牌而不是拿旧令牌去刷新、互相踢下线」。
 */
const jwtWith = (payload: Record<string, unknown>) =>
  `header.${btoa(JSON.stringify(payload))}.signature`

describe('user store 权限与多标签页令牌（#1780）', () => {
  beforeEach(() => {
    localStorage.clear()
    setActivePinia(createPinia())
  })

  it('权限数据为空时 hasPermission 返回 false，不放行', () => {
    const store = useUserStore()
    store.permissions = []
    store.userInfo = { username: 'tester', roles: ['USER'], permissions: [] }

    expect(store.hasPermission('config:cache:read')).toBe(false)
  })

  it('ADMIN 不受空权限数据影响（身份超集）', () => {
    const store = useUserStore()
    store.permissions = []
    store.userInfo = { username: 'admin', roles: ['ADMIN'], permissions: [] }

    expect(store.hasPermission('config:cache:read')).toBe(true)
  })

  it('其它标签页写入新令牌时，本页跟随并重新解析角色与权限', () => {
    const store = useUserStore()
    const next = jwtWith({
      sub: 'alice',
      roles: ['USER'],
      permissions: ['overview:dashboard:read']
    })

    window.dispatchEvent(new StorageEvent('storage', { key: 'admin_token', newValue: next }))

    expect(store.token).toBe(next)
    expect(store.permissions).toEqual(['overview:dashboard:read'])
    expect(store.userInfo?.username).toBe('alice')
  })

  it('其它标签页清除令牌时，本页同步清空，但不清除存储（由对方决定）', () => {
    localStorage.setItem('admin_token', jwtWith({ sub: 'bob', roles: ['USER'], permissions: [] }))
    const store = useUserStore()
    expect(store.token).toBeTruthy()

    window.dispatchEvent(new StorageEvent('storage', { key: 'admin_token', newValue: null }))

    expect(store.token).toBeNull()
    expect(store.permissions).toEqual([])
  })

  it('storage 监听在 store 销毁时解绑（issue #1822）', () => {
    const add = vi.spyOn(window, 'addEventListener')
    const remove = vi.spyOn(window, 'removeEventListener')
    const store = useUserStore()

    const added = add.mock.calls.filter(([type]) => type === 'storage').length
    store.$dispose()
    const removed = remove.mock.calls.filter(([type]) => type === 'storage').length

    add.mockRestore()
    remove.mockRestore()
    expect(added).toBe(1)
    expect(removed).toBe(1)
  })
})
