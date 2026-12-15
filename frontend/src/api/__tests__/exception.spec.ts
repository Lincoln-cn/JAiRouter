/**
 * 异常事件 API 的失败语义（#1884）：
 * success=false 不得被解包成空数组冒充「没有异常」。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'

const requestMock = vi.hoisted(() => ({ get: vi.fn() }))

vi.mock('@/utils/request', () => ({ default: requestMock }))

import { getRecentExceptionEvents } from '../exception'

const wrap = (body: unknown) => ({ data: body, status: 200, statusText: 'OK', headers: {}, config: {} })

beforeEach(() => {
  requestMock.get.mockReset()
})

describe('exception API（#1884）', () => {
  it('success=false 时拒绝，不返回空数组', async () => {
    requestMock.get.mockResolvedValueOnce(wrap({ success: false, message: '查询失败', data: null }))

    await expect(getRecentExceptionEvents(5)).rejects.toThrow('查询失败')
    expect(requestMock.get).toHaveBeenCalledWith('/exceptions/recent', { params: { limit: 5 } })
  })

  it('data 不是数组时拒绝', async () => {
    requestMock.get.mockResolvedValueOnce(wrap({ success: true, data: null }))

    await expect(getRecentExceptionEvents(5)).rejects.toThrow()
  })

  it('success=true 时返回 data 数组', async () => {
    requestMock.get.mockResolvedValueOnce(wrap({ success: true, data: [{ eventId: 'e1' }] }))

    await expect(getRecentExceptionEvents(5)).resolves.toEqual([{ eventId: 'e1' }])
  })
})
