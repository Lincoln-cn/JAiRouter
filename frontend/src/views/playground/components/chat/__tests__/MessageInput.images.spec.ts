import { afterEach, describe, expect, it, vi } from 'vitest'
import { defineComponent } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import MessageInput from '../MessageInput.vue'
import zhPlaygroundChat from '@/locales/zh-CN/playgroundChat.json'

const PNG_HEADER = new Uint8Array([
  0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x00, 0x00, 0x0d
])

const makePngFile = (name: string, content: Uint8Array = PNG_HEADER) =>
  new File([content], name, { type: 'image/png' })

const i18n = createI18n({
  legacy: false,
  locale: 'zh-CN',
  missingWarn: false,
  fallbackWarn: false,
  messages: { 'zh-CN': zhPlaygroundChat }
})

const ElButtonStub = defineComponent({
  name: 'ElButton',
  props: { disabled: Boolean },
  emits: ['click'],
  template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>'
})

const mountInput = () =>
  mount(MessageInput, {
    global: {
      plugins: [i18n],
      stubs: {
        'el-button': ElButtonStub,
        'el-icon': { template: '<span><slot /></span>' }
      }
    }
  })

const selectFiles = async (wrapper: VueWrapper, files: File[]) => {
  const input = wrapper.find('input[type="file"]')
  Object.defineProperty(input.element, 'files', { value: files, configurable: true })
  await input.trigger('change')
  await flushPromises()
}

const dispatchWithDataTransfer = async (
  wrapper: VueWrapper,
  type: 'dragenter' | 'dragleave' | 'drop',
  dataTransfer: unknown
) => {
  const event = new Event(type, { bubbles: true, cancelable: true })
  Object.defineProperty(event, 'dataTransfer', { value: dataTransfer })
  wrapper.find('.input-wrapper').element.dispatchEvent(event)
  await flushPromises()
}

const dispatchPaste = async (wrapper: VueWrapper, files: File[]) => {
  const event = new Event('paste', { bubbles: true, cancelable: true })
  Object.defineProperty(event, 'clipboardData', {
    value: {
      items: files.map(file => ({ kind: 'file', getAsFile: () => file }))
    }
  })
  wrapper.find('.input-wrapper').element.dispatchEvent(event)
  await flushPromises()
}

const errorSpy = vi
  .spyOn(ElMessage, 'error')
  .mockImplementation((() => ({ close: () => {} })) as unknown as typeof ElMessage.error)

afterEach(() => {
  errorSpy.mockClear()
})

describe('MessageInput image attachments', () => {
  it('previews a selected image, sends an image-only payload and can remove it', async () => {
    const wrapper = mountInput()
    const submitButton = wrapper.find('.input-actions button')
    expect(submitButton.attributes('disabled')).toBeDefined()

    await selectFiles(wrapper, [makePngFile('selected.png')])

    const thumb = wrapper.find('.attachment-thumb')
    expect(thumb.exists()).toBe(true)
    expect(thumb.attributes('src')).toMatch(/^data:image\/png;base64,/)
    expect(submitButton.attributes('disabled')).toBeUndefined()

    await submitButton.trigger('click')
    const payload = wrapper.emitted('submit')?.[0]?.[0] as {
      text: string
      attachments: Array<{ name: string; mimeType: string; dataUrl: string }>
    }
    expect(payload.text).toBe('')
    expect(payload.attachments).toHaveLength(1)
    expect(payload.attachments[0]).toMatchObject({
      name: 'selected.png',
      mimeType: 'image/png'
    })
    expect(payload.attachments[0].dataUrl).toMatch(/^data:image\/png;base64,/)

    await wrapper.find('.attachment-remove').trigger('click')
    expect(wrapper.find('.attachment-preview').exists()).toBe(false)
    expect(wrapper.find('.input-actions button').attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })

  it('adds dropped images and shows the drag overlay while dragging files', async () => {
    const wrapper = mountInput()
    const file = makePngFile('dropped.png')
    const dataTransfer = { files: [file], types: ['Files'] }

    await dispatchWithDataTransfer(wrapper, 'dragenter', dataTransfer)
    expect(wrapper.find('.drop-overlay').exists()).toBe(true)

    await dispatchWithDataTransfer(wrapper, 'drop', dataTransfer)
    expect(wrapper.find('.drop-overlay').exists()).toBe(false)
    expect(wrapper.findAll('.attachment-preview')).toHaveLength(1)
    expect(wrapper.find('.attachment-thumb').attributes('src')).toContain('data:image/png;base64,')
    wrapper.unmount()
  })

  it('adds an image pasted from the clipboard', async () => {
    const wrapper = mountInput()

    await dispatchPaste(wrapper, [makePngFile('pasted.png')])

    expect(wrapper.findAll('.attachment-preview')).toHaveLength(1)
    expect(wrapper.find('.attachment-thumb').attributes('alt')).toContain('pasted.png')
    wrapper.unmount()
  })

  it('shows a localized error and keeps the draft when a file is not a supported image', async () => {
    const wrapper = mountInput()

    await selectFiles(wrapper, [
      new File(['plain text'], 'notes.txt', { type: 'text/plain' }),
      new File([new TextEncoder().encode('<svg />')], 'vector.svg', { type: 'image/svg+xml' })
    ])

    expect(wrapper.find('.attachment-preview').exists()).toBe(false)
    expect(errorSpy).toHaveBeenCalledTimes(2)
    expect(errorSpy).toHaveBeenCalledWith('仅支持 PNG、JPEG、WebP、GIF 图片')
    wrapper.unmount()
  })

  it('rejects the attachment that would push the pending request past 10 MiB', async () => {
    const wrapper = mountInput()
    const large = new Uint8Array(4 * 1024 * 1024)
    large.set(PNG_HEADER)

    await selectFiles(wrapper, [
      makePngFile('first.png', large),
      makePngFile('second.png', large)
    ])

    expect(wrapper.findAll('.attachment-preview')).toHaveLength(1)
    expect(errorSpy).toHaveBeenCalledWith(
      '本次请求体（含图片 Base64）超过 10 MiB，请移除部分图片或压缩后再试'
    )
    wrapper.unmount()
  })
})
