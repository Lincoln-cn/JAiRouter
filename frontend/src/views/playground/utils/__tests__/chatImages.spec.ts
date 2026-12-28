import { describe, expect, it } from 'vitest'
import {
  ChatImageInputError,
  MAX_CHAT_REQUEST_BYTES,
  assertChatRequestSize,
  buildChatRequestMessages,
  createImageAttachment,
  createUserChatMessage,
  detectImageMimeType,
  getSerializedByteLength,
  stripImageDataForPersistence,
  type ChatImageAttachment
} from '@/views/playground/utils/chatImages'
import type { ChatMessage } from '@/views/playground/types/playground'

const PNG_BYTES = new Uint8Array([
  0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x00, 0x00, 0x0d
])
const JPEG_BYTES = new Uint8Array([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10])
const GIF_BYTES = new TextEncoder().encode('GIF89a-small-gif')
const WEBP_BYTES = new Uint8Array([
  0x52, 0x49, 0x46, 0x46, 0x10, 0x00, 0x00, 0x00, 0x57, 0x45, 0x42, 0x50, 0x56, 0x50
])

const makeAttachment = (
  id: string,
  overrides: Partial<ChatImageAttachment> = {}
): ChatImageAttachment => ({
  id,
  name: `${id}.png`,
  mimeType: 'image/png',
  size: 12,
  dataUrl: `data:image/png;base64,${id}`,
  ...overrides
})

const expectImageError = async (promise: Promise<unknown>, code: string) => {
  const error = await promise.catch((caught: unknown) => caught)
  expect(error).toBeInstanceOf(ChatImageInputError)
  expect((error as ChatImageInputError).code).toBe(code)
}

describe('chat image validation', () => {
  it('detects PNG, JPEG, GIF and WebP by magic bytes only', () => {
    expect(detectImageMimeType(PNG_BYTES)).toBe('image/png')
    expect(detectImageMimeType(JPEG_BYTES)).toBe('image/jpeg')
    expect(detectImageMimeType(GIF_BYTES)).toBe('image/gif')
    expect(detectImageMimeType(WEBP_BYTES)).toBe('image/webp')
    expect(detectImageMimeType(new TextEncoder().encode('<svg></svg>'))).toBeNull()
    expect(detectImageMimeType(new Uint8Array())).toBeNull()
  })

  it('rejects a non-image MIME declaration', async () => {
    const file = new File([PNG_BYTES], 'pixel.txt', { type: 'text/plain' })
    await expectImageError(createImageAttachment(file), 'unsupported-type')
  })

  it('rejects a file whose declared MIME disagrees with its actual bytes', async () => {
    const file = new File([JPEG_BYTES], 'fake.png', { type: 'image/png' })
    await expectImageError(createImageAttachment(file), 'invalid-image')
  })

  it('rejects bytes that are not a supported image', async () => {
    const file = new File([new TextEncoder().encode('not an image')], 'fake.gif', {
      type: 'image/gif'
    })
    await expectImageError(createImageAttachment(file), 'invalid-image')
  })

  it('builds a validated data URL with the sniffed MIME type', async () => {
    const file = new File([PNG_BYTES], 'pixel.bin', { type: '' })
    const attachment = await createImageAttachment(file)
    const expectedBase64 = btoa(String.fromCharCode(...PNG_BYTES))

    expect(attachment).toMatchObject({
      name: 'pixel.bin',
      mimeType: 'image/png',
      size: PNG_BYTES.length,
      dataUrl: `data:image/png;base64,${expectedBase64}`
    })
    expect(attachment.id).toMatch(/^image_/)
  })

  it('rejects an image whose encoded data URL would exceed the limit', async () => {
    const file = new File([PNG_BYTES], 'pixel.png', { type: 'image/png' })
    const maxEncodedBytes = 'data:image/png;base64,'.length + 16 - 1
    await expectImageError(
      createImageAttachment(file, { maxEncodedBytes }),
      'image-too-large'
    )
  })

  it('checks the serialized UTF-8 request size against the 10 MiB default', () => {
    const payload = { message: '中文', image: 'data:image/png;base64,AAAA' }
    const bytes = new TextEncoder().encode(JSON.stringify(payload)).byteLength

    expect(MAX_CHAT_REQUEST_BYTES).toBe(10 * 1024 * 1024)
    expect(getSerializedByteLength(payload)).toBe(bytes)
    expect(assertChatRequestSize(payload, bytes)).toBe(bytes)
    expect(() => assertChatRequestSize(payload, bytes - 1)).toThrow(ChatImageInputError)

    try {
      assertChatRequestSize(payload, bytes - 1)
    } catch (error) {
      expect((error as ChatImageInputError).code).toBe('request-too-large')
    }
  })
})

