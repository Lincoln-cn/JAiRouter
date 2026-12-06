/**
 * 黑名单接口的响应解包（#1497）。
 *
 * `request` 的响应拦截器返回的是 AxiosResponse 本身，页面按 RouterResponse 消费
 * （`res.success` / `res.data.content`）。api 层若把 AxiosResponse 直接当
 * RouterResponse 返回，页面不会报错、只会永远显示空列表，所以这里用断言把
 * 「拿到的是响应体而不是传输层对象」钉住。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'

const requestMock = vi.hoisted(() => vi.fn())

vi.mock('@/utils/request', () => ({ default: requestMock }))

import {
  addToBlacklist,
  cleanupExpiredBlacklist,
  getBlacklistPage,
  getBlacklistStats,
  removeFromBlacklist
} from '../blacklist'

function wrap(body: unknown) {
  return { data: body, status: 200, statusText: 'OK', headers: {}, config: {} }
}

beforeEach(() => {
  requestMock.mockReset()
})

describe('blacklist api 解包', () => {
  it('列表返回 RouterResponse 而不是 AxiosResponse', async () => {
    const body = {
      success: true,
      message: 'ok',
      data: { content: [{ id: 1 }], totalElements: 1, totalPages: 1, size: 10, first: true, last: true }
    }
    requestMock.mockResolvedValue(wrap(body))

    const res = await getBlacklistPage({ page: 0, size: 10 })

    expect(res).toBe(body)
    expect((res as unknown as { data?: unknown }).data).toBeDefined()
    expect(requestMock).toHaveBeenCalledWith({ url: '/security/blacklist/list', method: 'get', params: { page: 0, size: 10 } })
  })

  it('统计、新增、移除、清理都返回响应体', async () => {
    const bodies = [
      { success: true, data: { totalActive: 0 } },
      { success: true, data: { id: 9 } },
      { success: true, data: true },
      { success: true, data: 3 }
    ]
    for (const body of bodies) {
      requestMock.mockResolvedValueOnce(wrap(body))
    }

    await expect(getBlacklistStats()).resolves.toBe(bodies[0])
    await expect(
      addToBlacklist({ blacklistType: 'IP', targetValue: '1.2.3.4' })
    ).resolves.toBe(bodies[1])
    await expect(removeFromBlacklist(9)).resolves.toBe(bodies[2])
    await expect(cleanupExpiredBlacklist()).resolves.toBe(bodies[3])
  })

  it('错误响应同样按响应体透传，交由页面判断 success', async () => {
    const body = { success: false, message: '黑名单条目不存在', data: null }
    requestMock.mockResolvedValue(wrap(body))

    await expect(removeFromBlacklist(404)).resolves.toBe(body)
  })
})
