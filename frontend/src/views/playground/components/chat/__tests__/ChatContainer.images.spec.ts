import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, nextTick, type Ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import zhPlaygroundChat from '@/locales/zh-CN/playgroundChat.json'
import type {
  ChatImageAttachment,
  ChatMessage,
  ChatRequestConfig,
  ChatSendPayload
} from '../../types/playground'

const testState = vi.hoisted(() => ({ messages: null as unknown }))
const sessionMocks = vi.hoisted(() => ({
  initialize: vi.fn(),
  createNewSession: vi.fn(),
  addMessage: vi.fn(),
  updateLastMessage: vi.fn(),
  clearMessages: vi.fn()
}))
const streamingMocks = vi.hoisted(() => ({
  cancelStream: vi.fn(),
  createStreamRequest: vi.fn(),
  handleStreamResponse: vi.fn()
}))
const apiMocks = vi.hoisted(() => ({ sendServiceRequest: vi.fn() }))

vi.mock('@/views/playground/composables/useChatSession', async () => {
  const { ref } = await import('vue')
  const messages = ref<ChatMessage[]>([])
  testState.messages = messages
  return {
    useChatSession: () => ({
      messages,
      initialize: sessionMocks.initialize,
      createNewSession: sessionMocks.createNewSession,
      addMessage: (message: ChatMessage) => {
        messages.value.push(message)
        sessionMocks.addMessage(message)
      },
      updateLastMessage: (content: string) => {
        const last = messages.value[messages.value.length - 1]
        if (last) last.content = content
        sessionMocks.updateLastMessage(content)
      },
      clearMessages: () => {
        messages.value.splice(0)
        sessionMocks.clearMessages()
      }
    })
  }
})

vi.mock('@/views/playground/composables/useStreaming', async () => {
  const { ref } = await import('vue')
  return {
    useStreaming: () => ({
      isStreaming: ref(false),
      streamingContent: ref(''),
      cancelStream: streamingMocks.cancelStream,
      createStreamRequest: streamingMocks.createStreamRequest,
      handleStreamResponse: streamingMocks.handleStreamResponse
    })
  }
})

vi.mock('@/composables/usePlaygroundData', async () => {
  const { ref } = await import('vue')
  return {
    usePlaygroundData: () => ({
      availableInstances: ref([]),
      instancesLoading: ref(false),
      initializeData: vi.fn(),
      refreshData: vi.fn()
    })
  }
})

vi.mock('@/composables/useRoutePreselect', () => ({
  useRoutePreselect: () => ({ requestedServiceType: () => undefined }),
  preselectInstanceName: () => undefined
}))

vi.mock('@/api/playground', () => ({
  sendServiceRequest: apiMocks.sendServiceRequest
}))

vi.mock('@/views/playground/utils/errorHandler', () => ({
  parseErrorMessage: vi.fn((error: unknown) => String(error)),
  getErrorSuggestion: vi.fn(() => null)
}))

import ChatContainer from '../ChatContainer.vue'

const i18n = createI18n({
  legacy: false,
  locale: 'zh-CN',
  missingWarn: false,
  fallbackWarn: false,
  messages: { 'zh-CN': zhPlaygroundChat }
})

const inputMethods = {
  clear: vi.fn(),
  setContent: vi.fn(),
  focus: vi.fn()
}

const ElSelectStub = defineComponent({
  name: 'ElSelect',
  props: { modelValue: { type: String, default: '' } },
  emits: ['update:modelValue'],
  template: '<div class="el-select-stub" />'
})

const MessageInputStub = defineComponent({
  name: 'MessageInput',
  emits: ['submit', 'cancel'],
  setup(_props, { expose }) {
    expose(inputMethods)
    return {}
  },
  template: '<div class="message-input-stub" />'
})

const MessageListStub = defineComponent({
  name: 'MessageList',
  props: {
    messages: { type: Array, default: () => [] },
    loading: { type: Boolean, default: false },
    streamingContent: { type: String, default: '' }
  },
  emits: ['copy', 'regenerate'],
  template: '<div class="message-list-stub" />'
})

const ChatConfigPanelStub = defineComponent({
  name: 'ChatConfigPanel',
  props: {
    modelValue: { type: Object, default: () => ({}) },
    disabled: { type: Boolean, default: false }
  },
  emits: ['update:modelValue'],
  template: '<div class="config-panel-stub" />'
})

