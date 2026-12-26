<template>
  <el-card shadow="hover" class="cost-budget-status-card" data-testid="cost-budget-status">
    <template #header>
      <div class="card-header-row">
        <div class="card-title-group">
          <span class="card-title">{{ t('quotaMonitoring.budgetStatus.title') }}</span>
          <span class="card-subtitle">{{ t('quotaMonitoring.budgetStatus.hint') }}</span>
        </div>
      </div>
    </template>

    <el-skeleton v-if="loading && statuses.length === 0" :rows="3" animated />
    <template v-else>
      <el-alert
        v-if="loadError"
        :title="t('quotaMonitoring.budgetStatus.loadFailedTitle')"
        :description="loadError"
        type="warning"
        :closable="false"
        show-icon
      />
      <EmptyState
        v-else-if="statuses.length === 0"
        icon="DataLine"
        :title="t('quotaMonitoring.budgetStatus.emptyTitle')"
        :description="t('quotaMonitoring.budgetStatus.emptyDescription')"
      />
      <div v-else class="budget-status-grid">
        <div
          v-for="item in statuses"
          :key="item.budgetId"
          class="budget-status-item"
          :class="[levelClass(item.level), { 'is-disabled': !item.enabled }]"
          :data-testid="`budget-status-item-${item.budgetId}`"
          :data-level="item.level"
        >
          <div class="budget-status-head">
            <div class="budget-scope">
              <el-tag
                size="small"
                :type="item.scopeType === 'GLOBAL' ? 'warning' : undefined"
                effect="plain"
              >
                {{ scopeLabel(item) }}
              </el-tag>
              <span class="budget-period">{{ periodLabel(item.period) }}</span>
              <el-tag v-if="!item.enabled" size="small" type="info">
                {{ t('quotaMonitoring.budgetStatus.disabledTag') }}
              </el-tag>
            </div>
            <div class="budget-level">
              <span class="budget-currency">{{ item.currency }}</span>
              <el-tag
                size="small"
                :type="levelTagType(item.level)"
                class="budget-level-tag"
                :data-level="item.level"
              >
                {{ item.level }} · {{ levelLabel(item.level) }}
              </el-tag>
            </div>
          </div>

          <div class="budget-amount-grid">
            <div class="budget-metric">
              <span class="budget-metric-label">{{ t('quotaMonitoring.budgetStatus.spentLabel') }}</span>
              <span class="budget-metric-value" data-testid="budget-spent">
                {{ item.currency }} {{ formatNumber(item.spentAmount, 8) }}
              </span>
            </div>
            <div class="budget-metric">
              <span class="budget-metric-label">{{ t('quotaMonitoring.budgetStatus.limitLabel') }}</span>
              <span class="budget-metric-value" data-testid="budget-limit">
                {{ item.currency }} {{ formatNumber(item.limitAmount, 8) }}
              </span>
            </div>
            <div class="budget-metric">
              <span class="budget-metric-label">{{ t('quotaMonitoring.budgetStatus.remainingLabel') }}</span>
              <span class="budget-metric-value" data-testid="budget-remaining">
                {{ item.currency }} {{ formatNumber(item.remainingAmount, 8) }}
              </span>
            </div>
            <div class="budget-metric">
              <span class="budget-metric-label">{{ t('quotaMonitoring.budgetStatus.utilizationLabel') }}</span>
              <span class="budget-metric-value" data-testid="budget-utilization">
                {{ formatPercent(item.utilizationRatio) }}
              </span>
            </div>
          </div>

          <el-progress
            class="budget-progress"
            :percentage="progressPercent(item.utilizationRatio)"
            :status="progressStatus(item.level)"
            :show-text="false"
            :stroke-width="10"
          />

          <div class="budget-meta">
            <div class="budget-window">
              <span class="budget-meta-label">{{ t('quotaMonitoring.budgetStatus.windowLabel') }}</span>
              <span class="budget-window-range">
                <TimeText :value="item.windowStart" mode="absolute" precision="minute" />
                ~
                <TimeText :value="item.windowEnd" mode="absolute" precision="minute" />
              </span>
            </div>
            <div class="budget-evaluated">
              <span class="budget-meta-label">{{ t('quotaMonitoring.budgetStatus.evaluatedAtLabel') }}</span>
              <TimeText :value="item.evaluatedAt" mode="absolute" precision="second" />
            </div>
          </div>
        </div>
      </div>
    </template>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import EmptyState from '@/components/EmptyState.vue'
import TimeText from '@/components/TimeText.vue'
import { formatNumber } from '@/utils/format'
import { compareDecimalStrings, shiftDecimalPointRight } from '@/utils/decimal'
import {
  getCostBudgetStatuses,
  type CostBudgetLevel,
  type CostBudgetPeriod,
  type CostBudgetStatus,
} from '@/api/quota'

const props = withDefaults(
  defineProps<{
    /** 是否在挂载时自行加载；父页统一刷新时可传 false 由父页驱动，避免重复请求 */
    autoLoad?: boolean
  }>(),
  { autoLoad: true }
)

const { t } = useI18n()

const statuses = ref<CostBudgetStatus[]>([])
const loading = ref(false)
const loadError = ref('')

const apiMessageOf = (error: unknown, fallback: string): string => {
  const candidate = error as { response?: { data?: { message?: string } }; message?: string }
  return candidate?.response?.data?.message || candidate?.message || fallback
}

