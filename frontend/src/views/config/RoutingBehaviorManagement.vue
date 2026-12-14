<template>
  <ConfigPageShell
    :title="t('routing.pageTitle')"
    :description="t('routing.pageDescription')"
    :loading="loading"
    :saving="saving"
    :saving-label="t('routing.sectionTitle')"
    :dirty-count="dirtyCount"
    :can-write="canWrite"
    save-permission="config:routing:write"
    @refresh="loadAll"
    @save="handleSave"
    @discard="handleDiscard"
  >
    <el-alert
      v-if="loadError"
      :title="t('routing.loadFailedTitle')"
      :description="t('routing.loadFailedDescription')"
      type="error"
      :closable="false"
      show-icon
      style="margin-bottom: 16px"
    />

    <el-alert
      v-if="!config"
      :title="t('routing.notReadyTitle')"
      :description="t('routing.notReadyDescription')"
      type="warning"
      :closable="false"
      show-icon
      style="margin-bottom: 16px"
    />

    <template v-else>
      <ConfigSectionCard :title="t('routing.sectionTitle')" :error="switchError">
        <div class="runtime-config-grid">
          <div class="config-switch-item">
            <span class="config-switch-label">{{ t('routing.enabledLabel') }}</span>
            <SettingsSwitch
              :model-value="config.enabled"
              :disabled="!canWrite"
              :immediate-hint="t('routing.immediateHint')"
              :submit="submitEnabled"
              :confirm-title="t('routing.toggleConfirmTitle')"
              :confirm-message="t('routing.toggleConfirmMessage')"
            />
          </div>
        </div>

        <el-divider />

        <div class="prefix-field">
          <div class="prefix-field-label">{{ t('routing.allowedPrefixLabel') }}</div>
          <el-input
            v-model="form.allowedPrefix"
            :disabled="!canWrite"
            :placeholder="t('routing.allowedPrefixPlaceholder')"
            clearable
            style="max-width: 320px"
          />
          <p class="prefix-field-hint">{{ t('routing.allowedPrefixHint') }}</p>
          <p
            v-if="config.source"
            class="prefix-field-hint"
            :class="{ 'prefix-field-hint--warning': config.source === 'unreadable' }"
          >
            {{ sourceHint }}
          </p>
        </div>
      </ConfigSectionCard>

      <el-alert
        :title="t('routing.runtimeHintTitle')"
        :description="t('routing.runtimeHintDescription')"
        type="warning"
        :closable="false"
        show-icon
        style="margin-top: 16px"
      />

      <el-alert
        :title="t('routing.scopeHintTitle')"
        :description="t('routing.scopeHintDescription')"
        type="info"
        :closable="false"
        show-icon
        style="margin-top: 16px"
      />
    </template>
  </ConfigPageShell>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import ConfigPageShell from '@/components/config/ConfigPageShell.vue'
import ConfigSectionCard from '@/components/config/ConfigSectionCard.vue'
import SettingsSwitch from '@/components/config/SettingsSwitch.vue'
import { usePermission } from '@/composables/usePermission'
import {
  getTagsHeaderConfig,
  updateTagsHeaderConfig,
  type TagsHeaderConfig,
} from '@/api/routing'

const { t } = useI18n()
const { hasPermission } = usePermission()

const canWrite = computed(() => hasPermission('config:routing:write'))

const loading = ref(false)
const saving = ref(false)
const loadError = ref(false)
const config = ref<TagsHeaderConfig | null>(null)
/** 即时开关失败信息 */
const switchError = ref('')

const form = reactive({ allowedPrefix: 'x-' })
const baseline = reactive({ allowedPrefix: 'x-' })

const dirtyCount = computed(() => (form.allowedPrefix !== baseline.allowedPrefix ? 1 : 0))

const sourceHint = computed(() => {
  if (config.value?.source === 'persisted') return t('routing.storagePersistedHint')
  if (config.value?.source === 'unreadable') return t('routing.storageUnreadableHint')
  return t('routing.storageDefaultHint')
})

const applyConfig = (snapshot: TagsHeaderConfig): void => {
  config.value = snapshot
  form.allowedPrefix = snapshot.allowedPrefix
  baseline.allowedPrefix = snapshot.allowedPrefix
}

const loadAll = async (): Promise<void> => {
  loading.value = true
  loadError.value = false
  try {
    const snapshot = await getTagsHeaderConfig()
    if (snapshot) applyConfig(snapshot)
  } catch (error) {
    loadError.value = true
    ElMessage.error(error instanceof Error ? error.message : String(error))
  } finally {
    loading.value = false
  }
}

/**
 * 即时提交总闸；失败时把开关回弹到上一个状态。
 */
const onEnabledChange = async (next: boolean): Promise<void> => {
  switchError.value = ''
  const previous = config.value?.enabled ?? true
  if (config.value) config.value.enabled = next
  try {
    const snapshot = await updateTagsHeaderConfig({ enabled: next })
    applyConfig(snapshot)
  } catch (error) {
    switchError.value = error instanceof Error ? error.message : String(error)
    if (config.value) config.value.enabled = previous
  }
}

const submitEnabled = (next: boolean): Promise<void> => onEnabledChange(next)

const handleSave = async (): Promise<void> => {
  saving.value = true
  try {
    const snapshot = await updateTagsHeaderConfig({ allowedPrefix: form.allowedPrefix })
    applyConfig(snapshot)
    ElMessage.success(t('routing.saveSuccess'))
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : String(error))
  } finally {
    saving.value = false
  }
}

const handleDiscard = (): void => {
  form.allowedPrefix = baseline.allowedPrefix
}

onMounted(() => {
  void loadAll()
})
</script>

<style scoped>
.runtime-config-grid {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.config-switch-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}

.config-switch-label {
  font-size: 14px;
  color: var(--el-text-color-regular);
}

.prefix-field {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.prefix-field-label {
  font-size: 14px;
  color: var(--el-text-color-regular);
}

.prefix-field-hint {
  margin: 0;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.prefix-field-hint--warning {
  color: var(--el-color-warning);
}
</style>