const stubs = {
  'el-select': ElSelectStub,
  'el-option': true,
  'el-button': { template: '<button><slot /></button>' },
  'el-icon': { template: '<span><slot /></span>' },
  MessageList: MessageListStub,
  MessageInput: MessageInputStub,
  ChatConfigPanel: ChatConfigPanelStub
}

const messagesRef = () => testState.messages as Ref<ChatMessage[]>

const attachment: ChatImageAttachment = {
  id: 'image_1',
  name: 'pixel.png',
  mimeType: 'image/png',
  size: 12,
  dataUrl: 'data:image/png;base64,AAAA'
}

const makeImageMessage = (image: ChatImageAttachment = attachment): ChatMessage => ({
  role: 'user',
  content: '看图',
  attachments: [image],
  parts: [
    { type: 'image', attachmentId: image.id },
    { type: 'text', text: '看图' }
  ]
})

const mountReady = async () => {
  const wrapper = mount(ChatContainer, {
    global: { plugins: [i18n], stubs }
  })
  await nextTick()
  wrapper.findComponent(ElSelectStub).vm.$emit('update:modelValue', 'vision-model')
  await nextTick()
  return wrapper
}

const submitDraft = async (
  wrapper: Awaited<ReturnType<typeof mountReady>>,
  payload: ChatSendPayload
) => {
  wrapper.findComponent(MessageInputStub).vm.$emit('submit', payload)
  await flushPromises()
}

const errorSpy = vi
  .spyOn(ElMessage, 'error')
  .mockImplementation((() => ({ close: () => {} })) as unknown as typeof ElMessage.error)

beforeEach(() => {
  vi.clearAllMocks()
  errorSpy.mockClear()
  Object.values(inputMethods).forEach(method => method.mockClear())
  localStorage.clear()
  messagesRef().value = []
  streamingMocks.createStreamRequest.mockResolvedValue({})
  streamingMocks.handleStreamResponse.mockImplementation(
    async (_response: unknown, handlers: { onComplete: (content: string) => void }) => {
      handlers.onComplete('assistant-ok')
    }
  )
  apiMocks.sendServiceRequest.mockResolvedValue({
    data: { choices: [{ message: { content: 'nonstream-ok' } }] }
  })
})

