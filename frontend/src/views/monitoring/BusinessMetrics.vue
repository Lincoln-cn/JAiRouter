<template>
  <PageSkeleton :title="t('businessMetrics.pageTitle')">
    <template #actions>
      <el-button :icon="Refresh" :loading="summaryLoading || timeseriesLoading || breakdownLoading" @click="applyQuery">
        {{ t('businessMetrics.refresh') }}
      </el-button>
    </template>

    <template #toolbar>
      <FilterBar :collapsible="false">
        <el-form :inline="true" class="bm-form" @submit.prevent="applyQuery">
          <el-form-item :label="t('businessMetrics.rangeLabel')">
            <el-radio-group v-model="preset" size="small" @change="onPresetChange">
              <el-radio-button v-for="item in RANGE_PRESETS" :key="item" :value="item">
                {{ t(`businessMetrics.range.${item}`) }}
              </el-radio-button>
              <el-radio-button value="custom">{{ t('businessMetrics.range.custom') }}</el-radio-button>
            </el-radio-group>
          </el-form-item>

          <el-form-item v-if="preset === 'custom'">
            <div class="bm-custom-range">
              <el-date-picker
                v-model="customFrom"
                type="datetime"
                format="YYYY-MM-DD HH:mm:ss"
                value-format="YYYY-MM-DDTHH:mm:ss"
                :placeholder="t('businessMetrics.range.custom')"
                class="bm-date"
              />
              <span class="bm-range-sep">~</span>
              <el-date-picker
                v-model="customTo"
                type="datetime"
                format="YYYY-MM-DD HH:mm:ss"
                value-format="YYYY-MM-DDTHH:mm:ss"
                :placeholder="t('businessMetrics.range.custom')"
                class="bm-date"
              />
            </div>
          </el-form-item>

          <el-form-item :label="t('businessMetrics.metricsLabel')">
            <el-select
              v-model="selectedMetrics"
              multiple
              collapse-tags
              collapse-tags-tooltip
              filterable
              :placeholder="t('businessMetrics.metricsLabel')"
              class="bm-width-lg"
            >
              <el-option
                v-for="item in metricOptions"
                :key="item.key"
                :label="metricLabel(item.key, item.name)"
                :value="item.key"
              />
            </el-select>
          </el-form-item>

          <el-form-item v-for="dim in DIMENSION_KEYS" :key="dim" :label="t(`businessMetrics.dimensions.${dim}`)">
            <el-input
              v-model="filters[dim]"
              clearable
              :placeholder="t(`businessMetrics.dimensions.${dim}`)"
              class="bm-width"
              @keyup.enter="applyQuery"
            />
          </el-form-item>

          <el-form-item :label="t('businessMetrics.bucket.label')">
            <el-select v-model="bucket" class="bm-width-sm">
              <el-option
                v-for="item in BUCKET_OPTIONS"
                :key="item"
                :value="item"
                :label="t(`businessMetrics.bucket.${item}`)"
              />
            </el-select>
          </el-form-item>

          <el-form-item :label="t('businessMetrics.compare.label')">
            <el-select v-model="compare" class="bm-width">
              <el-option
                v-for="item in COMPARE_OPTIONS"
                :key="item || 'none'"
                :value="item"
                :label="compareLabel(item)"
              />
            </el-select>
          </el-form-item>

          <el-form-item :label="t('businessMetrics.currency')">
            <el-select v-model="currency" class="bm-width-sm" @change="applyQuery">
              <el-option v-for="item in CURRENCY_OPTIONS" :key="item" :value="item" :label="item" />
            </el-select>
          </el-form-item>

          <el-form-item>
            <el-button type="primary" :loading="summaryLoading || timeseriesLoading" @click="applyQuery">
              {{ t('businessMetrics.apply') }}
            </el-button>
            <el-button @click="resetFilters">{{ t('businessMetrics.reset') }}</el-button>
          </el-form-item>
        </el-form>
      </FilterBar>
    </template>

    <div v-if="failureMessage" class="bm-error" role="alert">
      {{ t('businessMetrics.loadFailed', { message: failureMessage }) }}
    </div>

    <div class="bm-hints">
      <p v-for="(hint, index) in hints" :key="index" class="bm-hint">{{ hint }}</p>
    </div>

    <section class="bm-section">
      <h3 class="bm-section__title">{{ t('businessMetrics.summary.title') }}</h3>
      <MetricStrip :items="summaryItems" :loading="summaryLoading" :columns="4" />
    </section>

    <section class="bm-section">
      <h3 class="bm-section__title">{{ t('businessMetrics.unitCost.title') }}</h3>
      <MetricStrip :items="unitCostItems" :loading="summaryLoading" :columns="2" />
    </section>

    <ChartCard
      :title="t('businessMetrics.chart.title')"
      :loading="timeseriesLoading"
      :empty="!hasChartData"
      :empty-title="t('businessMetrics.chart.empty')"
      :empty-description="t('businessMetrics.chart.emptyHint')"
      :height="360"
    >
      <div ref="trendChartRef" class="bm-chart" />
    </ChartCard>

    <section class="bm-card">
      <div class="bm-card__head">
        <h3 class="bm-section__title">{{ t('businessMetrics.breakdown.title') }}</h3>
        <div class="bm-card__controls">
          <el-select
            v-model="breakdownGroupBy"
            class="bm-width"
            :aria-label="t('businessMetrics.breakdown.groupBy')"
            @change="onBreakdownControlChange"
          >
            <el-option
              v-for="dim in DIMENSION_KEYS"
              :key="dim"
              :value="dim"
              :label="t(`businessMetrics.dimensions.${dim}`)"
            />
          </el-select>
          <el-select
            v-model="breakdownSortBy"
            class="bm-width"
            :aria-label="t('businessMetrics.breakdown.sortBy')"
            @change="onBreakdownControlChange"
          >
            <el-option value="value" :label="t('businessMetrics.breakdown.sortValue')" />
            <el-option value="name" :label="t('businessMetrics.breakdown.sortName')" />
            <el-option
              v-for="key in selectedMetrics"
              :key="key"
              :value="key"
              :label="metricLabel(key)"
            />
          </el-select>
          <el-select
            v-model="breakdownSortOrder"
            class="bm-width-sm"
            :aria-label="t('businessMetrics.breakdown.sortOrder')"
            @change="onBreakdownControlChange"
          >
            <el-option value="desc" :label="t('businessMetrics.breakdown.desc')" />
            <el-option value="asc" :label="t('businessMetrics.breakdown.asc')" />
          </el-select>
        </div>
      </div>

      <el-table
        v-loading="breakdownLoading"
        :data="breakdownRows"
        :empty-text="t('businessMetrics.breakdown.empty')"
        border
        stripe
      >
        <el-table-column min-width="140" show-overflow-tooltip :label="t('businessMetrics.breakdown.dimension')">
          <template #default="{ row }">{{ row.label || row.key }}</template>
        </el-table-column>
        <el-table-column
          v-for="key in selectedMetrics"
          :key="key"
          min-width="140"
          :label="metricLabel(key)"
        >
          <template #default="{ row }">{{ row.cells[key] }}</template>
        </el-table-column>
      </el-table>

      <el-pagination
        v-if="(breakdown?.totalElements ?? 0) > 0"
        class="bm-pagination"
        layout="total, sizes, prev, pager, next"
        :total="breakdown?.totalElements ?? 0"
        :page-sizes="[10, 20, 50]"
        :page-size="breakdownSize"
        :current-page="breakdownPage + 1"
        @size-change="onSizeChange"
        @current-change="onPageChange"
      />
    </section>
  </PageSkeleton>
