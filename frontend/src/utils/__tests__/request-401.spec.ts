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

    const config: AxiosRequestConfig = { url: '/api/v1/config/service', method: 'get' }
    const adapter = vi.fn().mockRejectedValue(unauthorized(config))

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
})
