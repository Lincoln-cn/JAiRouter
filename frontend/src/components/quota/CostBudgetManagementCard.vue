<template>
  <ConfigSectionCard
    :title="t('quotaConfig.budget.title')"
    :description="t('quotaConfig.budget.description')"
    :error="loadError"
  >
    <template #actions>
      <el-button
        v-if="canWrite"
        type="primary"
        size="small"
        data-testid="budget-create"
        @click="openCreate"
      >
        {{ t('quotaConfig.budget.create') }}
      </el-button>
    </template>

    <el-skeleton v-if="loading" :rows="3" animated />
    <el-table v-else :data="budgets" border stripe style="width: 100%">
      <el-table-column :label="t('quotaConfig.budget.scopeColumn')" min-width="180">
        <template #default="{ row }">
          <el-tag size="small" :type="row.scopeType === 'GLOBAL' ? 'warning' : undefined" effect="plain">
            {{ scopeLabel(row) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column :label="t('quotaConfig.budget.periodColumn')" width="110">
        <template #default="{ row }">{{ periodLabel(row.period) }}</template>
      </el-table-column>
      <el-table-column prop="currency" :label="t('quotaConfig.budget.currencyColumn')" width="90" />
      <el-table-column :label="t('quotaConfig.budget.limitColumn')" min-width="150" align="right">
        <template #default="{ row }">{{ formatNumber(row.limitAmount, 8) }}</template>
      </el-table-column>
      <el-table-column :label="t('quotaConfig.budget.enabledColumn')" width="100">
        <template #default="{ row }">
          <el-tag size="small" :type="row.enabled ? 'success' : 'info'">
            {{ row.enabled ? t('quotaConfig.budget.enabledYes') : t('quotaConfig.budget.enabledNo') }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column v-if="canWrite" :label="t('quotaConfig.budget.actionsColumn')" width="230" fixed="right">
        <template #default="{ row }">
          <el-button
            link
            type="primary"
            size="small"
            data-testid="budget-edit"
            @click="openEdit(row)"
          >
            {{ t('quotaConfig.budget.edit') }}
          </el-button>
          <el-button
            link
            type="warning"
            size="small"
            data-testid="budget-toggle"
            :loading="togglingId === row.id"
            :disabled="togglingId !== null || deletingId !== null"
            @click="toggleEnabled(row)"
          >
            {{ row.enabled ? t('quotaConfig.budget.disable') : t('quotaConfig.budget.enable') }}
          </el-button>
          <ConfirmAction
            :title="t('quotaConfig.budget.deleteConfirmTitle', { scope: scopeLabel(row) })"
            :confirm-text="t('quotaConfig.budget.delete')"
            :cancel-text="t('quotaConfig.budget.cancel')"
            type="danger"
            :disabled="deletingId !== null || togglingId !== null"
            :loading="deletingId === row.id"
            @confirm="deleteBudget(row)"
          >
            <el-button
              link
              type="danger"
              size="small"
              data-testid="budget-delete"
              :disabled="deletingId !== null || togglingId !== null"
            >
              {{ t('quotaConfig.budget.delete') }}
            </el-button>
          </ConfirmAction>
        </template>
      </el-table-column>
      <template #empty>
        <EmptyState
          icon="DataLine"
          :title="t('quotaConfig.budget.emptyTitle')"
          :description="t('quotaConfig.budget.emptyDescription')"
        />
      </template>
    </el-table>

    <DetailDrawer v-model="editorVisible" :title="drawerTitle" :width="520">
      <el-form label-position="top" data-testid="budget-form" @submit.prevent="saveBudget">
        <el-form-item :label="t('quotaConfig.budget.scopeTypeLabel')">
          <el-select
            v-model="form.scopeType"
            data-testid="budget-scope-type"
            style="width: 100%"
            @change="handleScopeTypeChange"
          >
            <el-option value="GLOBAL" :label="t('quotaConfig.budget.scopeGlobalOption')" />
            <el-option value="API_KEY" :label="t('quotaConfig.budget.scopeApiKeyOption')" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="form.scopeType === 'API_KEY'" :label="t('quotaConfig.budget.scopeIdLabel')">
          <el-input
            v-model="form.scopeId"
            data-testid="budget-scope-id"
            :placeholder="t('quotaConfig.budget.scopeIdPlaceholder')"
          />
        </el-form-item>
        <p v-else class="budget-scope-fixed">{{ t('quotaConfig.budget.scopeGlobalHint') }}</p>
        <el-form-item :label="t('quotaConfig.budget.periodLabel')">
          <el-select v-model="form.period" data-testid="budget-period" style="width: 100%">
            <el-option value="DAILY" :label="t('quotaConfig.budget.periodDaily')" />
            <el-option value="MONTHLY" :label="t('quotaConfig.budget.periodMonthly')" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('quotaConfig.budget.currencyLabel')">
          <el-select v-model="form.currency" data-testid="budget-currency" style="width: 100%">
            <el-option v-for="c in COST_BUDGET_CURRENCIES" :key="c" :label="c" :value="c" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('quotaConfig.budget.limitLabel')">
          <el-input
            v-model="form.limitAmount"
            data-testid="budget-limit"
            :placeholder="t('quotaConfig.budget.limitPlaceholder')"
            inputmode="decimal"
          />
        </el-form-item>
        <el-form-item :label="t('quotaConfig.budget.enabledLabel')">
          <el-switch v-model="form.enabled" data-testid="budget-enabled" />
        </el-form-item>
      </el-form>
      <p v-if="formError" class="budget-form-error" data-testid="budget-form-error" role="alert">
        {{ formError }}
      </p>
      <template #footer>
        <div class="budget-drawer-footer">
          <el-button :disabled="saving" @click="editorVisible = false">
            {{ t('quotaConfig.budget.cancel') }}
          </el-button>
          <el-button
            type="primary"
            data-testid="budget-save"
            :loading="saving"
            :disabled="!canWrite"
            @click="saveBudget"
          >
            {{ t('quotaConfig.budget.save') }}
          </el-button>
        </div>
      </template>
    </DetailDrawer>
  </ConfigSectionCard>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import ConfigSectionCard from '@/components/config/ConfigSectionCard.vue'
import ConfirmAction from '@/components/ConfirmAction.vue'
import DetailDrawer from '@/components/DetailDrawer.vue'
import EmptyState from '@/components/EmptyState.vue'
import { usePermission } from '@/composables/usePermission'
import { formatNumber } from '@/utils/format'
import { COST_BUDGET_CURRENCIES, isValidBudgetLimit, normalizeScopeId } from '@/utils/costBudget'
import {
  createCostBudget,
  deleteCostBudget,
  getCostBudgets,
  updateCostBudget,
  type CostBudget,
  type CostBudgetPayload,
  type CostBudgetPeriod,
  type CostBudgetScopeType,
} from '@/api/quota'

const { t } = useI18n()
const { hasPermission } = usePermission()

const canWrite = computed(() => hasPermission('config:quota:write'))

const budgets = ref<CostBudget[]>([])
const loading = ref(false)
const loadError = ref('')

interface BudgetForm {
  scopeType: CostBudgetScopeType
  scopeId: string
  period: CostBudgetPeriod
  currency: string
  limitAmount: string
  enabled: boolean
}

const createDefaultForm = (): BudgetForm => ({
  scopeType: 'GLOBAL',
  scopeId: '*',
  period: 'DAILY',
  currency: 'USD',
  limitAmount: '',
  enabled: true,
})

const editorVisible = ref(false)
const editingId = ref<number | null>(null)
const form = reactive<BudgetForm>(createDefaultForm())
const formError = ref('')
const saving = ref(false)
const togglingId = ref<number | null>(null)
const deletingId = ref<number | null>(null)

const drawerTitle = computed(() =>
  editingId.value === null
    ? t('quotaConfig.budget.createTitle')
    : t('quotaConfig.budget.editTitle')
)

/** 后端/网络错误消息：优先取后端返回的 message */
const apiMessageOf = (error: unknown, fallback: string): string => {
  const candidate = error as { response?: { data?: { message?: string } }; message?: string }
  return candidate?.response?.data?.message || candidate?.message || fallback
}

const scopeLabel = (row: Pick<CostBudget, 'scopeType' | 'scopeId'>): string =>
  row.scopeType === 'GLOBAL'
    ? t('quotaConfig.budget.scopeGlobal')
    : `${t('quotaConfig.budget.scopeApiKey')} ${row.scopeId}`

const periodLabel = (period: CostBudgetPeriod): string =>
  period === 'DAILY'
    ? t('quotaConfig.budget.periodDaily')
    : t('quotaConfig.budget.periodMonthly')

/** 用户改动任何字段后，清除上一次的校验/保存错误 */
watch(
  form,
  () => {
    if (formError.value) formError.value = ''
  },
  { deep: true }
)

const loadBudgets = async (): Promise<void> => {
  loading.value = true
  loadError.value = ''
  try {
    budgets.value = await getCostBudgets()
  } catch (error) {
    budgets.value = []
    loadError.value = apiMessageOf(error, t('quotaConfig.budget.loadFailed'))
  } finally {
    loading.value = false
  }
}

const openCreate = (): void => {
  if (!canWrite.value) return
  editingId.value = null
  Object.assign(form, createDefaultForm())
  formError.value = ''
  editorVisible.value = true
}

const openEdit = (row: CostBudget): void => {
  if (!canWrite.value) return
  editingId.value = row.id
  Object.assign(form, {
    scopeType: row.scopeType,
    scopeId: row.scopeId,
    period: row.period,
    currency: row.currency,
    limitAmount: String(row.limitAmount),
    enabled: row.enabled,
  } satisfies BudgetForm)
  formError.value = ''
  editorVisible.value = true
}

/** 切换作用域类型时归一 scopeId（GLOBAL 固定 `*`，切回 API_KEY 时清掉 `*`） */
const handleScopeTypeChange = (value: string): void => {
  // v-model 在 @change 之前已写入；这里再显式同步一次，便于程序化调用/测试直接触发
  if (value === 'GLOBAL' || value === 'API_KEY') form.scopeType = value
  if (value === 'GLOBAL') {
    form.scopeId = '*'
  } else if (form.scopeId === '*') {
    form.scopeId = ''
  }
}

const validateForm = (): boolean => {
  if (form.scopeType !== 'GLOBAL' && form.scopeType !== 'API_KEY') {
    formError.value = t('quotaConfig.budget.scopeTypeInvalid')
    return false
  }
  if (form.scopeType === 'API_KEY' && !form.scopeId.trim()) {
    formError.value = t('quotaConfig.budget.scopeIdRequired')
    return false
  }
  if (form.period !== 'DAILY' && form.period !== 'MONTHLY') {
    formError.value = t('quotaConfig.budget.periodInvalid')
    return false
  }
  if (!(COST_BUDGET_CURRENCIES as readonly string[]).includes(form.currency)) {
    formError.value = t('quotaConfig.budget.currencyInvalid')
    return false
  }
  if (!isValidBudgetLimit(form.limitAmount)) {
    formError.value = t('quotaConfig.budget.limitInvalid')
    return false
  }
  return true
}

const buildPayload = (): CostBudgetPayload => ({
  scopeType: form.scopeType,
  scopeId: normalizeScopeId(form.scopeType, form.scopeId),
  period: form.period,
  currency: form.currency,
  limitAmount: Number(form.limitAmount.trim()),
  enabled: form.enabled,
})

const saveBudget = async (): Promise<void> => {
  if (!canWrite.value || saving.value) return
  formError.value = ''
  if (!validateForm()) return

  saving.value = true
  try {
    const payload = buildPayload()
    if (editingId.value === null) {
      await createCostBudget(payload)
      ElMessage.success(t('quotaConfig.budget.createSuccess'))
    } else {
      await updateCostBudget(editingId.value, payload)
      ElMessage.success(t('quotaConfig.budget.updateSuccess'))
    }
    editorVisible.value = false
    await loadBudgets()
  } catch (error) {
    formError.value = apiMessageOf(error, t('quotaConfig.budget.saveFailed'))
  } finally {
    saving.value = false
  }
}

const toggleEnabled = async (row: CostBudget): Promise<void> => {
  if (!canWrite.value || togglingId.value !== null || deletingId.value !== null) return
  togglingId.value = row.id
  try {
    await updateCostBudget(row.id, { enabled: !row.enabled })
    ElMessage.success(
      t(row.enabled ? 'quotaConfig.budget.disableSuccess' : 'quotaConfig.budget.enableSuccess')
    )
    await loadBudgets()
  } catch (error) {
    ElMessage.error(apiMessageOf(error, t('quotaConfig.budget.updateFailed')))
  } finally {
    togglingId.value = null
  }
}

const deleteBudget = async (row: CostBudget): Promise<void> => {
  if (!canWrite.value || deletingId.value !== null || togglingId.value !== null) return
  deletingId.value = row.id
  try {
    await deleteCostBudget(row.id)
    ElMessage.success(t('quotaConfig.budget.deleteSuccess'))
    await loadBudgets()
  } catch (error) {
    ElMessage.error(apiMessageOf(error, t('quotaConfig.budget.deleteFailed')))
  } finally {
    deletingId.value = null
  }
}

onMounted(loadBudgets)

defineExpose({ refresh: loadBudgets })
</script>

<style scoped>
.budget-scope-fixed {
  margin: -8px 0 16px;
  font-size: 12px;
  color: var(--ja-ink-2, var(--el-text-color-secondary));
}

.budget-form-error {
  margin: 0;
  padding: var(--ja-space-2, 8px) var(--ja-space-3, 12px);
  border-radius: var(--ja-radius, 4px);
  background: var(--el-color-danger-light-9);
  color: var(--el-color-danger);
  font-size: 13px;
  line-height: 1.5;
}

.budget-drawer-footer {
  display: flex;
  justify-content: flex-end;
  gap: var(--ja-space-2, 8px);
}
</style>
