/**
 * useChatSession 落盘：深层高频变更合并写入 localStorage，尾次调用保留最终内容
 *
 * 复现 issue #135 的持久化放大路径：旧实现每个 token 都会深层改写最后一条消息，
 * 触发 deep watch → saveToStorage（全量 JSON.stringify + setItem）。
 * 断言合并写入次数远小于变更次数，且最终落盘内容仍为完整文本。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { nextTick } from 'vue'
import { useChatSession } from '@/views/playground/composables/useChatSession'
import { buildChatRequestMessages } from '@/views/playground/utils/chatImages'

const STORAGE_KEY = 'jairouter_chat_sessions'

describe('useChatSession persistence', () => {
  beforeEach(() => {
    localStorage.clear()
    vi.useFakeTimers()
  })

  afterEach(() => {
    vi.restoreAllMocks()
    vi.useRealTimers()
    localStorage.clear()
  })

  it('coalesces rapid deep mutations into far fewer writes and keeps the final content', async () => {
    const { sessions, initialize, addMessage } = useChatSession()
    initialize()
    addMessage({ role: 'user', content: 'hi' })
    addMessage({ role: 'assistant', content: '' })

    const setItemSpy = vi.spyOn(localStorage, 'setItem')
    setItemSpy.mockClear()

    const N = 50
    const last = () => sessions.value[0].messages[sessions.value[0].messages.length - 1]
    for (let i = 1; i <= N; i++) {
      // 模拟旧实现里每 token 深层改写最后一条消息
      last().content = 'x'.repeat(i)
      await nextTick()
    }
    vi.advanceTimersByTime(500)

    // 远少于 N 次（leading + trailing 合并）
    expect(setItemSpy.mock.calls.length).toBeGreaterThan(0)
    expect(setItemSpy.mock.calls.length).toBeLessThan(N / 2)

    const stored = JSON.parse(localStorage.getItem(STORAGE_KEY)!)
    const msgs = stored[0].messages
    expect(msgs[msgs.length - 1].content).toBe('x'.repeat(N))
  })

  it('updateLastMessage persists the final content immediately (explicit save on complete)', () => {
    const { initialize, addMessage, updateLastMessage } = useChatSession()
    initialize()
    addMessage({ role: 'user', content: 'hi' })
    addMessage({ role: 'assistant', content: '' })

    const full = 'the final streamed answer'
    updateLastMessage(full)

    // 不依赖节流尾次调用，显式立即落盘
    const stored = JSON.parse(localStorage.getItem(STORAGE_KEY)!)
    const msgs = stored[0].messages
    expect(msgs[msgs.length - 1].content).toBe(full)
  })
})

describe('useChatSession image privacy boundary', () => {
  const dataUrl = 'data:image/png;base64,SECRET_IMAGE_BYTES'
  const attachment = {
    id: 'image_1',
    name: 'photo.png',
    mimeType: 'image/png' as const,
    size: 5,
    dataUrl
  }

  beforeEach(() => {
    localStorage.clear()
  })

  afterEach(() => {
    vi.restoreAllMocks()
    localStorage.clear()
  })

  it('stores metadata and parts but never the image data URL', () => {
    const { initialize, addMessage, messages } = useChatSession()
    initialize()
    addMessage({
      role: 'user',
      content: '看图',
      attachments: [attachment],
      parts: [
        { type: 'image', attachmentId: attachment.id },
        { type: 'text', text: '看图' }
      ]
    })

    const raw = localStorage.getItem(STORAGE_KEY)!
    expect(raw).not.toContain('data:image')
    expect(raw).not.toContain('SECRET_IMAGE_BYTES')
    const stored = JSON.parse(raw)[0].messages[0]
    expect(stored.attachments).toEqual([
      { id: 'image_1', name: 'photo.png', mimeType: 'image/png', size: 5 }
    ])
    expect(stored.parts).toEqual([
      { type: 'image', attachmentId: 'image_1' },
      { type: 'text', text: '看图' }
    ])
    // 活动会话本身仍可在本次页面运行中重发生图请求
    expect(messages.value[0].attachments?.[0].dataUrl).toBe(dataUrl)
    expect(buildChatRequestMessages(messages.value)[0].content).toEqual([
      { type: 'image_url', image_url: { url: dataUrl } },
      { type: 'text', text: '看图' }
    ])
  })

  it('drops data URLs found in legacy storage and blocks resending that history', () => {
    localStorage.setItem(
      STORAGE_KEY,
      JSON.stringify([
        {
          id: 'session_old',
          title: '旧图片对话',
          model: 'vision-model',
          createdAt: '2026-12-28T00:00:00.000Z',
          updatedAt: '2026-12-28T00:00:00.000Z',
          messages: [
            {
              role: 'user',
              content: '旧图',
              attachments: [attachment],
              parts: [{ type: 'image', attachmentId: 'image_1' }]
            }
          ]
        }
      ])
    )

    const { initialize, messages } = useChatSession()
    initialize()

    expect(messages.value[0].attachments?.[0].dataUrl).toBeUndefined()
    expect(() => buildChatRequestMessages(messages.value)).toThrowError(
      expect.objectContaining({ code: 'missing-history-image' })
    )
  })

  it('releases the previous session image bytes when creating or switching sessions', () => {
    const { initialize, addMessage, createNewSession, switchSession, sessions, activeSessionId } =
      useChatSession()
    initialize()
    addMessage({
      role: 'user',
      content: '第一张',
      attachments: [{ ...attachment }]
    })
    const firstId = activeSessionId.value
    const first = sessions.value.find(session => session.id === firstId)!
    expect(first.messages[0].attachments?.[0].dataUrl).toBe(dataUrl)

    createNewSession('vision-model')
    expect(first.messages[0].attachments?.[0].dataUrl).toBeUndefined()

    addMessage({
      role: 'user',
      content: '第二张',
      attachments: [{ ...attachment, id: 'image_2' }]
    })
    const secondId = activeSessionId.value
    const second = sessions.value.find(session => session.id === secondId)!
    expect(second.messages[0].attachments?.[0].dataUrl).toBe(dataUrl)

    switchSession(firstId)
    expect(second.messages[0].attachments?.[0].dataUrl).toBeUndefined()
    expect(JSON.stringify(sessions.value)).not.toContain('data:image')
  })

  it('derives the title only from text, keeping the default title for image-only messages', () => {
    const { initialize, addMessage, clearMessages, sessions } = useChatSession()
    initialize()

    addMessage({
      role: 'user',
      content: '  文字标题  ',
      attachments: [{ ...attachment }]
    })
    expect(sessions.value[0].title).toBe('文字标题')

    clearMessages()
    addMessage({
      role: 'user',
      content: '',
      attachments: [{ ...attachment }],
      parts: [{ type: 'image', attachmentId: attachment.id }]
    })
    expect(sessions.value[0].title).toBe('新对话')
  })
})
