<template>
  <ConfigPageShell
    :title="t('modelPricing.pageTitle')"
    :description="t('modelPricing.pageDescription')"
    :loading="loading"
    :can-write="canWrite"
    :show-actions="false"
    @refresh="loadRows"
  >
    <template #toolbar>
      <div class="pricing-toolbar">
        <el-input
          v-model="filters.provider"
          :placeholder="t('modelPricing.table.provider')"
          clearable
          style="max-width: 180px"
        />
        <el-input
          v-model="filters.modelName"
          :placeholder="t('modelPricing.table.modelName')"
          clearable
          style="max-width: 200px"
        />
        <el-button type="primary" :loading="loading" @click="loadRows">
          {{ t('modelPricing.query') }}
        </el-button>
        <el-button @click="handleReset">{{ t('modelPricing.reset') }}</el-button>
        <el-button v-if="canWrite" v-permission="'config:pricing:write'" @click="openCreate">
          {{ t('modelPricing.add') }}
        </el-button>
      </div>
    </template>

    <p class="pricing-hint">{{ t('modelPricing.queryHint') }}</p>

    <el-alert
      v-if="!loading && rows.length === 0"
      :title="t('modelPricing.notReadyTitle')"
      :description="t('modelPricing.notReadyDescription')"
      type="info"
      :closable="false"
      show-icon
      style="margin-bottom: 16px"
    />

    <el-table v-loading="loading" :data="rows" border stripe style="width: 100%">
      <el-table-column prop="provider" :label="t('modelPricing.table.provider')" min-width="120" />
      <el-table-column prop="modelName" :label="t('modelPricing.table.modelName')" min-width="160" />
      <el-table-column :label="t('modelPricing.table.inputPrice')" min-width="150" align="right">
        <template #default="{ row }">{{ formatPrice(row.inputPricePerMillion) }}</template>
      </el-table-column>
      <el-table-column :label="t('modelPricing.table.outputPrice')" min-width="150" align="right">
        <template #default="{ row }">{{ formatPrice(row.outputPricePerMillion) }}</template>
      </el-table-column>
      <el-table-column prop="currency" :label="t('modelPricing.table.currency')" width="100" />
      <el-table-column prop="effectiveFrom" :label="t('modelPricing.table.effectiveFrom')" min-width="180" />
      <el-table-column v-if="canWrite" :label="t('modelPricing.table.actions')" width="120" fixed="right">
        <template #default="{ row }">
          <el-button v-permission="'config:pricing:write'" link type="danger" @click="handleDelete(row)">
            {{ t('modelPricing.delete') }}
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="dialogVisible" :title="t('modelPricing.formTitle')" width="560px">
      <el-form :model="form" label-width="180px">
        <el-form-item :label="t('modelPricing.form.provider')" required>
          <el-input v-model="form.provider" :placeholder="t('modelPricing.form.provider')" />
        </el-form-item>
        <el-form-item :label="t('modelPricing.form.modelName')" required>
          <el-input v-model="form.modelName" :placeholder="t('modelPricing.form.modelName')" />
        </el-form-item>
        <el-form-item :label="t('modelPricing.form.inputPrice')" required>
          <el-input-number v-model="form.inputPerMillion" :min="0" :step="0.01" :precision="4" controls-position="right" />
        </el-form-item>
        <el-form-item :label="t('modelPricing.form.outputPrice')" required>
          <el-input-number v-model="form.outputPerMillion" :min="0" :step="0.01" :precision="4" controls-position="right" />
        </el-form-item>
        <el-form-item :label="t('modelPricing.form.currency')">
          <el-input v-model="form.currency" maxlength="8" style="max-width: 140px" />
        </el-form-item>
        <el-form-item :label="t('modelPricing.form.effectiveFrom')">
          <el-date-picker
            v-model="form.effectiveFrom"
            type="datetime"
            value-format="YYYY-MM-DDTHH:mm:ss"
            :placeholder="t('modelPricing.form.effectiveFromHint')"
          />
          <p class="pricing-form-hint">{{ t('modelPricing.form.effectiveFromHint') }}</p>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">{{ t('modelPricing.cancel') }}</el-button>
        <el-button type="primary" :loading="saving" @click="handleSubmit">
          {{ t('modelPricing.save') }}
        </el-button>
      </template>
    </el-dialog>
  </ConfigPageShell>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import ConfigPageShell from '@/components/config/ConfigPageShell.vue'
