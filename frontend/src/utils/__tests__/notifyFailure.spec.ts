import { beforeEach, describe, expect, it, vi } from 'vitest'

const { errorMock } = vi.hoisted(() => ({ errorMock: vi.fn() }))

vi.mock('element-plus', () => ({ ElMessage: { error: errorMock } }))

import { notifyFailure } from '../notifyFailure'

/**
 * #1507：页面 catch 只写 console.error 时，失败与「没有数据」在界面上完全同形。
 * 这里守住统一出口：既提示用户，也保留控制台明细。
 */
describe('notifyFailure（#1507）', () => {
  let consoleSpy: ReturnType<typeof vi.spyOn>

  beforeEach(() => {
    errorMock.mockClear()
    consoleSpy = vi.spyOn(console, 'error').mockImplementation(() => {})
    consoleSpy.mockClear()
  })

  it('把失败提示给用户', () => {
    notifyFailure('加载列表失败')

    expect(errorMock).toHaveBeenCalledTimes(1)
    expect(errorMock).toHaveBeenCalledWith('加载列表失败')
  })

  it('原始异常仍然写控制台，便于排障', () => {
    const original = new Error('boom')

    notifyFailure('加载列表失败', original)

    expect(consoleSpy).toHaveBeenCalledWith('加载列表失败', original)
    expect(errorMock).toHaveBeenCalledWith('加载列表失败')
  })
})
