import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import MessageBubble from '../MessageBubble.vue'
import zhPlaygroundChat from '@/locales/zh-CN/playgroundChat.json'
import type { ChatImageAttachment, ChatMessagePart } from '../../types/playground'

const i18n = createI18n({
  legacy: false,
  locale: 'zh-CN',
  missingWarn: false,
  fallbackWarn: false,
  messages: {
    'zh-CN': {
      ...zhPlaygroundChat,
      playgroundCommon: {
        role: { user: '用户', assistant: '助手', system: '系统' },
        action: { copy: '复制', regenerate: '重新生成' },
        message: { copiedToClipboard: '已复制', copyFailed: '复制失败' }
      }
    }
  }
})

const makeAttachment = (
  id: string,
  dataUrl: string | null = `data:image/png;base64,${id}`
): ChatImageAttachment => ({
  id,
  name: `${id}.png`,
  mimeType: 'image/png',
  size: 12,
  dataUrl: dataUrl ?? undefined
})

const mountBubble = (props: {
  content: string
  attachments?: ChatImageAttachment[]
  parts?: ChatMessagePart[]
}) =>
  mount(MessageBubble, {
    props: { role: 'user', ...props },
    global: {
      plugins: [i18n],
      stubs: {
        'el-avatar': { template: '<span><slot /></span>' },
        'el-icon': { template: '<span><slot /></span>' },
        'el-button': { template: '<button><slot /></button>' },
        MarkdownRenderer: true,
        Picture: true
      }
    }
  })

describe('MessageBubble image rendering', () => {
  it('renders text and images strictly in parts order', () => {
    const first = makeAttachment('first')
    const second = makeAttachment('second')
    const wrapper = mountBubble({
      content: '',
      attachments: [first, second],
      parts: [
        { type: 'text', text: '前面' },
        { type: 'image', attachmentId: 'first' },
        { type: 'text', text: '中间' },
        { type: 'image', attachmentId: 'second' }
      ]
    })

    const nodes = wrapper.findAll('.message-rich-content > *')
    expect(nodes.map(node => node.element.tagName)).toEqual(['DIV', 'IMG', 'DIV', 'IMG'])
    expect(nodes[0].classes()).toContain('message-text')
    expect(nodes[0].text()).toBe('前面')
    expect(nodes[1].attributes('src')).toBe(first.dataUrl)
    expect(nodes[1].attributes('alt')).toContain('first.png')
    expect(nodes[2].text()).toBe('中间')
    expect(nodes[3].attributes('src')).toBe(second.dataUrl)
  })

  it('shows a visible placeholder instead of a broken image when memory data is gone', () => {
    const wrapper = mountBubble({
      content: '旧文字仍然保留',
      attachments: [makeAttachment('refreshed', null)],
      parts: [
        { type: 'image', attachmentId: 'refreshed' },
        { type: 'text', text: '旧文字仍然保留' }
      ]
    })

    expect(wrapper.find('img').exists()).toBe(false)
    expect(wrapper.find('.message-image-placeholder').text()).toBe('图片已不在当前会话内存中')
    expect(wrapper.find('.message-image-placeholder').attributes('aria-label')).toBe(
      '图片占位（原图不可用）'
    )
    expect(wrapper.find('.message-text').text()).toBe('旧文字仍然保留')
    expect(wrapper.html()).not.toContain('data:image')
  })

  it('falls back to images then text for an older message without parts', () => {
    const image = makeAttachment('legacy')
    const wrapper = mountBubble({
      content: '回退文字',
      attachments: [image]
    })

    const nodes = wrapper.findAll('.message-rich-content > *')
    expect(nodes.map(node => node.element.tagName)).toEqual(['IMG', 'DIV'])
    expect(nodes[0].attributes('src')).toBe(image.dataUrl)
    expect(nodes[1].text()).toBe('回退文字')
  })

  it('leaves the existing plain-text rendering untouched', () => {
    const wrapper = mountBubble({ content: '只有文字' })

    expect(wrapper.find('.message-rich-content').exists()).toBe(false)
    expect(wrapper.find('.message-text').text()).toBe('只有文字')
    expect(wrapper.find('img').exists()).toBe(false)
  })
})
