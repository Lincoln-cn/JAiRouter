<template>
  <div class="message-input">
    <div
      class="input-wrapper"
      :class="{ 'is-dragging': isDragging }"
      @dragenter.prevent="handleDragEnter"
      @dragover.prevent
      @dragleave.prevent="handleDragLeave"
      @drop.prevent="handleDrop"
      @paste="handlePaste"
    >
      <div
        v-if="attachments.length > 0 || isProcessing"
        class="attachment-previews"
        aria-live="polite"
      >
        <div v-for="attachment in attachments" :key="attachment.id" class="attachment-preview">
          <img
            :src="attachment.dataUrl"
            :alt="t('playgroundChat.images.previewAlt', { name: attachment.name })"
            class="attachment-thumb"
          />
          <button
            type="button"
            class="attachment-remove"
            :disabled="disabled || loading"
            :title="t('playgroundChat.images.remove')"
            :aria-label="`${t('playgroundChat.images.remove')}: ${attachment.name}`"
            @click="removeAttachment(attachment.id)"
          >
            <el-icon><Close /></el-icon>
          </button>
        </div>
        <div v-if="isProcessing" class="attachment-processing" role="status">
          <el-icon class="is-loading"><Loading /></el-icon>
          <span>{{ t('playgroundChat.images.processing') }}</span>
        </div>
      </div>

      <div class="input-row">
        <input
          ref="fileInputRef"
          class="file-input"
          type="file"
          accept="image/png,image/jpeg,image/webp,image/gif"
          multiple
          @change="handleFileChange"
        />
        <el-button
          text
          circle
          size="small"
          class="attach-button"
          :disabled="disabled || loading || isProcessing"
          :title="t('playgroundChat.images.attach')"
          :aria-label="t('playgroundChat.images.attach')"
          @click="openFilePicker"
        >
          <el-icon><Picture /></el-icon>
        </el-button>

        <el-input
          ref="textareaRef"
          v-model="inputContent"
          type="textarea"
          :autosize="{ minRows: 1, maxRows: 6 }"
          :placeholder="placeholderText"
          :disabled="disabled"
          :maxlength="maxLength"
          resize="none"
          class="input-textarea"
          @keydown="handleKeyDown"
        />

        <div class="input-actions">
          <el-button
            v-if="loading"
            type="danger"
            circle
            size="small"
            @click="handleCancel"
          >
            <el-icon><Close /></el-icon>
          </el-button>
          <el-button
            v-else
            type="primary"
            circle
            size="small"
            :disabled="!canSend"
            @click="handleSend"
          >
            <el-icon><Promotion /></el-icon>
          </el-button>
        </div>
      </div>

      <div v-if="isDragging" class="drop-overlay">{{ t('playgroundChat.images.dropHint') }}</div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, nextTick, onBeforeUnmount } from 'vue'
import { useI18n } from 'vue-i18n'
import { Promotion, Close, Picture, Loading } from '@element-plus/icons-vue'
import { ElInput, ElMessage } from 'element-plus'
import type {
  ChatImageAttachment,
  ChatSendPayload
} from '../../types/playground'
import {
  MAX_CHAT_REQUEST_BYTES,
  CHAT_IMAGE_ERROR_KEYS,
  createImageAttachment,
  getChatImageErrorKey
} from '../../utils/chatImages'

interface Props {
  disabled?: boolean
  loading?: boolean
  placeholder?: string
  maxLength?: number
}

const props = withDefaults(defineProps<Props>(), {
  disabled: false,
  loading: false,
  placeholder: '',
  maxLength: 8000
})

const emit = defineEmits<{
  submit: [payload: ChatSendPayload]
  cancel: []
}>()

const { t } = useI18n()

const inputContent = ref('')
const attachments = ref<ChatImageAttachment[]>([])
const isProcessing = ref(false)
const isDragging = ref(false)
const fileInputRef = ref<HTMLInputElement>()
const textareaRef = ref<InstanceType<typeof ElInput>>()
let attachmentsEpoch = 0

// 输入框占位文案（未传入时使用本地化默认值）
const placeholderText = computed(() => props.placeholder || t('playgroundChat.input.placeholderMessage'))

const canSend = computed(
  () =>
    !props.disabled &&
    !props.loading &&
    !isProcessing.value &&
    (inputContent.value.trim().length > 0 || attachments.value.length > 0)
)

const showImageError = (error: unknown) => {
  const key = getChatImageErrorKey(error) ?? CHAT_IMAGE_ERROR_KEYS['read-failed']
  ElMessage.error(t(key))
}

// 处理键盘事件
const handleKeyDown = (event: Event | KeyboardEvent) => {
  const kbEvent = event as KeyboardEvent
  if (kbEvent.key === 'Enter' && !kbEvent.shiftKey) {
    kbEvent.preventDefault()
    if (kbEvent.isComposing || !canSend.value) {
      return
    }
    handleSend()
  }
}

// 发送消息
const handleSend = () => {
  if (!canSend.value) return

  emit('submit', {
    text: inputContent.value,
    attachments: attachments.value.map(attachment => ({ ...attachment }))
  })
}

// 取消请求
const handleCancel = () => {
  emit('cancel')
}

const openFilePicker = () => {
  if (props.disabled || props.loading || isProcessing.value) return
  if (!fileInputRef.value) return
  // 允许选择同一文件后再次触发 change（例如暂时移除后又加回）
  fileInputRef.value.value = ''
  fileInputRef.value.click()
}

