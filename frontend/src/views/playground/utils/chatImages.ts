import { uid } from '@/utils/uid'
import type {
  ChatImageAttachment,
  ChatImageMimeType,
  ChatMessage,
  ChatMessagePart,
  ChatRequestMessage,
  ChatWireContentPart
} from '../types/playground'

/** 与后端默认请求体上限保持一致（含 JSON 外壳与 Base64 编码后的大小）。 */
export const MAX_CHAT_REQUEST_BYTES = 10 * 1024 * 1024

export const CHAT_IMAGE_MIME_TYPES: readonly ChatImageMimeType[] = [
  'image/png',
  'image/jpeg',
  'image/webp',
  'image/gif'
]

export type ChatImageInputErrorCode =
  | 'unsupported-type'
  | 'invalid-image'
  | 'image-too-large'
  | 'request-too-large'
  | 'missing-history-image'
  | 'read-failed'

/** 图片输入的可判别错误，界面据此映射本地化提示。 */
export class ChatImageInputError extends Error {
  constructor(public readonly code: ChatImageInputErrorCode) {
    super(code)
    this.name = 'ChatImageInputError'
  }
}

export const CHAT_IMAGE_ERROR_KEYS: Record<ChatImageInputErrorCode, string> = {
  'unsupported-type': 'playgroundChat.images.errors.unsupportedType',
  'invalid-image': 'playgroundChat.images.errors.invalidData',
  'image-too-large': 'playgroundChat.images.errors.imageTooLarge',
  'request-too-large': 'playgroundChat.images.errors.requestTooLarge',
  'missing-history-image': 'playgroundChat.images.errors.missingHistoryImage',
  'read-failed': 'playgroundChat.images.errors.readFailed'
}

export function getChatImageErrorKey(error: unknown): string | null {
  if (error instanceof ChatImageInputError) {
    return CHAT_IMAGE_ERROR_KEYS[error.code]
  }
  return null
}

export function isChatImageMimeType(value: string): value is ChatImageMimeType {
  return (CHAT_IMAGE_MIME_TYPES as readonly string[]).includes(value)
}

const hasBytesAt = (bytes: Uint8Array, offset: number, expected: readonly number[]) => {
  if (bytes.length < offset + expected.length) return false
  return expected.every((value, index) => bytes[offset + index] === value)
}

const ascii = (value: string): number[] => Array.from(value, char => char.charCodeAt(0))

/** 只看文件魔数，不信任文件名、扩展名或浏览器声明的 MIME。 */
export function detectImageMimeType(bytes: Uint8Array): ChatImageMimeType | null {
  if (hasBytesAt(bytes, 0, [0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a])) {
    return 'image/png'
  }
  if (hasBytesAt(bytes, 0, [0xff, 0xd8, 0xff])) {
    return 'image/jpeg'
  }
  if (hasBytesAt(bytes, 0, ascii('GIF87a')) || hasBytesAt(bytes, 0, ascii('GIF89a'))) {
    return 'image/gif'
  }
  if (
    hasBytesAt(bytes, 0, ascii('RIFF')) &&
    hasBytesAt(bytes, 8, ascii('WEBP')) &&
    bytes.length >= 12
  ) {
    return 'image/webp'
  }
  return null
}

export function getEncodedImageDataUrlBytes(byteLength: number, mimeType: ChatImageMimeType): number {
  const prefix = `data:${mimeType};base64,`.length
  return prefix + Math.ceil(byteLength / 3) * 4
}

const bytesToBase64 = (bytes: Uint8Array): string => {
  const chunkSize = 0x8000
  let binary = ''
  for (let offset = 0; offset < bytes.length; offset += chunkSize) {
    const chunk = bytes.subarray(offset, offset + chunkSize)
    binary += String.fromCharCode(...chunk)
  }
  return btoa(binary)
}

export interface CreateImageAttachmentOptions {
  /** 仅用于测试更小的上限；生产默认值与后端一致。 */
  maxEncodedBytes?: number
}

/**
 * 读取并校验收到的图片文件。
 * - 拒绝 SVG 等非位图类型、空文件、伪造 MIME 与损坏魔数；
 * - 在编码前检查 Base64 膨胀后的 data URL 大小；
 * - data URL 只返回给当前运行时内存，持久化由调用方剥离。
 */
