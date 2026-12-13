/**
 * 响应缓存 API 封装的回归测试（#1769）。
 *
 * 关键断言：`getCacheStatus` 不再把请求失败吞成 null —— 页面据此区分
 * 「404 未就绪」与「加载失败」。旧实现 catch 全返回 null，本文件第 2、3 例会红。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'

const requestMock = vi.hoisted(() => ({
  get: vi.fn(),
  put: vi.fn(),
  delete: vi.fn()
}))

vi.mock('@/utils/request', () => ({ default: requestMock }))

import { getCacheStatus } from '../responseCache'

const snapshot = {
  enabled: true,
  ttlSeconds: 300,
  maxSize: 1000,
  size: 3,
  skipStreaming: true,
  onlyDeterministic: true,
  hits: 2,
  misses: 1,
  hitRatio: 0.6667,
  userIsolation: 'optional'
}

beforeEach(() => {
  requestMock.get.mockReset()
})

describe('getCacheStatus', () => {
  it('成功时返回快照', async () => {
    requestMock.get.mockResolvedValue({ data: { success: true, data: snapshot } })

    await expect(getCacheStatus()).resolves.toEqual(snapshot)
    expect(requestMock.get).toHaveBeenCalledWith('/config/cache/response')
  })

  it('500 时抛错而不是返回 null', async () => {
    requestMock.get.mockRejectedValue(
      Object.assign(new Error('boom'), { response: { status: 500 } })
    )

    await expect(getCacheStatus()).rejects.toThrow('boom')
  })

  it('404 时同样抛错，由页面决定按「未就绪」渲染', async () => {
    requestMock.get.mockRejectedValue(
      Object.assign(new Error('not found'), { response: { status: 404 } })
    )

    await expect(getCacheStatus()).rejects.toThrow('not found')
  })

  it('响应体没有 data 时返回 null（请求成功但无可渲染快照）', async () => {
    requestMock.get.mockResolvedValue({ data: { success: true, data: null } })

    await expect(getCacheStatus()).resolves.toBeNull()
  })
})
