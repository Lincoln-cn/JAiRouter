/**
 * JWT 清理接口的响应形状（#2040：旧前端类型仍读取 cleanedTokens / cleanedBlacklistEntries）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'

const requestMock = vi.hoisted(() => ({
  post: vi.fn()
}))

vi.mock('@/utils/request', () => ({ default: requestMock }))

import { cleanupExpiredTokens } from '../jwtToken'

beforeEach(() => {
  requestMock.post.mockReset()
})

describe('cleanupExpiredTokens', () => {
  it('原样返回后端清理结果中的 removedTokens / removedBlacklistEntries 等字段', async () => {
    const result = {
      removedTokens: 5,
      removedBlacklistEntries: 3,
      startTime: '2026-12-24T19:00:00',
      endTime: '2026-12-24T19:00:01',
      durationMs: 1000,
      success: true,
      errorMessage: null,
      details: { tokenCleanupSuccess: true, blacklistCleanupSuccess: true },
      totalRemoved: 8
    }
    requestMock.post.mockResolvedValue({ data: { success: true, message: 'ok', data: result } })

    await expect(cleanupExpiredTokens()).resolves.toBe(result)
    expect(requestMock.post).toHaveBeenCalledWith('/auth/jwt/cleanup')
  })

  it('响应缺少 data 时按新的清理结果形状兜底', async () => {
    requestMock.post.mockResolvedValue({ data: { success: true, data: null } })

    await expect(cleanupExpiredTokens()).resolves.toMatchObject({
      removedTokens: 0,
      removedBlacklistEntries: 0,
      success: true
    })
  })
})
