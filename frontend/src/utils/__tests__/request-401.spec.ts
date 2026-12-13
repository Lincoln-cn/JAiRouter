import { describe, it, expect, vi, beforeEach } from 'vitest'
import { AxiosError, type AxiosRequestConfig, type AxiosResponse } from 'axios'

const push = vi.fn()
const clearToken = vi.fn()

vi.mock('@/router', () => ({ default: { push } }))
vi.mock('@/stores/user', () => ({ useUserStore: () => ({ clearToken }) }))

import request from '../request'

const unauthorized = (config: AxiosRequestConfig): AxiosError => {
  const response = {
    data: {},
    status: 401,
    statusText: 'Unauthorized',
    headers: {},
    config
  } as AxiosResponse
  return new AxiosError('Unauthorized', 'ERR_BAD_REQUEST', config, {}, response)
}

describe('401 时清空登录态（#1498）', () => {
  beforeEach(() => {
    push.mockClear()
    clearToken.mockClear()
    localStorage.clear()
  })

  it('管理面请求 401 时同时清 localStorage 与 Pinia，并跳转登录页', async () => {
    localStorage.setItem('admin_token', 'stale-token')

    const adapter = vi.fn().mockImplementation(async (config: AxiosRequestConfig) => {
      throw unauthorized(config)
    })

    await expect(request.get('/api/v1/config/service', { adapter })).rejects.toBeTruthy()
    // 动态 import 的 .then 在后续微任务里执行
    await vi.waitFor(() => expect(clearToken).toHaveBeenCalled())

    expect(localStorage.getItem('admin_token')).toBeNull()
    expect(push).toHaveBeenCalledWith({ name: 'login' })
  })

  it('测试场的 /v1 请求 401 不跳转、不清登录态', async () => {
    localStorage.setItem('admin_token', 'valid-token')

    const config: AxiosRequestConfig = { url: '/v1/chat/completions', method: 'post' }
    const adapter = vi.fn().mockRejectedValue(unauthorized(config))

    await expect(
      request.post('/v1/chat/completions', {}, { adapter })
    ).rejects.toBeTruthy()
    await new Promise((resolve) => setTimeout(resolve, 0))

    expect(localStorage.getItem('admin_token')).toBe('valid-token')
    expect(clearToken).not.toHaveBeenCalled()
    expect(push).not.toHaveBeenCalled()
  })

  it('请求发出后令牌已被刷新：旧请求的 401 不删新令牌、不跳转（#1818）', async () => {
    localStorage.setItem('admin_token', 'old-token')

    const adapter = vi.fn().mockImplementation(async (config: AxiosRequestConfig) => {
      // 模拟另一标签页/并发刷新在响应返回前写入新令牌
      localStorage.setItem('admin_token', 'new-token')
      throw unauthorized(config)
    })

    await expect(request.get('/api/v1/config/service', { adapter })).rejects.toBeTruthy()
    await new Promise((resolve) => setTimeout(resolve, 0))

    expect(localStorage.getItem('admin_token')).toBe('new-token')
    expect(clearToken).not.toHaveBeenCalled()
    expect(push).not.toHaveBeenCalled()
  })

  it('未携带令牌的管理面 401 不清空也不跳转（#1818）', async () => {
    const adapter = vi.fn().mockImplementation(async (config: AxiosRequestConfig) => {
      throw unauthorized(config)
    })

    await expect(request.get('/api/v1/config/service', { adapter })).rejects.toBeTruthy()
    await new Promise((resolve) => setTimeout(resolve, 0))

    expect(clearToken).not.toHaveBeenCalled()
    expect(push).not.toHaveBeenCalled()
  })
})