export async function createImageAttachment(
  file: File,
  options: CreateImageAttachmentOptions = {}
): Promise<ChatImageAttachment> {
  const declaredType = (file.type || '').toLowerCase()
  if (declaredType && !isChatImageMimeType(declaredType)) {
    throw new ChatImageInputError('unsupported-type')
  }
  if (file.size === 0) {
    throw new ChatImageInputError('invalid-image')
  }

  let buffer: ArrayBuffer
  try {
    buffer = await file.arrayBuffer()
  } catch {
    throw new ChatImageInputError('read-failed')
  }

  const bytes = new Uint8Array(buffer)
  if (bytes.length === 0) {
    throw new ChatImageInputError('invalid-image')
  }

  const detected = detectImageMimeType(bytes)
  if (!detected || (declaredType && declaredType !== detected)) {
    throw new ChatImageInputError('invalid-image')
  }

  const maxEncodedBytes = options.maxEncodedBytes ?? MAX_CHAT_REQUEST_BYTES
  if (getEncodedImageDataUrlBytes(bytes.length, detected) > maxEncodedBytes) {
    throw new ChatImageInputError('image-too-large')
  }

  return {
    id: uid('image_'),
    name: file.name || 'image',
    mimeType: detected,
    size: bytes.length,
    dataUrl: `data:${detected};base64,${bytesToBase64(bytes)}`
  }
}

/** 生成一条用户消息；只有含图时才带 attachments / parts，纯文本消息形状保持原样。 */
export function createUserChatMessage(
  rawText: string,
  attachments: ChatImageAttachment[] = []
): ChatMessage {
  const text = rawText.trim()
  if (attachments.length === 0) {
    return { role: 'user', content: text }
  }

  const copies = attachments.map(attachment => ({ ...attachment }))
  const parts: ChatMessagePart[] = copies.map(attachment => ({
    type: 'image',
    attachmentId: attachment.id
  }))
  if (text) {
    parts.push({ type: 'text', text })
  }

  return {
    role: 'user',
    content: text,
    attachments: copies,
    parts
  }
}

/**
 * 将界面会话消息转换成 /v1/chat/completions 的 wire messages。
 *
 * 历史中任一有图消息缺少 dataUrl（例如刷新后只剩元数据）时整体拒绝，
 * 绝不静默退回纯文本；无图消息始终发送字符串 content，保持旧请求完全兼容。
 */
export function buildChatRequestMessages(messages: ChatMessage[]): ChatRequestMessage[] {
  return messages.map((message): ChatRequestMessage => {
    const attachments = message.attachments ?? []
    const parts = message.parts ?? []
    if (attachments.length === 0 && parts.length === 0) {
      return { role: message.role, content: message.content }
    }

    const byId = new Map(attachments.map(attachment => [attachment.id, attachment]))
    if (attachments.some(attachment => !attachment.dataUrl)) {
      throw new ChatImageInputError('missing-history-image')
    }

    const effectiveParts: ChatMessagePart[] =
      parts.length > 0
        ? parts
        : [
            ...attachments.map(attachment => ({
              type: 'image' as const,
              attachmentId: attachment.id
            })),
            ...(message.content
              ? [{ type: 'text' as const, text: message.content }]
              : [])
          ]

    const content: ChatWireContentPart[] = effectiveParts.map(part => {
      if (part.type === 'text') {
        return { type: 'text', text: part.text }
      }
      const attachment = byId.get(part.attachmentId)
      if (!attachment?.dataUrl) {
        throw new ChatImageInputError('missing-history-image')
      }
      return {
        type: 'image_url',
        image_url: { url: attachment.dataUrl }
      }
    })

    return { role: message.role, content }
  })
}

export function getSerializedByteLength(payload: unknown): number {
  const serialized = JSON.stringify(payload)
  if (serialized === undefined) return 0
  return new TextEncoder().encode(serialized).byteLength
}

/** 校验实际即将发送的 JSON 请求体；返回 UTF-8 字节数。 */
export function assertChatRequestSize(
  payload: unknown,
  maxBytes: number = MAX_CHAT_REQUEST_BYTES
): number {
  const bytes = getSerializedByteLength(payload)
  if (bytes > maxBytes) {
    throw new ChatImageInputError('request-too-large')
  }
  return bytes
}

/**
 * 持久化副本：保留图片元信息与 parts（刷新后可以显示脱敏占位），
 * 但绝不保留 dataUrl / Base64；原始会话对象不被修改。
 */
export function stripImageDataForPersistence<
  T extends { messages: ChatMessage[] }
>(sessions: T[]): T[] {
  return sessions.map(session => ({
    ...session,
    messages: session.messages.map(message => {
      if (!message.attachments) return { ...message }
      return {
        ...message,
        attachments: message.attachments.map(attachment => ({
          id: attachment.id,
          name: attachment.name,
          mimeType: attachment.mimeType,
          size: attachment.size
        }))
      }
    })
  })) as T[]
}

/** 会话不再处于活动状态时，把内存里的 Base64 字段也一并释放。 */
export function releaseImageDataFromMessages(messages: ChatMessage[]): void {
  for (const message of messages) {
    if (!message.attachments) continue
    for (const attachment of message.attachments) {
      if ('dataUrl' in attachment) {
        delete attachment.dataUrl
      }
    }
  }
}