const scopeLabel = (row: Pick<CostBudgetStatus, 'scopeType' | 'scopeId'>): string =>
  row.scopeType === 'GLOBAL'
    ? t('quotaMonitoring.budgetStatus.scopeGlobal')
    : `${t('quotaMonitoring.budgetStatus.scopeApiKey')} ${row.scopeId}`

const periodLabel = (period: CostBudgetPeriod): string =>
  period === 'DAILY'
    ? t('quotaMonitoring.budgetStatus.periodDaily')
    : t('quotaMonitoring.budgetStatus.periodMonthly')

const levelLabel = (level: CostBudgetLevel): string => {
  if (level === 'WARNING') return t('quotaMonitoring.budgetStatus.levelWarning')
  if (level === 'EXCEEDED') return t('quotaMonitoring.budgetStatus.levelExceeded')
  return t('quotaMonitoring.budgetStatus.levelOk')
}

const levelClass = (level: CostBudgetLevel): string => {
  if (level === 'WARNING') return 'level--warning'
  if (level === 'EXCEEDED') return 'level--exceeded'
  return 'level--ok'
}

const levelTagType = (level: CostBudgetLevel): 'success' | 'warning' | 'danger' => {
  if (level === 'WARNING') return 'warning'
  if (level === 'EXCEEDED') return 'danger'
  return 'success'
}

const progressStatus = (level: CostBudgetLevel): 'success' | 'warning' | 'exception' => {
  if (level === 'WARNING') return 'warning'
  if (level === 'EXCEEDED') return 'exception'
  return 'success'
}

/**
 * Element Plus 进度条只接受 0–100；超预算时以 100% 满格 + EXCEEDED 样式呈现。
 * 先把 ratio 字符串精确乘 100；只有小于 100 的部分才转 Number 做整数取整（不会丢金额有效位）。
 */
const progressPercent = (ratio: string): number => {
  const percentText = shiftDecimalPointRight(ratio, 2)
  if (!percentText) return 0
  if (compareDecimalStrings(percentText, '100') >= 0) return 100
  const percent = Number(percentText)
  if (!Number.isFinite(percent) || percent <= 0) return 0
  return Math.min(100, Math.round(percent))
}

/** 百分比按实际利用率展示（可超过 100%） */
const formatPercent = (ratio: string): string => {
  const percentText = shiftDecimalPointRight(ratio, 2)
  if (!percentText) return '—'
  return `${formatNumber(percentText, 2)}%`
}

const loadStatuses = async (): Promise<void> => {
  loading.value = true
  loadError.value = ''
  try {
    statuses.value = await getCostBudgetStatuses()
  } catch (error) {
    statuses.value = []
    loadError.value = apiMessageOf(error, t('quotaMonitoring.budgetStatus.loadFailed'))
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  if (props.autoLoad) void loadStatuses()
})

defineExpose({ refresh: loadStatuses })
</script>

<style scoped>
.cost-budget-status-card {
  margin-bottom: var(--ja-space-4, 16px);
}

.card-header-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.card-title-group {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 8px;
}

.card-title {
  font-weight: 600;
  font-size: 15px;
}

.card-subtitle {
  font-size: 12px;
  color: var(--ja-ink-3, var(--el-text-color-secondary));
}

.budget-status-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(320px, 1fr));
  gap: var(--ja-space-4, 16px);
}

.budget-status-item {
  display: flex;
  flex-direction: column;
  gap: var(--ja-space-3, 12px);
  padding: var(--ja-space-4, 16px);
  border: 1px solid var(--el-border-color-lighter);
  border-left: 4px solid var(--el-color-success);
  border-radius: var(--ja-radius-md, 8px);
  background: var(--el-bg-color);
  transition: border-color 0.2s, background-color 0.2s;
}

.budget-status-item.level--ok {
  border-left-color: var(--el-color-success);
}

.budget-status-item.level--warning {
  border-left-color: var(--el-color-warning);
  background: var(--el-color-warning-light-9, #fdf6ec);
}

.budget-status-item.level--exceeded {
  border-left-color: var(--el-color-danger);
  background: var(--el-color-danger-light-9, #fef0f0);
}

.budget-status-item.is-disabled {
  opacity: 0.72;
}

.budget-status-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}

.budget-scope,
.budget-level {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.budget-period,
.budget-currency {
  font-size: 12px;
  color: var(--ja-ink-2, var(--el-text-color-regular));
}

.budget-currency {
  font-weight: 600;
  letter-spacing: 0.02em;
}

.budget-amount-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px 16px;
}

.budget-metric {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.budget-metric-label {
  font-size: 12px;
  color: var(--ja-ink-3, var(--el-text-color-secondary));
}

.budget-metric-value {
  font-size: 14px;
  font-weight: 600;
  color: var(--ja-text-primary, var(--el-text-color-primary));
  font-variant-numeric: tabular-nums;
  word-break: break-all;
}

.budget-progress {
  margin: 0;
}

.budget-meta {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: var(--ja-ink-3, var(--el-text-color-secondary));
}

.budget-window,
.budget-evaluated {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  align-items: baseline;
}

.budget-meta-label {
  color: var(--ja-ink-3, var(--el-text-color-secondary));
}

@media (max-width: 767px) {
  .budget-amount-grid {
    grid-template-columns: 1fr;
  }
}
</style>
