<template>
  <PageSkeleton :title="t('alertRules.pageTitle')">
    <template #actions>
      <el-button :icon="Refresh" :loading="loading" @click="reload">
        {{ t('alertRules.refresh') }}
      </el-button>
      <el-button v-if="canWrite" type="primary" :icon="Plus" @click="openCreate">
        {{ t('alertRules.create') }}
      </el-button>
    </template>

    <template #stats>
      <MetricStrip :items="metricItems" :loading="loading" :columns="4" />
    </template>

    <template #toolbar>
      <FilterBar :collapsible="false">
        <el-form :inline="true" class="ar-form" @submit.prevent="search">
          <el-form-item :label="t('alertRules.filters.keyword')">
            <el-input
              v-model="query.keyword"
              clearable
              :placeholder="t('alertRules.filters.keywordPlaceholder')"
              class="ar-width-lg"
              @keyup.enter="search"
            />
          </el-form-item>
          <el-form-item :label="t('alertRules.filters.enabled')">
            <el-select
              v-model="query.enabled"
              clearable
              :placeholder="t('alertRules.filters.enabledPlaceholder')"
              class="ar-width"
            >
              <el-option value="true" :label="t('alertRules.enabledOptions.true')" />
              <el-option value="false" :label="t('alertRules.enabledOptions.false')" />
            </el-select>
          </el-form-item>
          <el-form-item :label="t('alertRules.filters.severity')">
            <el-select v-model="query.severity" clearable class="ar-width">
              <el-option v-for="item in SEVERITIES" :key="item" :value="item" :label="severityLabel(item)" />
            </el-select>
          </el-form-item>
          <el-form-item :label="t('alertRules.filters.metric')">
            <el-select v-model="query.metric" clearable class="ar-width">
              <el-option v-for="item in METRIC_KEYS" :key="item" :value="item" :label="metricLabel(item)" />
            </el-select>
          </el-form-item>
          <el-form-item>
            <el-button type="primary" :loading="loading" @click="search">
              {{ t('alertRules.search') }}
            </el-button>
            <el-button @click="resetFilters">{{ t('alertRules.reset') }}</el-button>
          </el-form-item>
        </el-form>
      </FilterBar>
    </template>

    <div v-if="errorMessage" class="ar-error" role="alert">{{ errorMessage }}</div>

    <el-card shadow="never">
      <el-table
        v-show="loading || rows.length > 0"
        v-loading="loading"
        :data="rows"
        stripe
        border
        :empty-text="t('alertRules.table.empty')"
      >
        <el-table-column :label="t('alertRules.table.name')" min-width="190">
          <template #default="{ row }">
            <div class="ar-name">{{ row.name }}</div>
            <div v-if="row.description" class="ar-desc">{{ row.description }}</div>
          </template>
        </el-table-column>
        <el-table-column :label="t('alertRules.table.condition')" min-width="210">
          <template #default="{ row }">{{ conditionText(row) }}</template>
        </el-table-column>
        <el-table-column :label="t('alertRules.table.severity')" width="100">
          <template #default="{ row }">
            <el-tag :type="severityTagType(row.severity)" size="small">{{ severityLabel(row.severity) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column :label="t('alertRules.table.scope')" min-width="140">
          <template #default="{ row }">{{ scopeText(row) }}</template>
        </el-table-column>
        <el-table-column :label="t('alertRules.table.state')" width="110">
          <template #default="{ row }">
            <el-tag :type="stateTagType(row.state)" size="small">{{ stateLabel(row.state) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column :label="t('alertRules.table.enabled')" width="90">
          <template #default="{ row }">
            <el-switch
              :model-value="row.enabled"
              :disabled="!canWrite || togglingId === row.id"
              :loading="togglingId === row.id"
              @change="onToggle(row, $event)"
            />
          </template>
        </el-table-column>
        <el-table-column :label="t('alertRules.table.lastEvaluated')" min-width="150">
          <template #default="{ row }">{{ formatDateTime(row.lastEvaluatedAt) }}</template>
        </el-table-column>
        <el-table-column :label="t('alertRules.table.actions')" width="200" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openHistory(row)">
              {{ t('alertRules.actions.history') }}
            </el-button>
            <el-button v-if="canWrite" link type="primary" size="small" @click="openEdit(row)">
              {{ t('alertRules.actions.edit') }}
            </el-button>
            <ConfirmAction
              v-if="canWrite"
              :title="t('alertRules.delete.confirm', { name: row.name })"
              :confirm-text="t('alertRules.actions.delete')"
              :cancel-text="t('alertRules.form.cancel')"
              type="danger"
              :disabled="deletingId === row.id"
              @confirm="removeRule(row)"
            >
              <el-button
                link
                type="danger"
                size="small"
                :loading="deletingId === row.id"
              >
                {{ t('alertRules.actions.delete') }}
              </el-button>
            </ConfirmAction>
          </template>
        </el-table-column>
      </el-table>
      <EmptyState
        v-if="!loading && rows.length === 0"
        icon="Bell"
        :title="t('alertRules.table.empty')"
        :description="t('alertRules.empty.description')"
      >
        <template v-if="canWrite" #actions>
          <el-button type="primary" :icon="Plus" @click="openCreate">
            {{ t('alertRules.create') }}
          </el-button>
        </template>
      </EmptyState>
      <el-pagination
        v-if="total > 0"
        class="ar-pagination"
        :current-page="query.page + 1"
        :page-size="query.size"
        :page-sizes="[10, 20, 50]"
        :total="total"
        layout="total, sizes, prev, pager, next"
        @current-change="onPageChange"
        @size-change="onSizeChange"
      />
    </el-card>

    <el-drawer
      v-model="formVisible"
      direction="rtl"
      :title="formTitle"
      :size="formDrawerSize"
      :close-on-click-modal="false"
      destroy-on-close
      @closed="onFormClosed"
    >
      <el-form :model="form" label-width="160px" @submit.prevent="submitForm">
        <el-form-item :label="t('alertRules.form.name')" required>
          <el-input
            v-model="form.name"
            maxlength="128"
            :placeholder="t('alertRules.form.namePlaceholder')"
          />
        </el-form-item>
        <el-form-item :label="t('alertRules.form.description')">
          <el-input
            v-model="form.description"
            type="textarea"
            :rows="2"
            maxlength="512"
            show-word-limit
            :placeholder="t('alertRules.form.descriptionPlaceholder')"
          />
        </el-form-item>
        <el-form-item :label="t('alertRules.form.metric')" required>
          <el-select v-model="form.metric" class="ar-full" @change="onFormMetricChange">
            <el-option
              v-for="item in metricOptionsForForm"
              :key="item.key"
              :value="item.key"
              :label="metricLabel(item.key, item.name)"
            />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('alertRules.form.operator')" required>
          <el-select v-model="form.operator" class="ar-full">
            <el-option v-for="item in OPERATORS" :key="item" :value="item" :label="operatorLabel(item)" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('alertRules.form.threshold')" required>
          <el-input-number
            v-model="form.threshold"
            :controls="false"
            class="ar-number"
            :placeholder="t('alertRules.form.thresholdPlaceholder')"
          />
        </el-form-item>
        <el-form-item :label="t('alertRules.form.windowSeconds')" required>
          <el-input-number
            v-model="form.windowSeconds"
            :min="60"
            :max="86400"
            :step="60"
            class="ar-number"
          />
          <div class="ar-hint">{{ t('alertRules.form.windowHint') }}</div>
        </el-form-item>
        <el-form-item :label="t('alertRules.form.forSeconds')">
          <el-input-number
            v-model="form.forSeconds"
            :min="0"
            :max="86400"
            :step="60"
            class="ar-number"
          />
          <div class="ar-hint">{{ t('alertRules.form.forHint') }}</div>
        </el-form-item>
        <el-form-item :label="t('alertRules.form.severity')" required>
          <el-select v-model="form.severity" class="ar-full">
            <el-option v-for="item in SEVERITIES" :key="item" :value="item" :label="severityLabel(item)" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('alertRules.form.scopeType')" required>
          <el-select v-model="form.scopeType" class="ar-full" @change="onFormScopeChange">
            <el-option v-for="item in SCOPE_TYPES" :key="item" :value="item" :label="scopeLabel(item)" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="form.scopeType !== 'GLOBAL'" :label="t('alertRules.form.scopeValue')" required>
          <el-input
            v-model="form.scopeValue"
            maxlength="128"
            :placeholder="t('alertRules.form.scopeValuePlaceholder')"
          />
        </el-form-item>
        <el-form-item :label="t('alertRules.form.cooldownSeconds')">
          <el-input-number
            v-model="form.cooldownSeconds"
            :min="0"
            :max="86400"
            :step="60"
            class="ar-number"
          />
          <div class="ar-hint">{{ t('alertRules.form.cooldownHint') }}</div>
        </el-form-item>
        <el-form-item v-if="isCostMetric(form.metric)" :label="t('alertRules.form.currency')" required>
          <el-select v-model="form.currency" class="ar-full">
            <el-option v-for="item in CURRENCIES" :key="item" :value="item" :label="item" />
          </el-select>
        </el-form-item>
      </el-form>
      <div v-if="formError" class="ar-error" role="alert">{{ formError }}</div>
      <template #footer>
        <el-button @click="formVisible = false">{{ t('alertRules.form.cancel') }}</el-button>
        <el-button type="primary" :loading="saving" @click="submitForm">
          {{ t('alertRules.form.save') }}
        </el-button>
      </template>
    </el-drawer>

    <DetailDrawer v-model="historyVisible" :title="historyTitle" :width="860">
      <el-form :inline="true" class="ar-form" @submit.prevent="searchHistory">
        <el-form-item :label="t('alertRules.history.from')">
          <el-date-picker
            v-model="historyQuery.from"
            type="datetime"
            format="YYYY-MM-DD HH:mm:ss"
            value-format="YYYY-MM-DDTHH:mm:ss"
            class="ar-date"
          />
        </el-form-item>
        <el-form-item :label="t('alertRules.history.to')">
          <el-date-picker
            v-model="historyQuery.to"
            type="datetime"
            format="YYYY-MM-DD HH:mm:ss"
            value-format="YYYY-MM-DDTHH:mm:ss"
            class="ar-date"
          />
        </el-form-item>
        <el-form-item :label="t('alertRules.history.eventType')">
          <el-select
            v-model="historyQuery.eventType"
            clearable
            :placeholder="t('alertRules.history.allEvents')"
            class="ar-width"
          >
            <el-option v-for="item in EVENT_TYPES" :key="item" :value="item" :label="eventLabel(item)" />
          </el-select>
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :loading="historyLoading" @click="searchHistory">
            {{ t('alertRules.search') }}
          </el-button>
        </el-form-item>
      </el-form>
      <div v-if="historyError" class="ar-error" role="alert">{{ historyError }}</div>
      <el-table
        v-loading="historyLoading"
        :data="historyRows"
        stripe
        border
        max-height="420"
        :empty-text="t('alertRules.history.empty')"
      >
        <el-table-column :label="t('alertRules.history.occurredAt')" min-width="150">
          <template #default="{ row }">{{ formatDateTime(row.occurredAt) }}</template>
        </el-table-column>
        <el-table-column :label="t('alertRules.history.event')" width="90">
          <template #default="{ row }">
            <el-tag :type="row.eventType === 'FIRING' ? 'danger' : 'success'" size="small">
              {{ eventLabel(row.eventType) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column :label="t('alertRules.history.metric')" min-width="130">
          <template #default="{ row }">{{ metricLabel(row.metric ?? '') }}</template>
        </el-table-column>
        <el-table-column :label="t('alertRules.history.condition')" min-width="170">
          <template #default="{ row }">{{ conditionText(row) }}</template>
        </el-table-column>
        <el-table-column :label="t('alertRules.history.metricValue')" min-width="130">
          <template #default="{ row }">
            {{ metricValueText(row.metricValue, row.metric, row.currency) }}
          </template>
        </el-table-column>
        <el-table-column :label="t('alertRules.history.reason')" min-width="120">
          <template #default="{ row }">{{ reasonLabel(row.reason) }}</template>
        </el-table-column>
        <el-table-column :label="t('alertRules.history.window')" min-width="190">
          <template #default="{ row }">
            {{ formatDateTime(row.windowStart) }} ~ {{ formatDateTime(row.windowEnd) }}
          </template>
        </el-table-column>
      </el-table>
      <el-pagination
        class="ar-pagination"
        :current-page="historyQuery.page + 1"
        :page-size="historyQuery.size"
        :page-sizes="[10, 20, 50]"
        :total="historyTotal"
        layout="total, sizes, prev, pager, next"
        @current-change="onHistoryPageChange"
        @size-change="onHistorySizeChange"
      />
    </DetailDrawer>
  </PageSkeleton>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { Plus, Refresh } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import PageSkeleton from '@/components/PageSkeleton.vue'
import MetricStrip from '@/components/MetricStrip.vue'
import FilterBar from '@/components/FilterBar.vue'
import ConfirmAction from '@/components/ConfirmAction.vue'
import EmptyState from '@/components/EmptyState.vue'
import DetailDrawer from '@/components/DetailDrawer.vue'
import type { MetricStripItem } from '@/components/MetricStrip.vue'
import { useViewport } from '@/composables/useViewport'
import { usePermission } from '@/composables/usePermission'
import { getErrorMessage } from '@/utils/error'
import {
  createAlertRule,
  deleteAlertRule,
  disableAlertRule,
  enableAlertRule,
  getAlertRuleHistory,
  getAlertRuleMetrics,
  listAlertRules,
  updateAlertRule,
  type AlertRuleHistoryQuery,
  type AlertRuleHistoryView,
  type AlertRuleListQuery,
  type AlertRuleMetricInfo,
  type AlertRuleView
} from '@/api/alertRules'
import {
  CURRENCIES,
  EVENT_TYPES,
  METRIC_KEYS,
  OPERATORS,
  SCOPE_TYPES,
  SEVERITIES,
  emptyRuleForm,
  formatDateTime,
  formatThreshold,
  formToPayload,
  historyRange,
  isCostMetric,
  ruleToForm,
  validateRuleForm,
  type RuleFormModel
} from './alertRules'

const { t, te } = useI18n()
const { hasPermission } = usePermission()
const canWrite = computed(() => hasPermission('monitoring:alertrules:write'))
const { isNarrow } = useViewport()
const formDrawerSize = computed(() => (isNarrow.value ? '100%' : '620px'))

const loading = ref(false)
const rows = ref<AlertRuleView[]>([])
const total = ref(0)
const errorMessage = ref('')
const metrics = ref<AlertRuleMetricInfo[]>([])

const metricItems = computed<MetricStripItem[]>(() => {
  const enabledCount = rows.value.filter((row) => row.enabled).length
  const firingCount = rows.value.filter((row) => row.state === 'FIRING').length
  const pendingCount = rows.value.filter((row) => row.state === 'PENDING').length
  const pageHint = t('alertRules.metricsBar.pageHint')
  return [
    { key: 'total', label: t('alertRules.metricsBar.total'), value: total.value },
    { key: 'enabled', label: t('alertRules.metricsBar.enabled'), value: enabledCount, hint: pageHint },
    {
      key: 'firing',
      label: t('alertRules.metricsBar.firing'),
      value: firingCount,
      hint: pageHint,
      tone: firingCount > 0 ? 'danger' : 'default'
    },
    {
      key: 'pending',
      label: t('alertRules.metricsBar.pending'),
      value: pendingCount,
      hint: pageHint,
      tone: pendingCount > 0 ? 'warning' : 'default'
    }
  ]
})

const query = reactive({
  page: 0,
  size: 20,
  keyword: '',
  enabled: '' as string,
  severity: '',
  metric: ''
})

let listSeq = 0

const translateOr = (key: string, fallback: string): string => (te(key) ? t(key) : fallback)

const metricLabel = (key: string, fallback?: string): string =>
  translateOr(`alertRules.metrics.${key}`, fallback || key)
const operatorLabel = (key: string): string => translateOr(`alertRules.operators.${key}`, key)
const severityLabel = (key: string): string => translateOr(`alertRules.severities.${key}`, key)
const scopeLabel = (key: string): string => translateOr(`alertRules.scopes.${key}`, key)
const stateLabel = (state?: string | null): string =>
  state ? translateOr(`alertRules.states.${state}`, state) : t('alertRules.states.NONE')
const eventLabel = (key: string): string => translateOr(`alertRules.events.${key}`, key)
const reasonLabel = (reason?: string | null): string =>
  reason ? translateOr(`alertRules.reasons.${reason}`, reason) : t('alertRules.noValue')

const severityTagType = (severity?: string | null): 'info' | 'warning' | 'danger' => {
  if (severity === 'CRITICAL') return 'danger'
  if (severity === 'WARNING') return 'warning'
  return 'info'
}

const stateTagType = (
  state?: string | null
): 'success' | 'warning' | 'danger' | 'info' => {
  if (state === 'OK') return 'success'
  if (state === 'PENDING') return 'warning'
  if (state === 'FIRING') return 'danger'
  return 'info'
}

const metricUnitSuffix = (metric?: string | null, currency?: string | null): string => {
  switch (metric) {
    case 'ERROR_RATE':
      return '%'
    case 'LATENCY_AVG_MS':
      return 'ms'
    case 'TOKEN_TOTAL':
      return t('alertRules.units.tokens')
    case 'COST_AMOUNT':
      return currency || ''
    default:
      return ''
  }
}

const formatMetricWithUnit = (
  value: unknown,
  metric?: string | null,
  currency?: string | null
): string => {
  const numberText = formatThreshold(value)
  if (numberText === '—') return numberText
  const unit = metricUnitSuffix(metric, currency)
  if (!unit) return numberText
  return unit === '%' ? `${numberText}%` : `${numberText} ${unit}`
}

interface ConditionLike {
  metric?: string | null
  operator?: string | null
  threshold?: number | string | null
  currency?: string | null
}

const conditionText = (row: ConditionLike): string => {
  const metric = row.metric ?? ''
  const operator = row.operator ? operatorLabel(row.operator) : t('alertRules.noValue')
  const threshold = formatMetricWithUnit(row.threshold, metric, row.currency)
  return `${metricLabel(metric)} ${operator} ${threshold}`
}

const metricValueText = (
  value: unknown,
  metric?: string | null,
  currency?: string | null
): string => formatMetricWithUnit(value, metric, currency)

const scopeText = (row: { scopeType?: string | null; scopeValue?: string | null }): string => {
  if (!row.scopeType) return t('alertRules.noValue')
  const type = scopeLabel(row.scopeType)
  return row.scopeType === 'GLOBAL' ? type : `${type}: ${row.scopeValue ?? ''}`
}

const metricOptionsForForm = computed<Array<{ key: string; name?: string }>>(() =>
  metrics.value.length > 0
    ? metrics.value.map((item) => ({ key: item.key, name: item.name }))
    : METRIC_KEYS.map((key) => ({ key }))
)

const loadMetrics = async (): Promise<void> => {
  try {
    metrics.value = await getAlertRuleMetrics()
  } catch {
    // 目录失败不阻塞列表与表单：回退到本地白名单指标
    metrics.value = []
  }
}

const buildListQuery = (): AlertRuleListQuery => {
  const params: AlertRuleListQuery = { page: query.page, size: query.size }
  const keyword = query.keyword.trim()
  if (keyword) params.keyword = keyword
  if (query.enabled === 'true' || query.enabled === 'false') {
    params.enabled = query.enabled === 'true'
  }
  if (query.severity) params.severity = query.severity
  if (query.metric) params.metric = query.metric
  return params
}

const loadRules = async (): Promise<void> => {
  const seq = ++listSeq
  loading.value = true
  errorMessage.value = ''
  try {
    const page = await listAlertRules(buildListQuery())
    if (seq !== listSeq) return
    rows.value = page?.content ?? []
    total.value = page?.totalElements ?? 0
  } catch (error) {
    if (seq !== listSeq) return
    rows.value = []
    total.value = 0
    const message = getErrorMessage(error) ?? t('alertRules.loadFailedFallback')
    errorMessage.value = t('alertRules.loadFailed', { message })
  } finally {
    if (seq === listSeq) loading.value = false
  }
}

const reload = async (): Promise<void> => {
  await loadMetrics()
  await loadRules()
}

const search = (): void => {
  query.page = 0
  void loadRules()
}

const resetFilters = (): void => {
  query.page = 0
  query.keyword = ''
  query.enabled = ''
  query.severity = ''
  query.metric = ''
  void loadRules()
}

const onPageChange = (page: number): void => {
  query.page = Math.max(0, page - 1)
  void loadRules()
}

const onSizeChange = (size: number): void => {
  query.size = size
  query.page = 0
  void loadRules()
}

const togglingId = ref<number | null>(null)

const toggleRule = async (row: AlertRuleView, next: boolean): Promise<void> => {
  if (!canWrite.value || togglingId.value !== null) return
  togglingId.value = row.id
  try {
    if (next) await enableAlertRule(row.id)
    else await disableAlertRule(row.id)
    ElMessage.success(
      t(next ? 'alertRules.toggle.enableSuccess' : 'alertRules.toggle.disableSuccess')
    )
  } catch (error) {
    const message = getErrorMessage(error) ?? t('alertRules.toggle.failedFallback')
    ElMessage.error(t('alertRules.toggle.failed', { message }))
  } finally {
    togglingId.value = null
    await loadRules()
  }
}

const onToggle = (row: AlertRuleView, value: string | number | boolean): void => {
  void toggleRule(row, Boolean(value))
}

const deletingId = ref<number | null>(null)

const removeRule = async (row: AlertRuleView): Promise<void> => {
  if (!canWrite.value || deletingId.value !== null) return
  deletingId.value = row.id
  try {
    await deleteAlertRule(row.id)
    ElMessage.success(t('alertRules.delete.success'))
    if (rows.value.length === 1 && query.page > 0) query.page -= 1
    await loadRules()
  } catch (error) {
    const message = getErrorMessage(error) ?? t('alertRules.delete.failedFallback')
    ElMessage.error(t('alertRules.delete.failed', { message }))
  } finally {
    deletingId.value = null
  }
}

const formVisible = ref(false)
const editingId = ref<number | null>(null)
const form = reactive<RuleFormModel>(emptyRuleForm())
const saving = ref(false)
const formError = ref('')

const formTitle = computed(() =>
  editingId.value === null
    ? t('alertRules.form.createTitle')
    : t('alertRules.form.editTitle')
)

const resetForm = (): void => {
  Object.assign(form, emptyRuleForm())
  formError.value = ''
  editingId.value = null
}

const openCreate = (): void => {
  resetForm()
  formVisible.value = true
}

const openEdit = (row: AlertRuleView): void => {
  Object.assign(form, ruleToForm(row))
  formError.value = ''
  editingId.value = row.id
  formVisible.value = true
}

const onFormClosed = (): void => {
  resetForm()
}

const onFormMetricChange = (): void => {
  if (!isCostMetric(form.metric)) form.currency = ''
}

const onFormScopeChange = (): void => {
  if (form.scopeType === 'GLOBAL') form.scopeValue = ''
}

const submitForm = async (): Promise<void> => {
  if (saving.value) return
  formError.value = ''
  const invalid = validateRuleForm(form)
  if (invalid) {
    formError.value = t(invalid)
    return
  }
  saving.value = true
  try {
    const payload = formToPayload(form)
    if (editingId.value === null) await createAlertRule(payload)
    else await updateAlertRule(editingId.value, payload)
    ElMessage.success(t('alertRules.form.saveSuccess'))
    formVisible.value = false
    await loadRules()
  } catch (error) {
    const message = getErrorMessage(error) ?? t('alertRules.form.saveFailedFallback')
    formError.value = t('alertRules.form.saveFailed', { message })
  } finally {
    saving.value = false
  }
}

const historyVisible = ref(false)
const historyRule = ref<AlertRuleView | null>(null)
const historyLoading = ref(false)
const historyRows = ref<AlertRuleHistoryView[]>([])
const historyTotal = ref(0)
const historyError = ref('')
const historyQuery = reactive({
  from: '',
  to: '',
  eventType: '',
  page: 0,
  size: 20
})

let historySeq = 0

const historyTitle = computed(() =>
  historyRule.value
    ? `${historyRule.value.name} · ${t('alertRules.history.title')}`
    : t('alertRules.history.title')
)

const buildHistoryQuery = (): AlertRuleHistoryQuery => {
  const params: AlertRuleHistoryQuery = {
    page: historyQuery.page,
    size: historyQuery.size
  }
  if (historyQuery.from) params.from = historyQuery.from
  if (historyQuery.to) params.to = historyQuery.to
  if (historyQuery.eventType) params.eventType = historyQuery.eventType
  return params
}

const loadHistory = async (): Promise<void> => {
  const rule = historyRule.value
  if (!rule) return
  const seq = ++historySeq
  historyLoading.value = true
  historyError.value = ''
  try {
    const page = await getAlertRuleHistory(buildHistoryQuery(), rule.id)
    if (seq !== historySeq) return
    historyRows.value = page?.content ?? []
    historyTotal.value = page?.totalElements ?? 0
  } catch (error) {
    if (seq !== historySeq) return
    historyRows.value = []
    historyTotal.value = 0
    const message = getErrorMessage(error) ?? t('alertRules.history.loadFailedFallback')
    historyError.value = t('alertRules.history.loadFailed', { message })
  } finally {
    if (seq === historySeq) historyLoading.value = false
  }
}

const openHistory = (row: AlertRuleView): void => {
  historyRule.value = row
  const range = historyRange(7, new Date())
  historyQuery.from = range.from
  historyQuery.to = range.to
  historyQuery.eventType = ''
  historyQuery.page = 0
  historyRows.value = []
  historyTotal.value = 0
  historyError.value = ''
  historyVisible.value = true
  void loadHistory()
}

const searchHistory = (): void => {
  historyQuery.page = 0
  void loadHistory()
}

const onHistoryPageChange = (page: number): void => {
  historyQuery.page = Math.max(0, page - 1)
  void loadHistory()
}

const onHistorySizeChange = (size: number): void => {
  historyQuery.size = size
  historyQuery.page = 0
  void loadHistory()
}

const onHistoryClosed = (): void => {
  historySeq += 1
  historyRule.value = null
  historyRows.value = []
  historyTotal.value = 0
  historyError.value = ''
  historyLoading.value = false
}

watch(historyVisible, (visible) => {
  if (!visible) onHistoryClosed()
})

onMounted(() => {
  void loadMetrics()
  void loadRules()
})
</script>

<style scoped>
.ar-form {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--ja-space-2);
}

.ar-width {
  width: 140px;
}

.ar-width-lg {
  width: 220px;
}

.ar-date {
  width: 190px;
}

.ar-number {
  width: 160px;
}

.ar-full {
  width: 100%;
}

.ar-hint {
  flex-basis: 100%;
  margin-top: 2px;
  font-size: 12px;
  color: var(--ja-ink-3, #6b7280);
}

.ar-error {
  margin: var(--ja-space-3) 0;
  padding: var(--ja-space-3);
  border: 1px solid var(--ja-danger, #f56c6c);
  border-radius: var(--ja-radius-md, 6px);
  color: var(--ja-danger, #f56c6c);
  background: var(--ja-paper);
}

.ar-name {
  font-weight: 600;
  color: var(--ja-ink);
}

.ar-desc {
  margin-top: 2px;
  font-size: 12px;
  color: var(--ja-ink-3, #6b7280);
}

.ar-pagination {
  margin-top: var(--ja-space-3);
  justify-content: flex-end;
}
</style>