</template>

<script setup lang="ts">
/**
 * 业务指标分析页（v3.13 B3，#2161）。
 *
 * 数据来自 B1/B2 已合并的后端契约（/api/monitoring/business-metrics/*）：
 * - 指标目录（11 个指标）决定可选指标与单位；
 * - 汇总恒带单位成本两指标（cost_per_request / cost_per_1k_tokens），保证单位成本区可独立展示；
 * - 折线趋势按单位分组多 y 轴，空桶保持 null 不补零；有对比时每指标追加虚线基线序列；
 * - 维度分布走 el-table 分页（请求 page 为 0 基，组件展示 1 基）。
 *
 * 页面不提供分位延迟、QPS、缓存命中率等后端未实现的能力（设计 §7 缺口）。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { Refresh } from '@element-plus/icons-vue'
import * as echarts from 'echarts'
import type { EChartsOption } from 'echarts'
import PageSkeleton from '@/components/PageSkeleton.vue'
import MetricStrip from '@/components/MetricStrip.vue'
import type { MetricStripItem } from '@/components/MetricStrip.vue'
import ChartCard from '@/components/ChartCard.vue'
import FilterBar from '@/components/FilterBar.vue'
import { useChartSkin } from '@/composables/useChartSkin'
import { getErrorMessage } from '@/utils/error'
import type { ResponseMeta } from '@/types'
import {
  getBusinessMetricsBreakdown,
  getBusinessMetricsCatalog,
  getBusinessMetricsSummary,
  getBusinessMetricsTimeseries,
  type BusinessMetricCompared,
  type BusinessMetricInfo,
  type BusinessMetricValue,
  type BusinessMetricsBreakdown,
  type BusinessMetricsRange,
  type BusinessMetricsSummary,
  type BusinessMetricsTimeseries,
  type BusinessMetricsTimeseriesPoint
} from '@/api/businessMetrics'
import {
  BUCKET_OPTIONS,
  COMPARE_OPTIONS,
  CURRENCY_OPTIONS,
  DIMENSION_KEYS,
  METRIC_KEYS,
  RANGE_PRESETS,
  UNIT_COST_METRICS,
  buildFilterParams,
  formatBucketLabel,
  formatChangePct,
  formatMetricValue,
  presetRange,
  toFiniteNumber,
  unitLabelKey,
  type BucketOption,
  type CompareOption,
  type DimensionKey,
  type RangePreset,
  type SortOrder
} from './businessMetrics'

type ChartSeries = Extract<NonNullable<EChartsOption['series']>, unknown[]>[number]

const DEFAULT_METRICS = ['request_count', 'success_rate', 'latency_avg_ms', 'cost_amount']
const DEFAULT_GROUP_BY: DimensionKey = 'model'

const UNIT_FALLBACK: Record<string, string> = {
  request_count: 'requests',
  success_rate: 'percent',
  error_rate: 'percent',
  error_count: 'requests',
  latency_avg_ms: 'ms',
  prompt_tokens: 'tokens',
  completion_tokens: 'tokens',
  total_tokens: 'tokens',
  cost_amount: 'currency',
  cost_per_request: 'currency/request',
  cost_per_1k_tokens: 'currency/1k_tokens'
}

const { t, te } = useI18n()
const { skin } = useChartSkin()

const catalog = ref<BusinessMetricInfo[]>([])
const catalogError = ref<string | null>(null)
const summary = ref<BusinessMetricsSummary | null>(null)
const summaryMeta = ref<ResponseMeta>({})
const timeseries = ref<BusinessMetricsTimeseries | null>(null)
const timeseriesMeta = ref<ResponseMeta>({})
const breakdown = ref<BusinessMetricsBreakdown | null>(null)

const preset = ref<RangePreset>('24h')
const customFrom = ref('')
const customTo = ref('')
const compare = ref<CompareOption>('')
const bucket = ref<BucketOption>('auto')
const currency = ref('USD')
const selectedMetrics = ref<string[]>([...DEFAULT_METRICS])
const filters = reactive<Record<DimensionKey, string>>({
  serviceType: '',
  model: '',
  provider: '',
  apiKeyId: '',
  userId: ''
})

const breakdownGroupBy = ref<DimensionKey>(DEFAULT_GROUP_BY)
const breakdownSortBy = ref('value')
const breakdownSortOrder = ref<SortOrder>('desc')
const breakdownPage = ref(0)
const breakdownSize = ref(20)

const summaryLoading = ref(false)
const timeseriesLoading = ref(false)
const breakdownLoading = ref(false)
const errorMessage = ref<string | null>(null)
const breakdownError = ref<string | null>(null)

const trendChartRef = ref<HTMLDivElement | null>(null)
let chart: echarts.ECharts | null = null

let summarySeq = 0
let timeseriesSeq = 0
let breakdownSeq = 0

const catalogMap = computed(() => new Map(catalog.value.map((item) => [item.key, item])))
const failureMessage = computed(() => errorMessage.value ?? breakdownError.value ?? catalogError.value ?? '')

const metricLabel = (key: string, fallback?: string | null): string => {
  const i18nKey = `businessMetrics.metrics.${key}`
  if (te(i18nKey)) return t(i18nKey)
  return fallback || key
}

const metricOptions = computed<BusinessMetricInfo[]>(() => {
  if (catalog.value.length > 0) return catalog.value
  return METRIC_KEYS.map((key) => ({
    key,
    name: metricLabel(key),
    unit: UNIT_FALLBACK[key] ?? '',
    source: '',
    retentionDays: 0,
    dimensions: [...DIMENSION_KEYS],
    requiresCurrency: false,
    derived: false,
    expression: '',
    note: ''
  }))
})

const unitOf = (key: string): string => catalogMap.value.get(key)?.unit || UNIT_FALLBACK[key] || ''

const displayCurrency = computed(() => summary.value?.currency || timeseries.value?.currency || currency.value)

const unitSuffix = (unit: string): string => {
  const key = unitLabelKey(unit)
  if (!key) return unit
  return t(`businessMetrics.${key}`, { currency: displayCurrency.value })
}

const compareLabel = (value: CompareOption): string => t(`businessMetrics.compare.${value === '' ? 'none' : value}`)

const displayTime = (value: string): string => value.replace('T', ' ')

const metricHint = (
  value: BusinessMetricValue | undefined,
  compared: BusinessMetricCompared | undefined,
  unit: string
): string | undefined => {
  if (!value && !compared) return undefined
  const parts: string[] = []
  if (value) parts.push(t('businessMetrics.summary.hint', { count: value.sampleCount }))
  if (compared) {
    const baseUnit = compared.baseline?.unit || unit
    const baselineText = formatMetricValue(compared.baseline?.value, baseUnit, unitSuffix(baseUnit))
    parts.push(`${t('businessMetrics.summary.baseline', { value: baselineText })} (${formatChangePct(compared.changePct)})`)
  }
  return parts.length > 0 ? parts.join(' · ') : undefined
}

const summaryItems = computed<MetricStripItem[]>(() => {
  const data = summary.value
  return selectedMetrics.value.map((key) => {
    const value = data?.metrics?.[key]
    const unit = value?.unit || unitOf(key)
    const compared = data?.comparison?.metrics?.[key]
    return {
      key,
      label: metricLabel(key),
      value: value ? formatMetricValue(value.value, unit, unitSuffix(unit)) : '—',
      hint: metricHint(value, compared, unit)
    }
  })
})

const unitCostItems = computed<MetricStripItem[]>(() => {
  const data = summary.value
  return UNIT_COST_METRICS.map((key) => {
    const value = data?.metrics?.[key]
    const unit = value?.unit || unitOf(key)
    const compared = data?.comparison?.metrics?.[key]
    return {
      key,
      label: metricLabel(key),
      value: value ? formatMetricValue(value.value, unit, unitSuffix(unit)) : '—',
      hint: metricHint(value, compared, unit)
    }
  })
})

const rangeInfo = computed<BusinessMetricsRange | null>(() => summary.value?.range ?? timeseries.value?.range ?? null)

const serverTimezone = computed(
  () =>
    summaryMeta.value.serverTimezone ||
    summaryMeta.value.timezone ||
    timeseriesMeta.value.serverTimezone ||
    timeseriesMeta.value.timezone ||
    ''
)

const hints = computed<string[]>(() => {
  const out: string[] = []
  if (serverTimezone.value) {
    out.push(t('businessMetrics.hints.serverTimezone', { tz: serverTimezone.value }))
  }
  const range = rangeInfo.value
  if (range?.clamped) {
    out.push(
      t('businessMetrics.hints.clamped', {
        from: displayTime(range.from),
        to: displayTime(range.to),
        effectiveFrom: displayTime(range.effectiveFrom),
        effectiveTo: displayTime(range.effectiveTo)
      })
    )
  }
  if (summary.value?.baselineClamped || timeseries.value?.baselineClamped) {
    out.push(t('businessMetrics.hints.baselineClamped'))
  }
  if (summary.value?.baselineUnavailable || timeseries.value?.baselineUnavailable) {
    out.push(t('businessMetrics.hints.baselineUnavailable'))
  }
  out.push(t('businessMetrics.hints.dataNote'))
  out.push(t('businessMetrics.hints.gapNote'))
  return out
})

const breakdownRows = computed(() =>
  (breakdown.value?.rows ?? []).map((row) => {
    const cells: Record<string, string> = {}
    for (const key of selectedMetrics.value) {
      const value = row.values?.[key]
      const unit = value?.unit || unitOf(key)
      cells[key] = value ? formatMetricValue(value.value, unit, unitSuffix(unit)) : '—'
    }
    return { key: row.key, label: row.label, cells }
  })
)

const resolveRange = (): { from: string; to: string } | null => {
  if (preset.value === 'custom') {
    if (!customFrom.value || !customTo.value) {
      errorMessage.value = t('businessMetrics.invalidRange')
      return null
    }
    if (customFrom.value >= customTo.value) {
      errorMessage.value = t('businessMetrics.invalidRange')
      return null
    }
    return { from: customFrom.value, to: customTo.value }
  }
  return presetRange(preset.value, new Date())
}

const reportError = (error: unknown): string => getErrorMessage(error) ?? t('businessMetrics.loadFailedFallback')

const loadCatalog = async (): Promise<void> => {
  catalogError.value = null
  try {
    catalog.value = await getBusinessMetricsCatalog()
  } catch (error) {
    catalogError.value = reportError(error)
  }
}

const fetchSummaryAndTimeseries = async (): Promise<void> => {
  if (selectedMetrics.value.length === 0) {
    errorMessage.value = t('businessMetrics.metricsEmpty')
    return
  }
  const range = resolveRange()
  if (!range) return

  errorMessage.value = null
  const requested = Array.from(new Set([...selectedMetrics.value, ...UNIT_COST_METRICS]))
  const base = {
    metrics: requested,
    from: range.from,
    to: range.to,
    filters: buildFilterParams(filters),
    currency: currency.value
  }
  const compareValue = compare.value || undefined
  const bucketValue = bucket.value

  const summaryRequest = ++summarySeq
  const timeseriesRequest = ++timeseriesSeq
  summaryLoading.value = true
  timeseriesLoading.value = true

  const summaryPromise = getBusinessMetricsSummary({ ...base, compare: compareValue })
    .then((result) => {
      if (summaryRequest !== summarySeq) return
      summary.value = result.data
      summaryMeta.value = result.meta
    })
    .catch((error: unknown) => {
      if (summaryRequest !== summarySeq) return
      errorMessage.value = reportError(error)
    })
    .finally(() => {
      if (summaryRequest === summarySeq) summaryLoading.value = false
    })

  const timeseriesPromise = getBusinessMetricsTimeseries({ ...base, compare: compareValue, bucket: bucketValue })
    .then((result) => {
      if (timeseriesRequest !== timeseriesSeq) return
      timeseries.value = result.data
      timeseriesMeta.value = result.meta
    })
    .catch((error: unknown) => {
      if (timeseriesRequest !== timeseriesSeq) return
      errorMessage.value = errorMessage.value ?? reportError(error)
    })
    .finally(() => {
      if (timeseriesRequest === timeseriesSeq) timeseriesLoading.value = false
    })

  await Promise.all([summaryPromise, timeseriesPromise])
}

const effectiveSortBy = (): string => {
  const value = breakdownSortBy.value
  if (value === 'name' || value === 'value') return value
  return selectedMetrics.value.includes(value) ? value : 'value'
}

const fetchBreakdown = async (): Promise<void> => {
  if (selectedMetrics.value.length === 0) return
  const range = resolveRange()
  if (!range) return

  breakdownError.value = null
  const request = ++breakdownSeq
  breakdownLoading.value = true
  try {
    const result = await getBusinessMetricsBreakdown({
      metrics: selectedMetrics.value,
      from: range.from,
      to: range.to,
      filters: buildFilterParams(filters),
      currency: currency.value,
      groupBy: breakdownGroupBy.value,
      sortBy: effectiveSortBy(),
      sortOrder: breakdownSortOrder.value,
      page: breakdownPage.value,
      size: breakdownSize.value
    })
    if (request !== breakdownSeq) return
    breakdown.value = result.data
  } catch (error) {
    if (request !== breakdownSeq) return
    breakdownError.value = reportError(error)
  } finally {
    if (request === breakdownSeq) breakdownLoading.value = false
  }
}

const applyQuery = async (): Promise<void> => {
  if (selectedMetrics.value.length === 0) {
    errorMessage.value = t('businessMetrics.metricsEmpty')
    return
  }
  if (breakdownSortBy.value !== 'name' && breakdownSortBy.value !== 'value' && !selectedMetrics.value.includes(breakdownSortBy.value)) {
    breakdownSortBy.value = 'value'
  }
  breakdownPage.value = 0
  await Promise.all([fetchSummaryAndTimeseries(), fetchBreakdown()])
}

const onPresetChange = (value: string | number | boolean | undefined): void => {
  preset.value = value as RangePreset
  if (preset.value === 'custom' && (!customFrom.value || !customTo.value)) return
  void applyQuery()
}

const onBreakdownControlChange = (): void => {
  breakdownPage.value = 0
  void fetchBreakdown()
}

const onPageChange = (page: number): void => {
  breakdownPage.value = Math.max(0, page - 1)
  void fetchBreakdown()
}

const onSizeChange = (size: number): void => {
  breakdownSize.value = size
  breakdownPage.value = 0
  void fetchBreakdown()
}

const resetFilters = (): void => {
  preset.value = '24h'
  customFrom.value = ''
  customTo.value = ''
  for (const dim of DIMENSION_KEYS) filters[dim] = ''
  selectedMetrics.value = [...DEFAULT_METRICS]
  compare.value = ''
  bucket.value = 'auto'
  currency.value = 'USD'
  breakdownGroupBy.value = DEFAULT_GROUP_BY
  breakdownSortBy.value = 'value'
  breakdownSortOrder.value = 'desc'
  breakdownPage.value = 0
  breakdownSize.value = 20
  void applyQuery()
}

const timeseriesPoints = (key: string): BusinessMetricsTimeseriesPoint[] =>
  timeseries.value?.series?.[key] ?? []

const hasChartData = computed(() =>
  selectedMetrics.value.some((key) => timeseriesPoints(key).some((point) => toFiniteNumber(point.value) !== null))
)

const chartOption = (): EChartsOption => {
  const data = timeseries.value
  const metrics = selectedMetrics.value
  const units: string[] = []
  const metricUnits = new Map<string, string>()
  for (const key of metrics) {
    const unit = unitOf(key)
    metricUnits.set(key, unit)
    if (!units.includes(unit)) units.push(unit)
  }

  const reference = metrics
    .map((key) => timeseriesPoints(key))
    .reduce<BusinessMetricsTimeseriesPoint[]>((longest, points) => (points.length > longest.length ? points : longest), [])
  const bucketStarts = reference.map((point) => point.bucketStart)

  const pointsOf = (key: string): BusinessMetricsTimeseriesPoint[] => {
    const points = timeseriesPoints(key)
    const byStart = new Map(points.map((point) => [point.bucketStart, point]))
    return bucketStarts.map(
      (start) => byStart.get(start) ?? { bucketStart: start, bucketEnd: '', value: null, sampleCount: 0 }
    )
  }

  const series: ChartSeries[] = []
  metrics.forEach((key, index) => {
    const unit = metricUnits.get(key) ?? ''
    const points = pointsOf(key)
    const color = skin.value.palette[index % skin.value.palette.length]
    const yAxisIndex = Math.max(0, units.indexOf(unit))
    const formatter = (value: unknown): string =>
      value === null || value === undefined || value === ''
        ? '—'
        : formatMetricValue(value, unit, unitSuffix(unit))

    series.push({
      type: 'line',
      name: metricLabel(key),
      yAxisIndex,
      data: points.map((point) => toFiniteNumber(point.value)),
      connectNulls: false,
      showSymbol: true,
      symbolSize: 4,
      lineStyle: { color, width: 2 },
      itemStyle: { color },
      tooltip: { valueFormatter: formatter }
    } as unknown as ChartSeries)

    if (data?.comparison) {
      const baselineData = points.map((point) => toFiniteNumber(point.baselineValue))
      if (baselineData.some((value) => value !== null)) {
        series.push({
          type: 'line',
          name: `${metricLabel(key)}${t('businessMetrics.chart.baselineSuffix')}`,
          yAxisIndex,
          data: baselineData,
          connectNulls: false,
          showSymbol: false,
          lineStyle: { color, width: 1.5, type: 'dashed', opacity: 0.7 },
          itemStyle: { color }
        } as unknown as ChartSeries)
      }
    }
  })

  const yAxis = units.map((unit, index) => ({
    ...skin.value.valueAxis,
    type: 'value' as const,
    name: unitSuffix(unit),
    nameTextStyle: { color: skin.value.textMuted, fontSize: 11 },
    position: index === 0 ? ('left' as const) : ('right' as const),
    offset: index > 1 ? 44 * (index - 1) : 0
  }))

  return {
    grid: { ...skin.value.grid, top: 44, bottom: 44 },
    tooltip: { ...skin.value.tooltip, trigger: 'axis' },
    legend: { ...skin.value.legend, type: 'scroll', bottom: 0, top: undefined },
    xAxis: {
      ...skin.value.categoryAxis,
      type: 'category',
      boundaryGap: false,
      data: bucketStarts.map(formatBucketLabel)
    },
    yAxis: yAxis.length > 0 ? yAxis : { ...skin.value.valueAxis, type: 'value' },
    series
  } as EChartsOption
}

const renderChart = (): void => {
  chart?.setOption(chartOption(), { notMerge: true })
}

const handleResize = (): void => {
  chart?.resize()
}

watch([customFrom, customTo], () => {
  if (preset.value !== 'custom') return
  if (!customFrom.value || !customTo.value) return
  void applyQuery()
})

watch(timeseries, renderChart)
watch(skin, renderChart)

onMounted(async () => {
  if (trendChartRef.value) chart = echarts.init(trendChartRef.value)
  window.addEventListener('resize', handleResize)
  void loadCatalog()
  await applyQuery()
  renderChart()
})

onBeforeUnmount(() => {
  window.removeEventListener('resize', handleResize)
  chart?.dispose()
  chart = null
})
</script>

<style scoped>
.bm-form {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  gap: 0 var(--ja-space-3);
}

.bm-custom-range {
  display: flex;
  align-items: center;
  gap: var(--ja-space-2);
}

.bm-date {
  width: 190px;
}

.bm-range-sep {
  color: var(--ja-ink-3);
}

.bm-width {
  width: 150px;
}

.bm-width-sm {
  width: 110px;
}

.bm-width-lg {
  width: 240px;
}

.bm-error {
  margin: var(--ja-space-3) 0;
  padding: var(--ja-space-3);
  border: 1px solid var(--ja-danger, #f56c6c);
  border-radius: var(--ja-radius-md, 6px);
  color: var(--ja-danger, #f56c6c);
  background: var(--ja-paper);
}

.bm-hints {
  display: flex;
  flex-direction: column;
  gap: 2px;
  margin: var(--ja-space-3) 0 var(--ja-space-4);
}

.bm-hint {
  margin: 0;
  font-size: 12px;
  color: var(--ja-ink-3, #6b7280);
}

.bm-section {
  display: flex;
  flex-direction: column;
  gap: var(--ja-space-2);
  margin-bottom: var(--ja-space-4);
}

.bm-section__title {
  margin: 0 0 var(--ja-space-2);
  font-size: 14px;
  font-weight: 600;
  color: var(--ja-ink);
}

.bm-chart {
  width: 100%;
  height: 100%;
}

.bm-card {
  margin-top: var(--ja-space-4);
  padding: var(--ja-space-4);
  background: var(--ja-paper);
  border: 1px solid var(--ja-border);
  border-radius: var(--ja-radius-lg);
}

.bm-card__head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--ja-space-2);
}

.bm-card__controls {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--ja-space-2);
}

.bm-pagination {
  margin-top: var(--ja-space-3);
  justify-content: flex-end;
}
</style>