describe('playground chat wire payload', () => {
  it('keeps the plain-text request shape unchanged', () => {
    const messages: ChatMessage[] = [
      { role: 'system', content: 'be brief' },
      { role: 'user', content: 'hello' },
      { role: 'assistant', content: 'hi' }
    ]

    expect(buildChatRequestMessages(messages)).toEqual([
      { role: 'system', content: 'be brief' },
      { role: 'user', content: 'hello' },
      { role: 'assistant', content: 'hi' }
    ])
  })

  it('creates an image-only user message without an empty text part', () => {
    const image = makeAttachment('only')
    const message = createUserChatMessage('   ', [image])

    expect(message.content).toBe('')
    expect(message.attachments).toHaveLength(1)
    expect(message.attachments?.[0]).not.toBe(image)
    expect(message.parts).toEqual([{ type: 'image', attachmentId: 'only' }])
  })

  it('places images first and text last, preserving the selected image order', () => {
    const first = makeAttachment('first')
    const second = makeAttachment('second')
    const message = createUserChatMessage('  compare these  ', [first, second])

    expect(message.content).toBe('compare these')
    expect(message.parts).toEqual([
      { type: 'image', attachmentId: 'first' },
      { type: 'image', attachmentId: 'second' },
      { type: 'text', text: 'compare these' }
    ])
    expect(buildChatRequestMessages([message])).toEqual([
      {
        role: 'user',
        content: [
          { type: 'image_url', image_url: { url: first.dataUrl } },
          { type: 'image_url', image_url: { url: second.dataUrl } },
          { type: 'text', text: 'compare these' }
        ]
      }
    ])
  })

  it('honours the stored parts order for interleaved text and images', () => {
    const first = makeAttachment('first')
    const second = makeAttachment('second')
    const message: ChatMessage = {
      role: 'user',
      content: '',
      attachments: [first, second],
      parts: [
        { type: 'text', text: 'before' },
        { type: 'image', attachmentId: 'first' },
        { type: 'text', text: 'between' },
        { type: 'image', attachmentId: 'second' }
      ]
    }

    expect(buildChatRequestMessages([message])).toEqual([
      {
        role: 'user',
        content: [
          { type: 'text', text: 'before' },
          { type: 'image_url', image_url: { url: first.dataUrl } },
          { type: 'text', text: 'between' },
          { type: 'image_url', image_url: { url: second.dataUrl } }
        ]
      }
    ])
  })

  it('refuses to silently resend history when any referenced image is missing', () => {
    const history: ChatMessage[] = [
      {
        role: 'user',
        content: 'old image',
        attachments: [makeAttachment('old', { dataUrl: undefined })],
        parts: [{ type: 'image', attachmentId: 'old' }]
      },
      { role: 'assistant', content: 'ok' },
      createUserChatMessage('new text')
    ]

    expect(() => buildChatRequestMessages(history)).toThrowError(
      expect.objectContaining({ code: 'missing-history-image' })
    )
  })

  it('rejects an image part that references an unknown attachment', () => {
    const message: ChatMessage = {
      role: 'user',
      content: 'broken',
      attachments: [makeAttachment('known')],
      parts: [{ type: 'image', attachmentId: 'missing' }]
    }

    expect(() => buildChatRequestMessages([message])).toThrowError(
      expect.objectContaining({ code: 'missing-history-image' })
    )
  })

  it('strips base64 image data for persistence without mutating the live session', () => {
    const image = makeAttachment('live')
    const sessions = [
      { id: 's1', title: 't', model: 'm', messages: [createUserChatMessage('text', [image])] }
    ]

    const persisted = stripImageDataForPersistence(sessions)
    const attachment = persisted[0].messages[0].attachments?.[0]

    expect(attachment).toEqual({
      id: 'live',
      name: 'live.png',
      mimeType: 'image/png',
      size: 12
    })
    expect(JSON.stringify(persisted)).not.toContain('data:image')
    expect(sessions[0].messages[0].attachments?.[0].dataUrl).toBe(image.dataUrl)
  })
})