import { usePermission } from '@/composables/usePermission'
import {
  deletePricing,
  listPricing,
  upsertPricing,
  type ModelPricingRow,
  type PricingPayload,
} from '@/api/cost'

const { t } = useI18n()
const { hasPermission } = usePermission()

const canWrite = computed(() => hasPermission('config:pricing:write'))

const rows = ref<ModelPricingRow[]>([])
const loading = ref(false)
const saving = ref(false)
const dialogVisible = ref(false)
const filters = reactive({ provider: '', modelName: '' })

const form = reactive({
  provider: '',
  modelName: '',
  inputPerMillion: 0,
  outputPerMillion: 0,
  currency: 'USD',
  effectiveFrom: '' as string,
})

/** 单价展示：保留 4 位小数，避免把 0.00015 显示成 0 */
const formatPrice = (raw: number | string): string => {
  const value = typeof raw === 'number' ? raw : Number(raw)
  if (!Number.isFinite(value)) return String(raw ?? '')
  return `${value.toFixed(4)} / 1M`
}

/** 单价必须是有限非负数；空值、NaN、负数一律拒（后端也要 > = 0） */
const isNonNegativeAmount = (value: unknown): boolean => {
  if (value === null || value === undefined || value === '') return false
  const parsed = typeof value === 'number' ? value : Number(value)
  return Number.isFinite(parsed) && parsed >= 0
}

const loadRows = async (): Promise<void> => {
  loading.value = true
  try {
    rows.value = await listPricing({
      provider: filters.provider.trim(),
      modelName: filters.modelName.trim(),
    })
  } finally {
    loading.value = false
  }
}

const handleReset = (): void => {
  filters.provider = ''
  filters.modelName = ''
  void loadRows()
}

const openCreate = (): void => {
  form.provider = ''
  form.modelName = ''
  form.inputPerMillion = 0
  form.outputPerMillion = 0
  form.currency = 'USD'
  form.effectiveFrom = ''
  dialogVisible.value = true
}

const handleSubmit = async (): Promise<void> => {
  if (!form.provider.trim() || !form.modelName.trim()) {
    ElMessage.warning(t('modelPricing.form.required'))
    return
  }
  if (!isNonNegativeAmount(form.inputPerMillion) || !isNonNegativeAmount(form.outputPerMillion)) {
    ElMessage.warning(t('modelPricing.form.invalidPrice'))
    return
  }
  const payload: PricingPayload = {
    provider: form.provider.trim(),
    modelName: form.modelName.trim(),
    inputPerMillion: Number(form.inputPerMillion),
    outputPerMillion: Number(form.outputPerMillion),
    currency: form.currency.trim() || undefined,
    // 留空表示按基线时间写入（后端用 1970-01-01）
    effectiveFrom: form.effectiveFrom ? form.effectiveFrom : null,
  }
  saving.value = true
  try {
    await upsertPricing(payload)
    ElMessage.success(t('modelPricing.saveSuccess'))
    dialogVisible.value = false
    await loadRows()
  } finally {
    saving.value = false
  }
}

const handleDelete = async (row: ModelPricingRow): Promise<void> => {
  try {
    await ElMessageBox.confirm(t('modelPricing.deleteConfirmHint'), t('modelPricing.deleteConfirm'), {
      type: 'warning',
      confirmButtonText: t('modelPricing.delete'),
      cancelButtonText: t('modelPricing.cancel'),
    })
  } catch {
    return
  }
  await deletePricing(row.id)
  ElMessage.success(t('modelPricing.deleteSuccess'))
  await loadRows()
}

onMounted(() => {
  void loadRows()
})
</script>

<style scoped>
.pricing-toolbar {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}

.pricing-hint {
  margin: 0 0 12px;
  color: var(--el-text-color-secondary);
  font-size: 13px;
}

.pricing-form-hint {
  margin: 4px 0 0;
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.4;
}
</style>