const handleFileChange = (event: Event) => {
  const input = event.target as HTMLInputElement | null
  const files = Array.from(input?.files ?? [])
  if (input) input.value = ''
  void addFiles(files)
}

const handleDragEnter = (event: DragEvent) => {
  if (event.dataTransfer?.types?.includes('Files')) {
    isDragging.value = true
  }
}

const handleDragLeave = (event: DragEvent) => {
  const wrapper = event.currentTarget as HTMLElement | null
  const nextTarget = event.relatedTarget as Node | null
  if (!wrapper || !nextTarget || !wrapper.contains(nextTarget)) {
    isDragging.value = false
  }
}

const handleDrop = (event: DragEvent) => {
  isDragging.value = false
  const files = Array.from(event.dataTransfer?.files ?? [])
  void addFiles(files)
}

const handlePaste = (event: ClipboardEvent) => {
  const files = Array.from(event.clipboardData?.items ?? [])
    .filter(item => item.kind === 'file')
    .map(item => item.getAsFile())
    .filter((file): file is File => !!file)
  if (files.length === 0) return
  event.preventDefault()
  void addFiles(files)
}

const addFiles = async (files: File[]) => {
  if (files.length === 0 || props.disabled || props.loading || isProcessing.value) return

  const epoch = attachmentsEpoch
  isProcessing.value = true
  try {
    for (const file of files) {
      try {
        const attachment = await createImageAttachment(file)
        if (epoch !== attachmentsEpoch) return
        const pendingBytes =
          attachments.value.reduce((total, item) => total + (item.dataUrl?.length ?? 0), 0) +
          (attachment.dataUrl?.length ?? 0)
        if (pendingBytes > MAX_CHAT_REQUEST_BYTES) {
          ElMessage.error(t(CHAT_IMAGE_ERROR_KEYS['request-too-large']))
          continue
        }
        attachments.value.push(attachment)
      } catch (error) {
        if (epoch !== attachmentsEpoch) return
        showImageError(error)
      }
    }
  } finally {
    if (epoch === attachmentsEpoch) isProcessing.value = false
  }
}

const removeAttachment = (attachmentId: string) => {
  if (props.disabled || props.loading) return
  attachments.value = attachments.value.filter(attachment => attachment.id !== attachmentId)
}

// 清空输入与尚未发送的图片；持有 generation 令牌让尚未完成的读取结果失效。
const clear = () => {
  attachmentsEpoch += 1
  inputContent.value = ''
  attachments.value = []
  isProcessing.value = false
  isDragging.value = false
  nextTick(() => {
    textareaRef.value?.focus()
  })
}

// 设置内容
const setContent = (content: string) => {
  inputContent.value = content
  nextTick(() => {
    textareaRef.value?.focus()
  })
}

// 获取焦点
const focus = () => {
  textareaRef.value?.focus()
}

onBeforeUnmount(() => {
  attachmentsEpoch += 1
  attachments.value = []
})

// 暴露方法
defineExpose({
  clear,
  setContent,
  focus
})
</script>

<style scoped>
.message-input {
  width: 100%;
}

.input-wrapper {
  position: relative;
  display: flex;
  flex-direction: column;
  gap: 8px;
  background-color: var(--ja-bg-page);
  border: 1px solid var(--el-border-color);
  border-radius: 12px;
  padding: 8px 12px;
  transition: border-color 0.2s;
}

.input-wrapper:focus-within {
  border-color: var(--ja-accent);
}

.input-wrapper.is-dragging {
  border-color: var(--ja-accent);
}

.drop-overlay {
  position: absolute;
  inset: 0;
  z-index: 2;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 8px;
  border: 1px dashed var(--ja-accent);
  border-radius: 11px;
  background-color: var(--ja-bg-page);
  color: var(--ja-accent);
  font-size: 13px;
  font-weight: 600;
  text-align: center;
  pointer-events: none;
}

.attachment-previews {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
}

.attachment-preview {
  position: relative;
  width: 64px;
  height: 64px;
  flex-shrink: 0;
}

.attachment-thumb {
  display: block;
  width: 100%;
  height: 100%;
  object-fit: cover;
  border: 1px solid var(--el-border-color);
  border-radius: 8px;
  background-color: var(--ja-bg-page);
}

.attachment-remove {
  position: absolute;
  top: -6px;
  right: -6px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 20px;
  height: 20px;
  padding: 0;
  border: 1px solid var(--el-border-color);
  border-radius: 50%;
  background-color: var(--ja-bg-page);
  color: var(--ja-ink-2);
  box-shadow: 0 1px 4px rgba(0, 0, 0, 0.18);
  cursor: pointer;
}

.attachment-remove:hover:not(:disabled) {
  border-color: var(--el-color-danger);
  color: var(--el-color-danger);
}

.attachment-remove:disabled {
  cursor: not-allowed;
  opacity: 0.5;
}

.attachment-processing {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  color: var(--ja-ink-3);
}

.input-row {
  display: flex;
  align-items: flex-end;
  gap: 8px;
  width: 100%;
}

.file-input {
  display: none;
}

.attach-button {
  flex-shrink: 0;
  color: var(--ja-ink-3);
}

.input-textarea {
  flex: 1;
  min-width: 0;
}

.input-textarea :deep(.el-textarea__inner) {
  border: none;
  padding: 0;
  box-shadow: none;
  resize: none;
  font-size: 14px;
  line-height: 1.5;
  background-color: transparent;
}

.input-textarea :deep(.el-textarea__inner:focus) {
  border: none;
  box-shadow: none;
}

.input-actions {
  flex-shrink: 0;
  display: flex;
  align-items: center;
}
</style>