describe('ChatContainer image requests', () => {
  it('sends full history with an image wire part in streaming chat', async () => {
    messagesRef().value = [
      { role: 'system', content: 'be brief' },
      { role: 'user', content: 'hi' },
      { role: 'assistant', content: 'hello' }
    ]
    const wrapper = await mountReady()

    await submitDraft(wrapper, { text: ' 请看图 ', attachments: [attachment] })

    expect(streamingMocks.createStreamRequest).toHaveBeenCalledTimes(1)
    const [url, config, headers] = streamingMocks.createStreamRequest.mock.calls[0] as [
      string,
      ChatRequestConfig,
      Record<string, string>
    ]
    expect(url).toContain('/v1/chat/completions')
    expect(config.model).toBe('vision-model')
    expect(config.stream).toBe(true)
    expect(config.messages).toEqual([
      { role: 'system', content: 'be brief' },
      { role: 'user', content: 'hi' },
      { role: 'assistant', content: 'hello' },
      {
        role: 'user',
        content: [
          { type: 'image_url', image_url: { url: attachment.dataUrl } },
          { type: 'text', text: '请看图' }
        ]
      }
    ])
    expect(headers).toEqual({})
    expect(inputMethods.clear).toHaveBeenCalledTimes(1)
    expect(messagesRef().value).toHaveLength(5)
    expect(messagesRef().value[3]).toMatchObject({
      role: 'user',
      content: '请看图',
      attachments: [attachment],
      parts: [
        { type: 'image', attachmentId: 'image_1' },
        { type: 'text', text: '请看图' }
      ]
    })
    expect(messagesRef().value[4]).toMatchObject({ role: 'assistant', content: 'assistant-ok' })
    wrapper.unmount()
  })

  it('sends the same image wire payload in non-streaming chat', async () => {
    const wrapper = await mountReady()
    await wrapper.find('.toolbar-left button').trigger('click')
    await nextTick()
    wrapper.findComponent(ChatConfigPanelStub).vm.$emit('update:modelValue', {
      stream: false,
      temperature: 0.2,
      maxTokens: 128,
      topP: 0.8,
      frequencyPenalty: 0,
      presencePenalty: 0
    })
    await nextTick()

    await submitDraft(wrapper, { text: '', attachments: [attachment] })

    expect(streamingMocks.createStreamRequest).not.toHaveBeenCalled()
    expect(apiMocks.sendServiceRequest).toHaveBeenCalledTimes(1)
    const [service, config] = apiMocks.sendServiceRequest.mock.calls[0] as [
      string,
      ChatRequestConfig,
      Record<string, string>
    ]
    expect(service).toBe('chat')
    expect(config.stream).toBe(false)
    expect(config.messages).toEqual([
      {
        role: 'user',
        content: [{ type: 'image_url', image_url: { url: attachment.dataUrl } }]
      }
    ])
    expect(messagesRef().value.at(-1)?.content).toBe('nonstream-ok')
    expect(inputMethods.clear).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('rejects sending when refreshed history has an image without memory data', async () => {
    messagesRef().value = [
      makeImageMessage({ ...attachment, dataUrl: undefined }),
      { role: 'assistant', content: '旧回复' }
    ]
    const wrapper = await mountReady()

    await submitDraft(wrapper, { text: '新的问题', attachments: [] })

    expect(errorSpy).toHaveBeenCalledWith(
      '当前对话历史中有图片已不在内存中，无法重新发送或重新生成，请新建对话并重新添加图片'
    )
    expect(sessionMocks.addMessage).not.toHaveBeenCalled()
    expect(inputMethods.clear).not.toHaveBeenCalled()
    expect(streamingMocks.createStreamRequest).not.toHaveBeenCalled()
    expect(apiMocks.sendServiceRequest).not.toHaveBeenCalled()
    expect(messagesRef().value.map(message => message.content)).toEqual(['看图', '旧回复'])
    wrapper.unmount()
  })

  it('rejects an oversized full request without clearing the draft or mutating history', async () => {
    const wrapper = await mountReady()
    const hugeImage: ChatImageAttachment = {
      ...attachment,
      dataUrl: `data:image/png;base64,${'A'.repeat(10 * 1024 * 1024)}`
    }

    await submitDraft(wrapper, { text: '', attachments: [hugeImage] })

    expect(errorSpy).toHaveBeenCalledWith(
      '本次请求体（含图片 Base64）超过 10 MiB，请移除部分图片或压缩后再试'
    )
    expect(sessionMocks.addMessage).not.toHaveBeenCalled()
    expect(inputMethods.clear).not.toHaveBeenCalled()
    expect(streamingMocks.createStreamRequest).not.toHaveBeenCalled()
    expect(apiMocks.sendServiceRequest).not.toHaveBeenCalled()
    expect(messagesRef().value).toHaveLength(0)
    wrapper.unmount()
  })

  it('re-sends the original image when regenerating from live history', async () => {
    messagesRef().value = [makeImageMessage(), { role: 'assistant', content: '旧回答' }]
    const wrapper = await mountReady()

    wrapper.findComponent(MessageListStub).vm.$emit('regenerate')
    await flushPromises()

    expect(streamingMocks.createStreamRequest).toHaveBeenCalledTimes(1)
    const config = streamingMocks.createStreamRequest.mock.calls[0][1] as ChatRequestConfig
    expect(config.messages).toEqual([
      {
        role: 'user',
        content: [
          { type: 'image_url', image_url: { url: attachment.dataUrl } },
          { type: 'text', text: '看图' }
        ]
      }
    ])
    expect(messagesRef().value).toHaveLength(2)
    expect(messagesRef().value[0].attachments?.[0].dataUrl).toBe(attachment.dataUrl)
    expect(messagesRef().value[1]).toMatchObject({ role: 'assistant', content: 'assistant-ok' })
    wrapper.unmount()
  })

  it('refuses to regenerate when a historical image only remains as metadata', async () => {
    messagesRef().value = [
      makeImageMessage({ ...attachment, dataUrl: undefined }),
      { role: 'assistant', content: '旧回答' }
    ]
    const wrapper = await mountReady()

    wrapper.findComponent(MessageListStub).vm.$emit('regenerate')
    await flushPromises()

    expect(errorSpy).toHaveBeenCalledWith(
      '当前对话历史中有图片已不在内存中，无法重新发送或重新生成，请新建对话并重新添加图片'
    )
    expect(streamingMocks.createStreamRequest).not.toHaveBeenCalled()
    expect(apiMocks.sendServiceRequest).not.toHaveBeenCalled()
    expect(sessionMocks.addMessage).not.toHaveBeenCalled()
    expect(messagesRef().value).toHaveLength(2)
    expect(messagesRef().value[1]).toMatchObject({ role: 'assistant', content: '旧回答' })
    expect(inputMethods.clear).not.toHaveBeenCalled()
    wrapper.unmount()
  })
})
