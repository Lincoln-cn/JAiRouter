<template>
  <ListPageLayout>
    <template #header>
      <h2 class="page-title">{{ t('callHistory.tokenUsage.pageTitle') }}</h2>
      <p class="page-subtitle">{{ t('callHistory.tokenUsage.pageDescription') }}</p>
    </template>

    <!-- 工具栏顺序：时间范围 → 刷新（本页无维度筛选、无导出） -->
    <template #filters>
      <FilterBar>
        <el-form :inline="true" class="filter-form">
          <el-form-item :label="t('callHistory.common.timeRange')">
            <el-date-picker
              v-model="dateRange"
              type="datetimerange"
              :range-separator="t('callHistory.common.rangeSeparator')"
              :start-placeholder="t('callHistory.common.startTime')"
              :end-placeholder="t('callHistory.common.endTime')"
              value-format="YYYY-MM-DD HH:mm:ss"
              style="width: 400px"
              @change="handleDateChange"
            />
          </el-form-item>
          <el-form-item>
            <el-button type="primary" icon="Refresh" @click="loadData">{{ t('callHistory.common.refresh') }}</el-button>
            <el-button @click="handleReset">{{ t('callHistory.common.reset') }}</el-button>
          </el-form-item>
        </el-form>
      </FilterBar>
    </template>

    <!-- 概览指标：8 张彩色图标 KPI 卡 → 一条中性 MetricStrip（P1-2） -->
    <MetricStrip :items="kpiItems" :loading="loading" />

    <!-- 图表：每张图一张 ChartCard（自带边框，不再套 el-card） -->
    <el-row :gutter="20">
      <!-- 按模型统计 -->
      <el-col :span="12">
        <ChartCard
          :title="t('callHistory.tokenUsage.chart.modelTokenTopTitle')"
          :loading="loading"
          :empty="modelEmpty"
          :empty-title="emptyTitle"
          :empty-description="emptyDescription"
          :height="320"
        >
          <!-- 单类数据：环形图无意义 ⇒ 「大数字 + 说明」，且不渲染图表容器 -->
          <div v-if="modelSingle" class="chart-single">
            <div class="chart-single__value">{{ formatNumber(modelSingleItem?.totalTokens) }}</div>
            <div class="chart-single__label">{{ modelSingleItem?.modelName || t('callHistory.common.unknown') }}</div>
            <div class="chart-single__hint">{{ t('callHistory.tokenUsage.chart.singleCategoryHint') }}</div>
          </div>
          <div v-else ref="modelChartRef" class="chart-container"></div>
        </ChartCard>
      </el-col>

      <!-- 按服务类型统计 -->
      <el-col :span="12">
        <ChartCard
          :title="t('callHistory.tokenUsage.chart.serviceTypeTokenTitle')"
          :loading="loading"
          :empty="serviceTypeEmpty"
          :empty-title="emptyTitle"
          :empty-description="emptyDescription"
          :height="320"
        >
          <div ref="serviceTypeChartRef" class="chart-container"></div>
        </ChartCard>
      </el-col>
    </el-row>

    <el-row :gutter="20">
      <!-- 按日统计 -->
      <el-col :span="12">
        <ChartCard
          :title="t('callHistory.tokenUsage.chart.dailyTrendTitle')"
          :loading="loading"
          :empty="dailyEmpty"
          :empty-title="emptyTitle"
          :empty-description="emptyDescription"
          :height="320"
        >
          <div ref="dailyChartRef" class="chart-container"></div>
        </ChartCard>
      </el-col>

      <!-- 按周统计 -->
      <el-col :span="12">
        <ChartCard
          :title="t('callHistory.tokenUsage.chart.weeklyTrendTitle')"
          :loading="loading"
          :empty="weeklyEmpty"
          :empty-title="emptyTitle"
          :empty-description="emptyDescription"
          :height="320"
        >
          <div ref="weeklyChartRef" class="chart-container"></div>
        </ChartCard>
      </el-col>
    </el-row>

    <el-row :gutter="20">
      <!-- 按月统计 -->
      <el-col :span="12">
        <ChartCard
          :title="t('callHistory.tokenUsage.chart.monthlyTrendTitle')"
          :loading="loading"
          :empty="monthlyEmpty"
          :empty-title="emptyTitle"
          :empty-description="emptyDescription"
          :height="320"
        >
          <div ref="monthlyChartRef" class="chart-container"></div>
        </ChartCard>
      </el-col>

      <!-- 小时分布 -->
      <el-col :span="12">
        <ChartCard
          :title="t('callHistory.tokenUsage.chart.hourlyDistributionTitle')"
          :loading="loading"
          :empty="hourlyEmpty"
          :empty-title="emptyTitle"
          :empty-description="emptyDescription"
          :height="320"
        >
          <div ref="hourlyChartRef" class="chart-container"></div>
        </ChartCard>
      </el-col>
    </el-row>

    <!-- 用量构成（按 API Key / 调用方 / 上游）：后端 /statistics 已提供这三个维度，这里只做展示 -->
    <el-card shadow="hover">
      <template #header>
        <div class="cost-header">
          <span class="chart-title">{{ t('callHistory.tokenUsage.dimension.title') }}</span>
          <span class="cost-hint">{{ t('callHistory.tokenUsage.dimension.hint') }}</span>
        </div>
      </template>
      <el-tabs v-model="activeDimension">
        <el-tab-pane
          v-for="tab in dimensionTabs"
          :key="tab.name"
          :label="tab.label"
          :name="tab.name"
        >
          <EmptyState
            v-if="!loading && tab.rows.length === 0"
            :title="tab.emptyTitle"
            :description="emptyDescription"
          />
          <el-table v-else :data="tab.rows" border stripe :max-height="360">
            <el-table-column
              :label="t('callHistory.tokenUsage.dimension.name')"
              prop="name"
              min-width="200"
              show-overflow-tooltip
            />
            <el-table-column
              :label="t('callHistory.tokenUsage.dimension.requests')"
              width="120"
              align="right"
            >
              <template #default="scope">{{ formatNumber(scope.row.requestCount) }}</template>
            </el-table-column>
            <el-table-column
              :label="t('callHistory.tokenUsage.dimension.tokens')"
              width="160"
              align="right"
            >
              <template #default="scope">
                <el-tag type="success" size="small">{{ formatNumber(scope.row.totalTokens) }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column :label="t('callHistory.tokenUsage.dimension.share')" width="200">
              <template #default="scope">
                <el-progress
                  :percentage="scope.row.share"
                  :stroke-width="8"
                  :show-text="false"
                />
              </template>
            </el-table-column>
          </el-table>
        </el-tab-pane>
      </el-tabs>
    </el-card>

    <!-- 成本（按币种）：空列表表示「这段时间没有能算出成本的用量」，不是「成本为 0」 -->
    <el-card shadow="hover">
      <template #header>
        <div class="cost-header">
          <span class="chart-title">{{ t('callHistory.tokenUsage.chart.costTitle') }}</span>
          <span class="cost-hint">{{ t('callHistory.tokenUsage.chart.costHint') }}</span>
        </div>
      </template>
      <div
        v-if="!loading && costTruncated"
        class="cost-notice cost-truncated-hint"
        data-testid="cost-truncated-hint"
      >
        {{ t('callHistory.tokenUsage.chart.costTruncatedHint') }}
      </div>
      <EmptyState
        v-if="!loading && costRows.length === 0"
        :title="t('callHistory.tokenUsage.chart.costEmptyTitle')"
        :description="t('callHistory.tokenUsage.chart.costEmptyDescription')"
      />
      <el-table v-else :data="costRows" border stripe>
        <el-table-column :label="t('callHistory.tokenUsage.chart.costCurrency')" prop="currency" width="160" />
        <el-table-column :label="t('callHistory.tokenUsage.chart.costAmount')" align="right">
          <template #default="scope">
            <span class="cost-amount">{{ formatCostText(scope.row.totalCost) }}</span>
            <span class="cost-currency">{{ scope.row.currency }}</span>
          </template>
        </el-table-column>
        <el-table-column :label="t('callHistory.tokenUsage.chart.costRequests')" align="right" width="140">
          <template #default="scope">{{ formatNumber(scope.row.requestCount) }}</template>
        </el-table-column>
        <el-table-column :label="t('callHistory.tokenUsage.chart.costTokens')" align="right">
          <template #default="scope">{{ formatNumber(scope.row.totalTokens) }}</template>
        </el-table-column>
      </el-table>
      <div
        v-if="!loading && unpricedRequestCount > 0"
        class="cost-notice cost-unpriced-hint"
        data-testid="cost-unpriced-hint"
      >
        {{ unpricedHintText }}
      </div>
    </el-card>

    <!-- 最近使用记录 -->
    <el-card shadow="hover">
      <template #header>
        <span class="chart-title">{{ t('callHistory.tokenUsage.chart.recentUsageTitle') }}</span>
      </template>
      <!-- 空态区分「无数据」与「筛选无结果」，不留 el-table 默认空文案 -->
      <EmptyState
        v-if="!loading && recentUsage.length === 0"
        :title="emptyTitle"
        :description="emptyDescription"
      />
      <el-table v-else :data="recentUsage" border stripe :max-height="400">
        <el-table-column :label="t('callHistory.common.time')" prop="occurredAt" width="180">
          <template #default="scope">
            <TimeText :value="scope.row.occurredAt" />
          </template>
        </el-table-column>
        <el-table-column :label="t('callHistory.common.modelName')" prop="modelName" min-width="180" show-overflow-tooltip />
        <el-table-column :label="t('callHistory.common.serviceType')" prop="serviceType" width="120">
          <template #default="scope">
            <el-tag size="small">{{ getServiceTypeLabel(scope.row.serviceType) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column :label="t('callHistory.common.provider')" prop="provider" width="120" />
        <el-table-column :label="t('callHistory.tokenUsage.stats.inputTokens')" prop="promptTokens" width="100" align="right">
          <template #default="scope">
            {{ formatNumber(scope.row.promptTokens) }}
          </template>
        </el-table-column>
        <el-table-column :label="t('callHistory.tokenUsage.stats.outputTokens')" prop="completionTokens" width="100" align="right">
          <template #default="scope">
            {{ formatNumber(scope.row.completionTokens) }}
          </template>
        </el-table-column>
        <el-table-column :label="t('callHistory.common.totalToken')" prop="totalTokens" width="100" align="right">
          <template #default="scope">
            <el-tag type="success" size="small">{{ formatNumber(scope.row.totalTokens) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column :label="t('callHistory.common.responseTimeMs')" prop="responseTimeMs" width="110" align="right">
          <template #default="scope">
            {{ scope.row.responseTimeMs?.toFixed(0) || '-' }}
          </template>
        </el-table-column>
        <el-table-column :label="t('callHistory.common.status')" width="80" align="center">
          <template #default="scope">
            <el-tag :type="scope.row.isSuccess ? 'success' : 'danger'" size="small">
              {{ scope.row.isSuccess ? t('callHistory.common.success') : t('callHistory.common.failed') }}
            </el-tag>
          </template>
        </el-table-column>
      </el-table>
    </el-card>
  </ListPageLayout>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { getErrorMessage } from '@/utils/error'
import * as echarts from 'echarts'
import type { ECharts } from 'echarts'
import {
  getTokenUsageStatistics,
  getCostReport,
  getRecentUsage
} from '@/api/tokenUsage'
import type {
  CostReport,
  ModelTokenStats,
  TokenUsageStatistics,
  TokenUsageRecord
} from '@/types/tokenUsage'
import { formatCost, formatNumber as formatNumberBase } from '@/utils/format'
import { compareDecimalStrings } from '@/utils/decimal'
import { withShare } from '@/utils/dimensionShare'
import { useChartAutoRefresh } from '@/composables/useChartAutoRefresh'
import { useChartSkin } from '@/composables/useChartSkin'
import ListPageLayout from '@/components/ListPageLayout.vue'
import FilterBar from '@/components/FilterBar.vue'
import MetricStrip from '@/components/MetricStrip.vue'
import type { MetricStripItem } from '@/components/MetricStrip.vue'
import ChartCard from '@/components/ChartCard.vue'
import EmptyState from '@/components/EmptyState.vue'
import TimeText from '@/components/TimeText.vue'

const { t } = useI18n()

/** 图表统一皮肤（分类色板只含主色相 + 中性阶，语义色不进分类着色）。 */
const { skin } = useChartSkin()

// 时间范围
const dateRange = ref<[string, string] | null>(null)

// 加载中（驱动 MetricStrip 骨架与 ChartCard 加载覆盖层）
const loading = ref(false)

// 统计数据
const statistics = ref<TokenUsageStatistics>({
  startTime: '',
  endTime: '',
  totalRequests: 0,
  successfulRequests: 0,
  failedRequests: 0,
  totalTokens: 0,
  totalPromptTokens: 0,
  totalCompletionTokens: 0,
  avgResponseTimeMs: 0,
  successRate: 0,
  byModel: [],
  byServiceType: [],
  byProvider: [],
  byDay: [],
  byWeek: [],
  byMonth: [],
  byHour: [],
  byApiKey: [],
  byUser: [],
  byCostCurrency: []
})

// 最近使用记录
const recentUsage = ref<TokenUsageRecord[]>([])

// 成本报表（v3.11 B3）：金额/请求数/token 数、未定价用量与本人视图截断标记
const costReport = ref<CostReport | null>(null)

// 图表引用
const modelChartRef = ref<HTMLElement | null>(null)
const serviceTypeChartRef = ref<HTMLElement | null>(null)
const dailyChartRef = ref<HTMLElement | null>(null)
const weeklyChartRef = ref<HTMLElement | null>(null)
const monthlyChartRef = ref<HTMLElement | null>(null)
const hourlyChartRef = ref<HTMLElement | null>(null)

// 图表实例
let modelChart: ECharts | null = null
let serviceTypeChart: ECharts | null = null
let dailyChart: ECharts | null = null
let weeklyChart: ECharts | null = null
let monthlyChart: ECharts | null = null
let hourlyChart: ECharts | null = null

// 格式化数字（千分位，委托共享 format.ts）
const formatNumber = (num?: number): string => {
  if (!num && num !== 0) return '0'
  return formatNumberBase(num)
}

/** 金额（委托共享 format.ts；2~8 位小数，字符串精确格式化，避免大数/小额成本丢位）。缺值显示为 `-`。 */
const formatCostText = (amount?: string | number): string =>
  amount === null || amount === undefined ? '-' : formatCost(amount)

/**
 * 成本行：按金额降序；币种为空的行直接丢弃（没有币种就无法展示口径）。
 *
 * 不提供「总计」行 —— 不同币种的金额不可相加，跨币种合计没有意义。
 */
const activeDimension = ref<'apiKey' | 'user' | 'provider'>('apiKey')

const dimensionTabs = computed(() => [
  {
    name: 'apiKey',
    label: t('callHistory.tokenUsage.dimension.apiKeyTab'),
    emptyTitle: t('callHistory.tokenUsage.dimension.apiKeyEmpty'),
    rows: withShare(
      (statistics.value.byApiKey || []).map(item => ({
        name: item.apiKeyId || t('callHistory.tokenUsage.dimension.unknownKey'),
        requestCount: item.requestCount || 0,
        totalTokens: item.totalTokens || 0
      }))
    )
  },
  {
    name: 'user',
    label: t('callHistory.tokenUsage.dimension.userTab'),
    emptyTitle: t('callHistory.tokenUsage.dimension.userEmpty'),
    rows: withShare(
      (statistics.value.byUser || []).map(item => ({
        name: item.userId || t('callHistory.tokenUsage.dimension.unknownUser'),
        requestCount: item.requestCount || 0,
        totalTokens: item.totalTokens || 0
      }))
    )
  },
  {
    name: 'provider',
    label: t('callHistory.tokenUsage.dimension.providerTab'),
    emptyTitle: t('callHistory.tokenUsage.dimension.providerEmpty'),
    rows: withShare(
      (statistics.value.byProvider || []).map(item => ({
        name: item.provider || t('callHistory.tokenUsage.dimension.unknownProvider'),
        requestCount: item.requestCount || 0,
        totalTokens: item.totalTokens || 0
      }))
    )
  }
])

/**
 * 成本行来自 /token-usage/cost-report（口径与 /statistics 的币种金额一致，含请求数、token 数、
 * 未定价用量与截断标记）。按金额降序展示；不提供「总计」行 —— 不同币种的金额不可相加。
 */
const costRows = computed(() =>
  [...(costReport.value?.byCurrency || [])]
    .filter((row) => !!row.currency)
    .sort((a, b) => compareDecimalStrings(b.totalCost, a.totalCost))
)

const unpricedRequestCount = computed(() => costReport.value?.unpricedRequestCount || 0)
const unpricedTotalTokens = computed(() => costReport.value?.unpricedTotalTokens || 0)
const costTruncated = computed(() => costReport.value?.truncated === true)
const unpricedHintText = computed(() =>
  t('callHistory.tokenUsage.chart.costUnpricedHint', {
    requests: formatNumber(unpricedRequestCount.value),
    tokens: formatNumber(unpricedTotalTokens.value)
  })
)

// 空态文案：区分「无数据」与「筛选无结果」——选了时间范围即视为筛选
const hasFilter = computed(() => !!dateRange.value)
const emptyTitle = computed(() =>
  t(hasFilter.value ? 'callHistory.common.emptyFilteredTitle' : 'callHistory.common.emptyNoDataTitle')
)
const emptyDescription = computed(() =>
  t(hasFilter.value ? 'callHistory.common.emptyFilteredDescription' : 'callHistory.common.emptyNoDataDescription')
)

/** 平均响应时间：整数毫秒，不参与千分位（长度固定，指标条不需要分隔符）。 */
const avgResponseTimeText = computed(() => (statistics.value.avgResponseTimeMs || 0).toFixed(0))

/** 成功率：保留 1 位小数（与同批次其它观测页一致）。 */
const successRateText = computed(() => `${(statistics.value.successRate || 0).toFixed(1)}%`)

/**
 * 指标条数据。
 *
 * 8 项都只是「用量 / 计数」，没有异常状态语义 ⇒ `tone` 一律缺省（default）。
 */
const kpiItems = computed<MetricStripItem[]>(() => [
  {
    key: 'totalTokens',
    label: t('callHistory.tokenUsage.stats.totalTokenUsed'),
    value: formatNumber(statistics.value.totalTokens)
  },
  {
    key: 'promptTokens',
    label: t('callHistory.tokenUsage.stats.inputTokens'),
    value: formatNumber(statistics.value.totalPromptTokens)
  },
  {
    key: 'completionTokens',
    label: t('callHistory.tokenUsage.stats.outputTokens'),
    value: formatNumber(statistics.value.totalCompletionTokens)
  },
  {
    key: 'avgResponseTime',
    label: t('callHistory.tokenUsage.stats.avgResponseTimeMs'),
    value: avgResponseTimeText.value
  },
  {
    key: 'totalRequests',
    label: t('callHistory.tokenUsage.stats.totalRequests'),
    value: formatNumber(statistics.value.totalRequests)
  },
  {
    key: 'successRate',
    label: t('callHistory.tokenUsage.stats.successRate'),
    value: successRateText.value
  },
  {
    key: 'modelCount',
    label: t('callHistory.tokenUsage.stats.modelUsedCount'),
    value: statistics.value.byModel?.length ?? 0
  },
  {
    key: 'serviceTypeCount',
    label: t('callHistory.tokenUsage.stats.serviceTypeCount'),
    value: statistics.value.byServiceType?.length ?? 0
  }
])

// 每张图的空态判定：只看各自的原始数据源是否为空
const modelEmpty = computed(() => (statistics.value.byModel || []).length === 0)
const serviceTypeEmpty = computed(() => (statistics.value.byServiceType || []).length === 0)
const dailyEmpty = computed(() => (statistics.value.byDay || []).length === 0)
const weeklyEmpty = computed(() => (statistics.value.byWeek || []).length === 0)
const monthlyEmpty = computed(() => (statistics.value.byMonth || []).length === 0)
const hourlyEmpty = computed(() => (statistics.value.byHour || []).length === 0)

// 模型占比的单类情形：环形图只剩一整圈（无对比意义）⇒ 改渲染「大数字」
const modelSingle = computed(() => (statistics.value.byModel || []).length === 1)
const modelSingleItem = computed<ModelTokenStats | null>(() =>
  modelSingle.value ? statistics.value.byModel[0] || null : null
)

// 服务类型 key -> i18n 键名映射（保持原有顺序）
const serviceTypeKeyMap: Record<string, string> = {
  chat: 'chat',
  embedding: 'embedding',
  rerank: 'rerank',
  tts: 'tts',
  stt: 'stt',
  imgGen: 'imgGen',
  imgEdit: 'imgEdit'
}

// 获取服务类型标签（v2.10.4: 文案收敛到顶层 serviceTypes.*，未知类型回退原值）
const getServiceTypeLabel = (type?: string) => {
  if (!type) return t('callHistory.common.unknown')
  return serviceTypeKeyMap[type] ? t(`serviceTypes.${serviceTypeKeyMap[type]}`) : type
}

// 初始化图表（容器存在才建实例；单类情形下 modelChartRef 为空，直接跳过）
const initCharts = () => {
  nextTick(() => {
    if (modelChartRef.value && !modelChart) {
      modelChart = echarts.init(modelChartRef.value)
    }
    if (serviceTypeChartRef.value && !serviceTypeChart) {
      serviceTypeChart = echarts.init(serviceTypeChartRef.value)
    }
    if (dailyChartRef.value && !dailyChart) {
      dailyChart = echarts.init(dailyChartRef.value)
    }
    if (weeklyChartRef.value && !weeklyChart) {
      weeklyChart = echarts.init(weeklyChartRef.value)
    }
    if (monthlyChartRef.value && !monthlyChart) {
      monthlyChart = echarts.init(monthlyChartRef.value)
    }
    if (hourlyChartRef.value && !hourlyChart) {
      hourlyChart = echarts.init(hourlyChartRef.value)
    }

    updateModelChart()
    updateServiceTypeChart()
    updateDailyChart()
    updateWeeklyChart()
    updateMonthlyChart()
    updateHourlyChart()
  })
}

// 更新模型图表（环形图；分类色板来自皮肤）
const updateModelChart = () => {
  if (!modelChart) return

  const data = (statistics.value.byModel || [])
    .slice(0, 10)
    .map(item => ({
      name: item.modelName || t('callHistory.common.unknown'),
      value: item.totalTokens
    }))

  const chartSkin = skin.value

  const option = {
    // 饼图各扇区没有系列级颜色可设，必须给 option 级 `color`，
    // 否则 ECharts 会回落到内置调色板（红绿蓝），与本页统一皮肤冲突。
    color: chartSkin.palette,
    tooltip: {
      ...chartSkin.tooltip,
      trigger: 'item',
      formatter: '{b}: {c} ({d}%)'
    },
    legend: {
      ...chartSkin.legend,
      type: 'scroll',
      orient: 'vertical',
      right: 0,
      top: 'middle'
    },
    series: [
      {
        type: 'pie',
        radius: ['46%', '68%'],
        center: ['40%', '52%'],
        avoidLabelOverlap: true,
        data,
        itemStyle: {
          borderColor: chartSkin.surface,
          borderWidth: 2
        },
        label: { show: false },
        labelLine: { show: false },
        emphasis: {
          scale: true,
          scaleSize: 4,
          label: { show: true, fontWeight: 600, color: chartSkin.text, fontSize: 13 }
        }
      }
    ]
  }

  modelChart.setOption(option, { notMerge: true })
}

// 更新服务类型图表（纵向柱图 + 基线）
const updateServiceTypeChart = () => {
  if (!serviceTypeChart) return

  const data = (statistics.value.byServiceType || []).map(item => ({
    name: getServiceTypeLabel(item.serviceType),
    value: item.totalTokens
  }))

  const chartSkin = skin.value

  const option = {
    tooltip: {
      ...chartSkin.tooltip,
      trigger: 'axis',
      axisPointer: { type: 'shadow' }
    },
    grid: { ...chartSkin.grid },
    xAxis: {
      ...chartSkin.categoryAxis,
      type: 'category',
      data: data.map(item => item.name),
      axisLabel: { color: chartSkin.textMuted, fontSize: 12, interval: 0, rotate: 0 }
    },
    yAxis: {
      ...chartSkin.valueAxis,
      type: 'value'
    },
    series: [
      {
        type: 'bar',
        data: data.map(item => item.value),
        barMaxWidth: 32,
        itemStyle: {
          color: chartSkin.palette[0],
          borderRadius: [4, 4, 0, 0]
        },
        label: {
          show: true,
          position: 'top',
          color: chartSkin.textMuted,
          fontSize: 12
        }
      }
    ]
  }

  serviceTypeChart.setOption(option, { notMerge: true })
}

// 更新每日趋势图表（输入 / 输出堆叠面 + 总量线）
const updateDailyChart = () => {
  if (!dailyChart) return

  const data = (statistics.value.byDay || []).map(item => ({
    date: item.date,
    totalTokens: item.totalTokens,
    promptTokens: item.promptTokens,
    completionTokens: item.completionTokens
  }))

  const chartSkin = skin.value
  const inputLabel = t('callHistory.tokenUsage.stats.inputTokens')
  const outputLabel = t('callHistory.tokenUsage.stats.outputTokens')
  const totalLabel = t('callHistory.common.totalToken')

  const option = {
    tooltip: {
      ...chartSkin.tooltip,
      trigger: 'axis'
    },
    legend: {
      ...chartSkin.legend,
      data: [inputLabel, outputLabel, totalLabel]
    },
    grid: { ...chartSkin.grid },
    xAxis: {
      ...chartSkin.categoryAxis,
      type: 'category',
      data: data.map(item => item.date),
      boundaryGap: false
    },
    yAxis: {
      ...chartSkin.valueAxis,
      type: 'value'
    },
    series: [
      {
        name: inputLabel,
        type: 'line',
        stack: 'Total',
        smooth: true,
        showSymbol: false,
        areaStyle: { opacity: 0.2 },
        data: data.map(item => item.promptTokens),
        itemStyle: { color: chartSkin.palette[0] }
      },
      {
        name: outputLabel,
        type: 'line',
        stack: 'Total',
        smooth: true,
        showSymbol: false,
        areaStyle: { opacity: 0.2 },
        data: data.map(item => item.completionTokens),
        itemStyle: { color: chartSkin.palette[1] }
      },
      {
        name: totalLabel,
        type: 'line',
        smooth: true,
        showSymbol: false,
        data: data.map(item => item.totalTokens),
        itemStyle: { color: chartSkin.palette[4] },
        lineStyle: { width: 2 }
      }
    ]
  }

  dailyChart.setOption(option, { notMerge: true })
}

// 更新每周趋势图表
const updateWeeklyChart = () => {
  if (!weeklyChart) return

  const data = (statistics.value.byWeek || []).map(item => ({
    week: item.weekLabel,
    totalTokens: item.totalTokens
  }))

  const chartSkin = skin.value

  const option = {
    tooltip: {
      ...chartSkin.tooltip,
      trigger: 'axis'
    },
    grid: { ...chartSkin.grid },
    xAxis: {
      ...chartSkin.categoryAxis,
      type: 'category',
      data: data.map(item => item.week),
      boundaryGap: false
    },
    yAxis: {
      ...chartSkin.valueAxis,
      type: 'value'
    },
    series: [
      {
        name: t('callHistory.common.totalToken'),
        type: 'line',
        smooth: true,
        showSymbol: false,
        areaStyle: { opacity: 0.2 },
        data: data.map(item => item.totalTokens),
        itemStyle: { color: chartSkin.palette[0] }
      }
    ]
  }

  weeklyChart.setOption(option, { notMerge: true })
}

// 更新每月趋势图表
const updateMonthlyChart = () => {
  if (!monthlyChart) return

  const data = (statistics.value.byMonth || []).map(item => ({
    month: item.monthLabel,
    totalTokens: item.totalTokens
  }))

  const chartSkin = skin.value

  const option = {
    tooltip: {
      ...chartSkin.tooltip,
      trigger: 'axis'
    },
    grid: { ...chartSkin.grid },
    xAxis: {
      ...chartSkin.categoryAxis,
      type: 'category',
      data: data.map(item => item.month),
      boundaryGap: false
    },
    yAxis: {
      ...chartSkin.valueAxis,
      type: 'value'
    },
    series: [
      {
        name: t('callHistory.common.totalToken'),
        type: 'line',
        smooth: true,
        showSymbol: false,
        areaStyle: { opacity: 0.2 },
        data: data.map(item => item.totalTokens),
        itemStyle: { color: chartSkin.palette[0] }
      }
    ]
  }

  monthlyChart.setOption(option, { notMerge: true })
}

// 更新小时分布图表（24 根柱 + 基线，不再用渐变填充）
const updateHourlyChart = () => {
  if (!hourlyChart) return

  // 初始化 24 小时数据
  const hourlyData = new Array(24).fill(0)
  ;(statistics.value.byHour || []).forEach(item => {
    if (item.hour >= 0 && item.hour < 24) {
      hourlyData[item.hour] = item.totalTokens
    }
  })

  const hours = Array.from({ length: 24 }, (_, i) => `${i.toString().padStart(2, '0')}:00`)
  const chartSkin = skin.value

  const option = {
    tooltip: {
      ...chartSkin.tooltip,
      trigger: 'axis',
      axisPointer: { type: 'shadow' }
    },
    grid: { ...chartSkin.grid },
    xAxis: {
      ...chartSkin.categoryAxis,
      type: 'category',
      data: hours
    },
    yAxis: {
      ...chartSkin.valueAxis,
      type: 'value'
    },
    series: [
      {
        name: t('callHistory.tokenUsage.chart.tokenUsage'),
        type: 'bar',
        data: hourlyData,
        barMaxWidth: 20,
        itemStyle: {
          color: chartSkin.palette[0],
          borderRadius: [4, 4, 0, 0]
        },
        label: { show: false }
      }
    ]
  }

  hourlyChart.setOption(option, { notMerge: true })
}

// 加载数据
const loadData = async () => {
  loading.value = true
  try {
    let startTime: string | undefined
    let endTime: string | undefined

    if (dateRange.value && dateRange.value.length === 2) {
      // 转换为 ISO-8601 格式 (YYYY-MM-DDTHH:mm:ss)
      startTime = dateRange.value[0].replace(' ', 'T')
      endTime = dateRange.value[1].replace(' ', 'T')
    }

    // 加载统计数据
    statistics.value = await getTokenUsageStatistics(startTime, endTime)

    // 加载成本报表（金额/条数/token、未定价与截断标记）
    costReport.value = await getCostReport(startTime, endTime)

    // 加载最近使用记录
    recentUsage.value = await getRecentUsage(50)

    // 更新图表
    initCharts()
  } catch (error) {
    console.error('加载统计数据失败:', error)
    ElMessage.error(t('callHistory.tokenUsage.loadFailed', { message: getErrorMessage(error) || t('callHistory.common.unknownError') }))
  } finally {
    loading.value = false
  }
}

// 日期变化处理
const handleDateChange = () => {
  loadData()
}

// 重置
const handleReset = () => {
  dateRange.value = null
  loadData()
}

// 窗口大小变化时重新渲染图表
const handleResize = () => {
  modelChart?.resize()
  serviceTypeChart?.resize()
  dailyChart?.resize()
  weeklyChart?.resize()
  monthlyChart?.resize()
  hourlyChart?.resize()
}

// 语言 / 主题切换后基于已加载统计数据重绘全部图表（纯重绘，无网络请求）
const rebuildAll = () => {
  updateModelChart()
  updateServiceTypeChart()
  updateDailyChart()
  updateWeeklyChart()
  updateMonthlyChart()
  updateHourlyChart()
}

/**
 * 单类 ⇄ 多类切换时维护环形图实例。
 *
 * 模型占比容器只在「多于 1 个模型」时渲染（单类改渲染大数字）：
 * - ≤1 → >1：等 DOM 挂上容器后再 init + setOption，否则 ref 为空、图空白；
 * - >1 → ≤1：容器被卸载，必须 dispose，否则实例随节点一起泄漏。
 *
 * 注意 ≤1 期间容器是被 `v-if` 卸载的，旧实例即使还活着也绑在已脱离文档的节点上，
 * 所以进入 >1 分支时先无条件 dispose 再重建，不能只判 `!modelChart`。
 */
watch(
  () => (statistics.value.byModel || []).length,
  async (length, previous) => {
    const prev = previous ?? 0
    if (length > 1 && prev <= 1) {
      await nextTick()
      modelChart?.dispose()
      modelChart = null
      if (modelChartRef.value) {
        modelChart = echarts.init(modelChartRef.value)
      }
      updateModelChart()
    } else if (length <= 1 && modelChart) {
      modelChart.dispose()
      modelChart = null
    }
  }
)

// 初始化
onMounted(() => {
  useChartAutoRefresh(rebuildAll)
  loadData()
  window.addEventListener('resize', handleResize)
})

// 组件卸载时清理
onBeforeUnmount(() => {
  window.removeEventListener('resize', handleResize)
  modelChart?.dispose()
  serviceTypeChart?.dispose()
  dailyChart?.dispose()
  weeklyChart?.dispose()
  monthlyChart?.dispose()
  hourlyChart?.dispose()
  modelChart = null
  serviceTypeChart = null
  dailyChart = null
  weeklyChart = null
  monthlyChart = null
  hourlyChart = null
})
</script>

<style scoped>
.page-title {
  margin: 0;
  font-size: 20px;
  font-weight: 600;
  line-height: 1.4;
}

.page-subtitle {
  margin: 6px 0 0;
  font-size: 13px;
  color: var(--ja-ink-3);
  line-height: 1.5;
}

.filter-form {
  display: flex;
  justify-content: center;
  width: 100%;
}

/* 图表容器撑满 ChartCard 的固定高度 body，保证 echarts 初始化时尺寸已确定 */
.chart-container {
  width: 100%;
  height: 100%;
}

/* 成本卡：标题 + 口径说明同排；金额右对齐、币种弱化 */
.cost-header {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 8px;
}

.cost-hint {
  font-size: 12px;
  color: var(--ja-ink-3);
  line-height: 1.4;
}

.cost-amount {
  font-variant-numeric: tabular-nums;
  margin-right: 4px;
}

.cost-currency {
  font-size: 12px;
  color: var(--ja-ink-3);
}

/* 成本卡提示行：未定价用量与本人视图截断，均不参与上方金额合计 */
.cost-notice {
  margin-top: 10px;
  padding: 8px 12px;
  border-radius: 6px;
  font-size: 12px;
  line-height: 1.5;
  color: var(--ja-ink-2);
  background: var(--ja-surface-2);
}

.cost-truncated-hint {
  margin-top: 0;
  margin-bottom: 10px;
}

/* 单类数据：大数字 + 说明（替代无意义的单圈环形图） */
.chart-single {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: var(--ja-space-2);
  height: 100%;
  min-width: 0;
  text-align: center;
}

.chart-single__value {
  color: var(--ja-ink);
  font-size: 34px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  line-height: 1.1;
  overflow-wrap: anywhere;
}

.chart-single__label {
  color: var(--ja-ink);
  font-size: 14px;
  font-weight: 600;
  line-height: 1.4;
  overflow-wrap: anywhere;
}

.chart-single__hint {
  max-width: 26em;
  color: var(--ja-ink-3);
  font-size: 12px;
  line-height: 1.5;
}

.chart-title {
  font-size: 16px;
  font-weight: bold;
}
</style>
