<template>
  <PageSkeleton :title="t('circuitBreaker.monitoring.pageTitle')">
    <template #actions>
      <!-- 页头只保留「更多」：刷新已统一收进工具栏（工具栏是刷新/导出的唯一入口），避免两个刷新按钮并存 -->
      <el-dropdown trigger="click" @command="handleHeaderCommand">
        <el-button>
          {{ t('circuitBreaker.monitoring.moreActions') }}
          <el-icon class="el-icon--right"><ArrowDown /></el-icon>
        </el-button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item command="history">
              {{ t('circuitBreaker.monitoring.actions.history') }}
            </el-dropdown-item>
            <el-dropdown-item command="global-config">
              {{ t('circuitBreaker.monitoring.actions.globalConfig') }}
            </el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
    </template>

    <template #stats>
      <!-- 页面级统计：4 格状态分布（MetricStrip），点击即筛下方实例表；状态色只落在数值上。
           原先是塞在实例表卡片里，按 P4「页面级指标 → #stats」上移，卡片内不再重复统计块 -->
      <div class="summary-strip" role="group" :aria-label="t('circuitBreaker.monitoring.instancesTitle')">
        <div
          v-for="summary in stateSummary"
          :key="summary.state"
          class="summary-card"
          :class="{ 'is-active': isStateSummaryActive(summary.state) }"
          role="button"
          tabindex="0"
          :aria-pressed="isStateSummaryActive(summary.state)"
          @click="toggleStateFilter(summary.state)"
          @keydown.enter.prevent="toggleStateFilter(summary.state)"
          @keydown.space.prevent="toggleStateFilter(summary.state)"
        >
          <MetricStrip :items="[toMetricItem(summary)]" :columns="1" />
        </div>
      </div>
    </template>

    <template #toolbar>
      <!-- 工具栏顺序（设计 §P4）：时间范围 → 维度筛选 → 刷新 → 导出。
           本页三个接口都不接受时间区间，故时间范围位空缺，顺序为「维度筛选 → 刷新 → 导出」 -->
      <el-select
        v-model="filterServiceType"
        :placeholder="t('circuitBreaker.monitoring.filterServiceType')"
        clearable
        style="width: 170px"
      >
        <el-option v-for="type in serviceTypes" :key="type" :label="type" :value="type" />
      </el-select>
      <el-select
        v-model="filterState"
        :placeholder="t('circuitBreaker.monitoring.filterState')"
        clearable
        style="width: 150px"
      >
        <el-option v-for="state in breakerStates" :key="state" :label="stateLabel(state)" :value="state" />
      </el-select>
      <el-input
        v-model="keyword"
        :placeholder="t('circuitBreaker.monitoring.searchPlaceholder')"
        clearable
        style="width: 240px"
      >
        <template #prefix><el-icon><Search /></el-icon></template>
      </el-input>
      <el-button v-if="hasActiveFilter" @click="clearFilters">
        {{ t('circuitBreaker.monitoring.clearFilters') }}
      </el-button>
      <el-button type="primary" plain :loading="refreshing" @click="refreshAll">
        {{ t('circuitBreaker.monitoring.refreshAll') }}
      </el-button>
      <!-- 工具栏末位：导出（json / csv），符合「…→ 刷新 → 导出」的顺序 -->
      <el-dropdown @command="handleExport">
        <el-button :loading="exporting">
          {{ t('circuitBreaker.monitoring.export') }}
          <el-icon class="el-icon--right"><ArrowDown /></el-icon>
        </el-button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item command="json">{{ t('circuitBreaker.monitoring.exportJson') }}</el-dropdown-item>
            <el-dropdown-item command="csv">{{ t('circuitBreaker.monitoring.exportCsv') }}</el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
    </template>

    <!-- 监控控制面板 -->
    <el-card class="control-panel" shadow="never">
      <template #header>
        <div class="card-header">
          <span class="card-title">{{ t('circuitBreaker.monitoring.controlTitle') }}</span>
          <!-- 暂停会停掉采样与事件记录 ⇒ 二次确认；恢复不拦。按钮常驻首个控制面板，不放进「更多」下拉 -->
          <template v-if="canWrite">
            <ConfirmAction
              v-if="!monitorStatus.paused"
              :title="t('circuitBreaker.monitoring.confirmations.pauseMonitorMessage')"
              :width="300"
              :confirm-text="t('circuitBreaker.monitoring.confirmations.confirmPause')"
              :cancel-text="t('circuitBreaker.monitoring.confirmations.cancel')"
              type="warning"
              :loading="togglingMonitor"
              @confirm="pauseMonitoring"
            >
              <el-button :loading="togglingMonitor">
                {{ t('circuitBreaker.monitoring.pauseMonitoring') }}
              </el-button>
            </ConfirmAction>
            <el-button v-else :loading="togglingMonitor" @click="resumeMonitoring">
              {{ t('circuitBreaker.monitoring.resumeMonitoring') }}
            </el-button>
          </template>
        </div>
      </template>

      <el-row :gutter="20">
        <el-col :xs="24" :sm="12" :md="6">
          <div class="config-item">
            <label>{{ t('circuitBreaker.monitoring.sampleRate') }}</label>
            <el-slider
              v-model="configForm.sampleRate"
              :min="1"
              :max="100"
              :format-tooltip="formatSampleRate"
              @change="updateSampleRate"
              :disabled="updatingConfig || !canWrite"
            />
          </div>
        </el-col>
        <el-col :xs="24" :sm="12" :md="6">
          <div class="config-item">
            <label>{{ t('circuitBreaker.monitoring.historySize') }}</label>
            <el-input-number
              v-model="configForm.historySize"
              :min="50"
              :max="5000"
              :step="50"
              @change="updateHistorySize"
              :disabled="updatingConfig || !canWrite"
            />
          </div>
        </el-col>
        <el-col :xs="24" :sm="24" :md="12">
          <div class="connection-status">
            <el-tag :type="wsConnected ? 'success' : 'danger'">
              {{ wsConnected ? t('circuitBreaker.monitoring.wsConnected') : t('circuitBreaker.monitoring.wsDisconnected') }}
            </el-tag>
            <span class="sampled-count">
              {{ t('circuitBreaker.monitoring.sampledCount', { count: monitorStatus.totalSampledCount }) }}
            </span>
          </div>
        </el-col>
      </el-row>
    </el-card>

    <!-- 熔断器实例：概览数字 + 筛选 + 批量/单个重置 -->
    <el-card class="instances-card" style="margin-top: 16px" shadow="never">
      <template #header>
        <div class="card-header">
          <span class="card-title">{{ t('circuitBreaker.monitoring.instancesTitle') }}</span>
        </div>
      </template>

      <!-- 批量重置属破坏性操作：二次确认由 ConfirmAction 承担，按钮文案与位置保持既有 E2E 口径 -->
      <div v-if="canWrite" class="instance-actions">
        <ConfirmAction
          :title="t('circuitBreaker.monitoring.confirmations.resetSelectedMessage', { count: selectedInstances.length })"
          :width="320"
          :confirm-text="t('circuitBreaker.monitoring.confirmations.confirmReset')"
          :cancel-text="t('circuitBreaker.monitoring.confirmations.cancel')"
          type="danger"
          :disabled="selectedInstances.length === 0"
          :loading="resettingInstances"
          @confirm="resetSelected"
        >
          <el-button
            plain
            :disabled="selectedInstances.length === 0"
            :loading="resettingInstances"
          >
            {{ t('circuitBreaker.monitoring.resetSelected', { count: selectedInstances.length }) }}
          </el-button>
        </ConfirmAction>
        <ConfirmAction
          :title="t('circuitBreaker.monitoring.confirmations.resetFilteredMessage', {
            count: filteredInstances.length,
            scope: filterState ? stateLabel(filterState) : t('circuitBreaker.monitoring.states.all')
          })"
          :width="320"
          :confirm-text="t('circuitBreaker.monitoring.confirmations.confirmReset')"
          :cancel-text="t('circuitBreaker.monitoring.confirmations.cancel')"
          type="danger"
          :disabled="filteredInstances.length === 0"
          :loading="resettingInstances"
          @confirm="resetFiltered"
        >
          <el-button
            type="danger"
            plain
            :disabled="filteredInstances.length === 0"
            :loading="resettingInstances"
          >
            {{ t('circuitBreaker.monitoring.resetFiltered', { count: filteredInstances.length }) }}
          </el-button>
        </ConfirmAction>
      </div>

      <el-table
        v-loading="loadingInstances"
        :data="pagedInstances"
        row-key="instanceId"
        stripe
        size="small"
        class="instances-table"
        @selection-change="handleSelectionChange"
      >
        <el-table-column v-if="canWrite" type="selection" width="44" />
        <el-table-column :label="t('circuitBreaker.monitoring.columns.instanceName')" min-width="150">
          <template #default="{ row }">
            <el-tooltip :content="row.instanceId" placement="top">
              <span class="instance-name">{{ row.instanceName || row.instanceId }}</span>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column :label="t('circuitBreaker.monitoring.columns.serviceType')" width="120">
          <template #default="{ row }">
            <el-tag v-if="row.serviceType" size="small">{{ row.serviceType }}</el-tag>
            <span v-else>-</span>
          </template>
        </el-table-column>
        <el-table-column
          :label="t('circuitBreaker.monitoring.columns.baseUrl')"
          min-width="220"
          show-overflow-tooltip
        >
          <template #default="{ row }">{{ row.baseUrl || '-' }}</template>
        </el-table-column>
        <el-table-column :label="t('circuitBreaker.monitoring.columns.state')" width="110">
          <template #default="{ row }">
            <el-tag :type="getStateTagType(row.state)" size="small">{{ stateLabel(row.state) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column :label="t('circuitBreaker.monitoring.columns.failureRatio')" width="140">
          <template #default="{ row }">
            <div class="ratio-cell">
              <span>{{ row.failureCount }} / {{ row.failureThreshold }}</span>
              <el-progress
                :percentage="failureRatio(row)"
                :show-text="false"
                :stroke-width="4"
                :status="row.state === 'OPEN' ? 'exception' : undefined"
              />
            </div>
          </template>
        </el-table-column>
        <el-table-column :label="t('circuitBreaker.monitoring.columns.lastFailure')" width="150">
          <template #default="{ row }">
            <TimeText v-if="row.lastFailureTime" :value="row.lastFailureTime" />
            <span v-else class="muted">{{ t('circuitBreaker.monitoring.neverFailed') }}</span>
          </template>
        </el-table-column>
        <el-table-column :label="t('circuitBreaker.monitoring.columns.actions')" width="150" align="center">
          <template #default="{ row }">
            <el-button size="small" @click="openDetail(row)">
              {{ t('circuitBreaker.monitoring.actions.detail') }}
            </el-button>
            <ConfirmAction
              v-if="canWrite"
              :title="t('circuitBreaker.monitoring.confirmations.resetSingleMessage', {
                name: row.instanceName || row.instanceId,
                state: stateLabel(row.state)
              })"
              :width="320"
              :confirm-text="t('circuitBreaker.monitoring.confirmations.confirmReset')"
              :cancel-text="t('circuitBreaker.monitoring.confirmations.cancel')"
              type="danger"
              :loading="resettingInstances"
              @confirm="resetSingle(row)"
            >
              <el-button type="warning" size="small" :icon="RefreshRight">
                {{ t('circuitBreaker.monitoring.reset') }}
              </el-button>
            </ConfirmAction>
          </template>
        </el-table-column>
        <template #empty>
          <EmptyState
            icon="SwitchButton"
            :title="hasActiveFilter ? t('circuitBreaker.monitoring.emptySearchTitle') : t('circuitBreaker.monitoring.emptyTitle')"
            :description="hasActiveFilter ? t('circuitBreaker.monitoring.emptySearchDescription') : t('circuitBreaker.monitoring.emptyDescription')"
          >
            <template #actions>
              <el-button v-if="hasActiveFilter" size="small" @click="clearFilters">
                {{ t('circuitBreaker.monitoring.clearFilters') }}
              </el-button>
              <el-button v-else size="small" @click="refreshAll">
                {{ t('circuitBreaker.monitoring.refreshAll') }}
              </el-button>
            </template>
          </EmptyState>
        </template>
      </el-table>

      <div v-if="filteredInstances.length > pageSize" class="pagination">
        <el-pagination
          v-model:current-page="currentPage"
          :page-size="pageSize"
          :total="filteredInstances.length"
          layout="total, prev, pager, next"
        />
      </div>
    </el-card>

    <!-- 实时事件流 -->
    <el-card class="events-card" style="margin-top: 16px" shadow="never">
      <template #header>
        <div class="card-header">
          <span class="card-title">{{ t('circuitBreaker.monitoring.eventsTitle') }}</span>
          <div class="events-actions">
            <el-select v-model="selectedEventType" :placeholder="t('circuitBreaker.monitoring.eventTypePlaceholder')" clearable style="width: 150px">
              <el-option :label="t('circuitBreaker.monitoring.eventTypes.stateChange')" value="STATE_CHANGE" />
              <el-option :label="t('circuitBreaker.monitoring.eventTypes.success')" value="SUCCESS" />
              <el-option :label="t('circuitBreaker.monitoring.eventTypes.failure')" value="FAILURE" />
            </el-select>
            <!-- 清空历史不可恢复：二次确认由 ConfirmAction（danger）承担，按钮仍在页面主区域 -->
            <ConfirmAction
              v-if="canWrite"
              :title="t('circuitBreaker.monitoring.confirmations.clearHistoryMessage')"
              :width="300"
              :confirm-text="t('circuitBreaker.monitoring.confirmations.confirmClear')"
              :cancel-text="t('circuitBreaker.monitoring.confirmations.cancel')"
              type="danger"
              :loading="clearingHistory"
              @confirm="clearHistory"
            >
              <el-button plain :loading="clearingHistory">
                {{ t('circuitBreaker.monitoring.clearHistory') }}
              </el-button>
            </ConfirmAction>
          </div>
        </div>
      </template>

      <div class="table-scroll">
        <el-table
          :data="filteredEvents"
          stripe
          max-height="400"
          v-loading="loadingEvents"
          class="events-table"
        >
        <el-table-column prop="timestamp" :label="t('circuitBreaker.monitoring.columns.time')" width="180">
          <template #default="{ row }">
            <TimeText :value="row.timestamp" mode="absolute" precision="second" />
          </template>
        </el-table-column>
        <el-table-column prop="instanceId" :label="t('circuitBreaker.monitoring.columns.instanceIdCompact')" min-width="200" show-overflow-tooltip>
          <template #default="{ row }">
            <el-tooltip :content="row.instanceId" placement="top">
              <span class="instance-id">{{ getInstanceShortName(row.instanceId) }}</span>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column prop="instanceName" :label="t('circuitBreaker.monitoring.columns.instanceName')" min-width="120" show-overflow-tooltip />
        <el-table-column prop="serviceType" :label="t('circuitBreaker.monitoring.columns.serviceType')" width="100">
          <template #default="{ row }">
            <el-tag size="small">{{ row.serviceType || '-' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="eventType" :label="t('circuitBreaker.monitoring.columns.eventType')" width="120">
          <template #default="{ row }">
            <el-tag :type="getEventTypeTagType(row.eventType)" size="small">
              {{ getEventTypeLabel(row.eventType) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="previousState" :label="t('circuitBreaker.monitoring.columns.previousState')" width="100">
          <template #default="{ row }">
            <el-tag v-if="row.previousState" :type="getStateTagType(row.previousState)" size="small">
              {{ row.previousState }}
            </el-tag>
            <span v-else>-</span>
          </template>
        </el-table-column>
        <el-table-column prop="currentState" :label="t('circuitBreaker.monitoring.columns.currentState')" width="100">
          <template #default="{ row }">
            <el-tag v-if="row.currentState" :type="getStateTagType(row.currentState)" size="small">
              {{ row.currentState }}
            </el-tag>
            <span v-else>-</span>
          </template>
        </el-table-column>
        <el-table-column prop="failureCount" :label="t('circuitBreaker.monitoring.columns.failureCount')" width="80" />
        <el-table-column prop="successCount" :label="t('circuitBreaker.monitoring.columns.successCount')" width="80" />
        <el-table-column prop="triggerReason" :label="t('circuitBreaker.monitoring.columns.triggerReason')" min-width="120" show-overflow-tooltip>
          <template #default="{ row }">
            {{ row.triggerReason || '-' }}
          </template>
        </el-table-column>
        <template #empty>
          <EmptyState
            icon="Bell"
            :title="selectedEventType ? t('circuitBreaker.monitoring.eventsEmptySearchTitle') : t('circuitBreaker.monitoring.eventsEmptyTitle')"
            :description="selectedEventType ? t('circuitBreaker.monitoring.eventsEmptySearchDescription') : t('circuitBreaker.monitoring.eventsEmptyDescription')"
          >
            <template #actions>
              <el-button v-if="selectedEventType" size="small" @click="selectedEventType = ''">
                {{ t('circuitBreaker.monitoring.clearFilters') }}
              </el-button>
            </template>
          </EmptyState>
        </template>
        </el-table>
      </div>
      <p class="scroll-hint">{{ t('circuitBreaker.monitoring.eventsScrollHint') }}</p>
    </el-card>

    <!-- 单实例详情 -->
    <el-drawer
      v-model="detailVisible"
      :title="t('circuitBreaker.monitoring.drawer.title')"
      size="420px"
    >
      <template v-if="detailRow">
        <el-descriptions :column="1" border size="small">
          <el-descriptions-item :label="t('circuitBreaker.monitoring.columns.instanceName')">
            {{ detailRow.instanceName || '-' }}
          </el-descriptions-item>
          <el-descriptions-item :label="t('circuitBreaker.monitoring.drawer.instanceId')">
            <span class="instance-id">{{ detailRow.instanceId }}</span>
          </el-descriptions-item>
          <el-descriptions-item :label="t('circuitBreaker.monitoring.columns.serviceType')">
            {{ detailRow.serviceType || '-' }}
          </el-descriptions-item>
          <el-descriptions-item :label="t('circuitBreaker.monitoring.columns.baseUrl')">
            {{ detailRow.baseUrl || '-' }}
          </el-descriptions-item>
          <el-descriptions-item :label="t('circuitBreaker.monitoring.columns.state')">
            <el-tag :type="getStateTagType(detailRow.state)" size="small">{{ stateLabel(detailRow.state) }}</el-tag>
          </el-descriptions-item>
          <el-descriptions-item :label="t('circuitBreaker.monitoring.drawer.failureCount')">
            {{ detailRow.failureCount }} / {{ detailRow.failureThreshold }}
          </el-descriptions-item>
          <el-descriptions-item :label="t('circuitBreaker.monitoring.drawer.successCount')">
            {{ detailRow.successCount }} / {{ detailRow.successThreshold }}
          </el-descriptions-item>
          <el-descriptions-item :label="t('circuitBreaker.monitoring.drawer.timeout')">
            {{ formatMilliseconds(detailRow.timeoutMillis) }} ms
          </el-descriptions-item>
          <el-descriptions-item :label="t('circuitBreaker.monitoring.columns.lastFailure')">
            <TimeText v-if="detailRow.lastFailureTime" :value="detailRow.lastFailureTime" />
            <span v-else>{{ t('circuitBreaker.monitoring.neverFailed') }}</span>
          </el-descriptions-item>
        </el-descriptions>
        <p class="drawer-hint">{{ t('circuitBreaker.monitoring.drawer.resetHint') }}</p>
        <ConfirmAction
          v-if="canWrite"
          :title="t('circuitBreaker.monitoring.confirmations.resetSingleMessage', {
            name: detailRow.instanceName || detailRow.instanceId,
            state: stateLabel(detailRow.state)
          })"
          :width="320"
          :confirm-text="t('circuitBreaker.monitoring.confirmations.confirmReset')"
          :cancel-text="t('circuitBreaker.monitoring.confirmations.cancel')"
          type="danger"
          :loading="resettingInstances"
          @confirm="resetSingle(detailRow)"
        >
          <el-button type="warning" :loading="resettingInstances">
            {{ t('circuitBreaker.monitoring.confirmations.resetSingleTitle') }}
          </el-button>
        </ConfirmAction>
      </template>
    </el-drawer>
  </PageSkeleton>
</template>

<script setup lang="ts">
import { notifyFailure } from '@/utils/notifyFailure'
import { ref, computed, onMounted, onUnmounted } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ArrowDown, RefreshRight, Search } from '@element-plus/icons-vue'
import request from '@/utils/request'
import ConfirmAction from '@/components/ConfirmAction.vue'
import EmptyState from '@/components/EmptyState.vue'
import PageSkeleton from '@/components/PageSkeleton.vue'
import MetricStrip from '@/components/MetricStrip.vue'
import type { MetricStripItem } from '@/components/MetricStrip.vue'
import TimeText from '@/components/TimeText.vue'
import { usePermission } from '@/composables/usePermission'
import {
  getCircuitBreakerInstances,
  resetCircuitBreakerInstance,
  resetCircuitBreakerInstances,
  type CircuitBreakerInstance
} from '@/api/circuitBreakerMonitor'

interface MonitorStatus {
  enabled: boolean
  paused: boolean
  sampleRate: number
  historySize: number
  totalSampledCount: number
}

interface CircuitBreakerEvent {
  timestamp: string
  instanceId: string
  instanceName: string
  serviceType: string
  eventType: 'STATE_CHANGE' | 'SUCCESS' | 'FAILURE'
  previousState: string | null
  currentState: string | null
  failureCount: number
  successCount: number
  triggerReason: string | null
}

interface StateSummary {
  state: string
  count: number
}

const { t } = useI18n()
const router = useRouter()
const { hasPermission } = usePermission()

const apiBaseUrl = '/v1/circuit-breaker-monitor'
const breakerStates = ['CLOSED', 'OPEN', 'HALF_OPEN']
const pageSize = 20

const canWrite = computed(() => hasPermission('config:circuitbreaker:write'))

const monitorStatus = ref<MonitorStatus>({
  enabled: true,
  paused: false,
  sampleRate: 0.1,
  historySize: 500,
  totalSampledCount: 0
})

const events = ref<CircuitBreakerEvent[]>([])
const instances = ref<CircuitBreakerInstance[]>([])
const selectedInstances = ref<CircuitBreakerInstance[]>([])
const selectedEventType = ref<string>('')
const configForm = ref({
  sampleRate: 10,
  historySize: 500
})

const filterServiceType = ref<string>('')
const filterState = ref<string>('')
const keyword = ref<string>('')
const currentPage = ref(1)

const detailVisible = ref(false)
const detailRow = ref<CircuitBreakerInstance | null>(null)

const wsConnected = ref(false)
const togglingMonitor = ref(false)
const refreshing = ref(false)
const exporting = ref(false)
const updatingConfig = ref(false)
const clearingHistory = ref(false)
const loadingEvents = ref(false)
const loadingInstances = ref(false)
const resettingInstances = ref(false)
let ws: WebSocket | null = null
let reconnectTimer: number | null = null
// 主动断开标志：disconnectWebSocket 置 true，避免 close 事件再排重连
let isManualClose = false

const serviceTypes = computed<string[]>(() => {
  const types = new Set<string>()
  instances.value.forEach(item => {
    if (item.serviceType) types.add(item.serviceType)
  })
  return Array.from(types).sort()
})

const stateSummary = computed<StateSummary[]>(() => {
  const counts: Record<string, number> = { CLOSED: 0, OPEN: 0, HALF_OPEN: 0 }
  instances.value.forEach(cb => {
    if (counts[cb.state] !== undefined) {
      counts[cb.state]++
    }
  })
  const total = { state: 'TOTAL', count: instances.value.length }
  return [total, ...Object.entries(counts).map(([state, count]) => ({ state, count }))]
})

/** 摘要条的 tone 只表达真实状态（CLOSED / OPEN / HALF_OPEN），TOTAL 保持中性。 */
const toMetricItem = (summary: StateSummary): MetricStripItem => ({
  key: summary.state,
  label: stateLabel(summary.state),
  value: summary.count,
  tone:
    summary.state === 'CLOSED'
      ? 'success'
      : summary.state === 'OPEN'
        ? 'danger'
        : summary.state === 'HALF_OPEN'
          ? 'warning'
          : 'default'
})

/** 「全部」在未筛选时呈选中态；其余状态与 filterState 精确匹配。 */
const isStateSummaryActive = (state: string) =>
  state === 'TOTAL' ? filterState.value === '' : filterState.value === state

const hasActiveFilter = computed(() => Boolean(filterServiceType.value || filterState.value || keyword.value.trim()))

const filteredInstances = computed<CircuitBreakerInstance[]>(() => {
  const kw = keyword.value.trim().toLowerCase()
  return instances.value.filter(item => {
    if (filterServiceType.value && item.serviceType !== filterServiceType.value) return false
    if (filterState.value && item.state !== filterState.value) return false
    if (!kw) return true
    return [item.instanceName, item.instanceId, item.baseUrl, item.serviceType]
      .some(field => (field || '').toLowerCase().includes(kw))
  })
})

const pagedInstances = computed<CircuitBreakerInstance[]>(() => {
  const start = (currentPage.value - 1) * pageSize
  return filteredInstances.value.slice(start, start + pageSize)
})

const filteredEvents = computed(() => {
  if (!selectedEventType.value) {
    return events.value.slice(0, 50)
  }
  return events.value
    .filter(e => e.eventType === selectedEventType.value)
    .slice(0, 50)
})

const formatSampleRate = (val: number) => `${val}%`

/** 毫秒统一取整（同页数字口径：百分比 1 位、毫秒整数） */
const formatMilliseconds = (value: number | null | undefined): number => {
  const num = Number(value)
  return Number.isFinite(num) ? Math.round(num) : 0
}

const getInstanceShortName = (instanceId: string) => {
  if (!instanceId) return '-'
  const parts = instanceId.split('-')
  return parts.length > 2 ? parts.slice(0, 2).join('-') : instanceId.substring(0, 12)
}

const failureRatio = (row: CircuitBreakerInstance) => {
  if (!row.failureThreshold || row.failureThreshold <= 0) return 0
  return Math.min(100, Math.round((row.failureCount / row.failureThreshold) * 100))
}

const stateLabel = (state: string) => {
  if (state === 'TOTAL') return t('circuitBreaker.monitoring.states.total')
  switch (state) {
    case 'CLOSED':
      return t('circuitBreaker.monitoring.states.closed')
    case 'OPEN':
      return t('circuitBreaker.monitoring.states.open')
    case 'HALF_OPEN':
      return t('circuitBreaker.monitoring.states.halfOpen')
    default:
      return state
  }
}

const getStateTagType = (state: string) => {
  switch (state) {
    case 'CLOSED':
      return 'success'
    case 'OPEN':
      return 'danger'
    case 'HALF_OPEN':
      return 'warning'
    default:
      return 'info'
  }
}

const getEventTypeTagType = (eventType: string) => {
  switch (eventType) {
    case 'STATE_CHANGE':
      return 'danger'
    case 'SUCCESS':
      return 'success'
    case 'FAILURE':
      return 'warning'
    default:
      return 'info'
  }
}

const getEventTypeLabel = (eventType: string) => {
  switch (eventType) {
    case 'STATE_CHANGE':
      return t('circuitBreaker.monitoring.eventTypes.stateChange')
    case 'SUCCESS':
      return t('circuitBreaker.monitoring.eventTypes.success')
    case 'FAILURE':
      return t('circuitBreaker.monitoring.eventTypes.failure')
    default:
      return eventType
  }
}

const toggleStateFilter = (state: string) => {
  if (state === 'TOTAL') {
    filterState.value = ''
  } else {
    filterState.value = filterState.value === state ? '' : state
  }
  currentPage.value = 1
}

const clearFilters = () => {
  filterServiceType.value = ''
  filterState.value = ''
  keyword.value = ''
  currentPage.value = 1
}

const handleSelectionChange = (selection: CircuitBreakerInstance[]) => {
  selectedInstances.value = selection
}

const openDetail = (row: CircuitBreakerInstance) => {
  detailRow.value = row
  detailVisible.value = true
}

const loadStatus = async () => {
  try {
    const response = await request.get(`${apiBaseUrl}/status`)
    monitorStatus.value = response.data
    configForm.value.sampleRate = Math.round(monitorStatus.value.sampleRate * 100)
    configForm.value.historySize = monitorStatus.value.historySize
  } catch (error) {
    notifyFailure('Failed to load monitor status:', error)
  }
}

const loadInstances = async () => {
  loadingInstances.value = true
  try {
    const response = await getCircuitBreakerInstances()
    instances.value = Array.isArray(response.data) ? response.data : []
    if ((currentPage.value - 1) * pageSize >= filteredInstances.value.length) {
      currentPage.value = 1
    }
  } catch (error) {
    console.error('Failed to load circuit breaker instances:', error)
    ElMessage.error(t('circuitBreaker.monitoring.messages.loadInstancesFailed'))
  } finally {
    loadingInstances.value = false
  }
}

const loadHistory = async () => {
  loadingEvents.value = true
  try {
    const response = await request.get(`${apiBaseUrl}/history`, {
      params: { limit: 200 }
    })
    const allEvents: CircuitBreakerEvent[] = []
    Object.values(response.data as Record<string, CircuitBreakerEvent[]>).forEach((instanceEvents) => {
      allEvents.push(...instanceEvents)
    })
    allEvents.sort((a, b) => new Date(b.timestamp).getTime() - new Date(a.timestamp).getTime())
    events.value = allEvents
  } catch (error) {
    notifyFailure('Failed to load history:', error)
  } finally {
    loadingEvents.value = false
  }
}

const connectWebSocket = () => {
  isManualClose = false
  const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
  // issue #1292：令牌走 WebSocket 子协议（Sec-WebSocket-Protocol: jairrouter.v1, bearer.<jwt>），
  // 不再拼进 URL query —— URL 会落入 access log、代理日志、浏览器历史与 Referer。
  const token = localStorage.getItem('admin_token')
  const wsUrl = `${protocol}//${window.location.host}/ws/circuit-breaker-monitor`

  ws = new WebSocket(wsUrl, token ? ['jairrouter.v1', `bearer.${token}`] : [])

  ws.onopen = () => {
    wsConnected.value = true
  }

  ws.onmessage = (event) => {
    try {
      const data = JSON.parse(event.data)

      if (data.type === 'connected') {
        monitorStatus.value = data.status
      } else if (data.type === 'heartbeat') {
        // Heartbeat received
      } else {
        const newEvent: CircuitBreakerEvent = data
        events.value.unshift(newEvent)
        if (events.value.length > 100) {
          events.value.pop()
        }

        if (newEvent.eventType === 'STATE_CHANGE' && newEvent.currentState) {
          const idx = instances.value.findIndex(cb => cb.instanceId === newEvent.instanceId)
          if (idx >= 0) {
            instances.value[idx] = {
              ...instances.value[idx],
              state: newEvent.currentState,
              failureCount: newEvent.failureCount,
              successCount: newEvent.successCount,
              lastFailureTime: newEvent.currentState === 'OPEN'
                ? newEvent.timestamp
                : instances.value[idx].lastFailureTime
            }
          }
        }
      }
    } catch (error) {
      console.error('Failed to parse WebSocket message:', error)
    }
  }

  ws.onclose = () => {
    wsConnected.value = false
    if (isManualClose) return
    reconnectTimer = window.setTimeout(() => {
      connectWebSocket()
    }, 3000)
  }

  ws.onerror = (error) => {
    if (isManualClose) return
    console.error('WebSocket error:', error)
  }
}

const disconnectWebSocket = () => {
  isManualClose = true
  if (reconnectTimer) {
    clearTimeout(reconnectTimer)
    reconnectTimer = null
  }
  if (ws) {
    ws.close()
    ws = null
  }
}

const refreshAll = async () => {
  refreshing.value = true
  try {
    await Promise.all([loadStatus(), loadInstances(), loadHistory()])
  } finally {
    refreshing.value = false
  }
}

const handleHeaderCommand = (command: string) => {
  switch (command) {
    case 'history':
      router.push({ name: 'circuit-breaker-history' })
      break
    case 'global-config':
      router.push({ name: 'circuit-breaker-global-config' })
      break
  }
}

/**
 * 暂停 / 恢复。
 * 暂停会停掉采样与事件记录（影响运行面）⇒ 二次确认由模板里的 ConfirmAction 承担，
 * 恢复不拦、直接执行。两者共用同一个请求体，仅 action 不同。
 */
const setMonitorPaused = async (paused: boolean) => {
  togglingMonitor.value = true
  try {
    await request.post(`${apiBaseUrl}/${paused ? 'pause' : 'resume'}`)
    monitorStatus.value.paused = paused
    ElMessage.success(paused ? t('circuitBreaker.monitoring.messages.paused') : t('circuitBreaker.monitoring.messages.resumed'))
  } catch (error) {
    ElMessage.error(t('circuitBreaker.monitoring.messages.operationFailed'))
  } finally {
    togglingMonitor.value = false
  }
}

const pauseMonitoring = () => setMonitorPaused(true)
const resumeMonitoring = () => setMonitorPaused(false)

const updateSampleRate = async (value: number) => {
  updatingConfig.value = true
  try {
    await request.put(`${apiBaseUrl}/config/sample-rate`, {
      sampleRate: value / 100
    })
    monitorStatus.value.sampleRate = value / 100
    ElMessage.success(t('circuitBreaker.monitoring.messages.sampleRateUpdated', { value }))
  } catch (error) {
    ElMessage.error(t('circuitBreaker.monitoring.messages.sampleRateUpdateFailed'))
    configForm.value.sampleRate = Math.round(monitorStatus.value.sampleRate * 100)
  } finally {
    updatingConfig.value = false
  }
}

const updateHistorySize = async (value: number) => {
  updatingConfig.value = true
  try {
    await request.put(`${apiBaseUrl}/config/history-size`, {
      historySize: value
    })
    monitorStatus.value.historySize = value
    ElMessage.success(t('circuitBreaker.monitoring.messages.historySizeUpdated', { value }))
  } catch (error) {
    ElMessage.error(t('circuitBreaker.monitoring.messages.historySizeUpdateFailed'))
    configForm.value.historySize = monitorStatus.value.historySize
  } finally {
    updatingConfig.value = false
  }
}

// 清空监控历史不可恢复 ⇒ 二次确认由模板里的 ConfirmAction（danger）承担。
// 守卫见 05-traffic-governance.mjs 的 cb-clear-history:*（其中「取消不发写请求」做过 A/B 反证）。
const clearHistory = async () => {
  clearingHistory.value = true
  try {
    await request.delete(`${apiBaseUrl}/history`)
    events.value = []
    monitorStatus.value.totalSampledCount = 0
    ElMessage.success(t('circuitBreaker.monitoring.messages.historyCleared'))
  } catch (error) {
    ElMessage.error(t('circuitBreaker.monitoring.messages.clearHistoryFailed'))
  } finally {
    clearingHistory.value = false
  }
}

const handleExport = async (command: string) => {
  exporting.value = true
  try {
    const response = await request.get(`${apiBaseUrl}/export/${command}`, {
      params: { limit: 2000 },
      responseType: 'blob'
    })

    const blob = new Blob([response.data], {
      type: command === 'json' ? 'application/json' : 'text/csv'
    })
    const url = window.URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = `circuit-breaker-history.${command}`
    link.click()
    window.URL.revokeObjectURL(url)

    ElMessage.success(t('circuitBreaker.monitoring.messages.exportSuccess', { format: command.toUpperCase() }))
  } catch (error) {
    ElMessage.error(t('circuitBreaker.monitoring.messages.exportFailed'))
  } finally {
    exporting.value = false
  }
}

// 单个重置：确认由行内 ConfirmAction 承担，此函数只做「确认之后」的执行
const resetSingle = async (row: CircuitBreakerInstance) => {
  resettingInstances.value = true
  try {
    const response = await resetCircuitBreakerInstance(row.instanceId)
    const result = response.data?.data
    if (result?.persistedStateDeleted === false) {
      ElMessage.warning(t('circuitBreaker.monitoring.messages.resetPersistWarning'))
    } else {
      ElMessage.success(t('circuitBreaker.monitoring.messages.resetSuccess', {
        name: row.instanceName || row.instanceId,
        from: stateLabel(result?.previousState || row.state),
        to: stateLabel(result?.currentState || 'CLOSED')
      }))
    }
    await Promise.all([loadInstances(), loadHistory()])
  } catch (error) {
    ElMessage.error(t('circuitBreaker.monitoring.messages.resetFailed'))
  } finally {
    resettingInstances.value = false
  }
}

// 批量重置（按勾选）：确认由 ConfirmAction 承担
const resetSelected = async () => {
  const ids = selectedInstances.value.map(item => item.instanceId)
  resettingInstances.value = true
  try {
    const response = await resetCircuitBreakerInstances({ instanceIds: ids })
    const matched = response.data?.data?.matched ?? 0
    ElMessage.success(t('circuitBreaker.monitoring.messages.batchResetSuccess', { count: matched }))
    await Promise.all([loadInstances(), loadHistory()])
  } catch (error) {
    ElMessage.error(t('circuitBreaker.monitoring.messages.resetFailed'))
  } finally {
    resettingInstances.value = false
  }
}

// 批量重置（按筛选范围）：确认由 ConfirmAction 承担；payload 语义不变（空值不传）
const resetFiltered = async () => {
  const payload = {
    serviceType: filterServiceType.value || undefined,
    states: filterState.value ? [filterState.value] : undefined
  }
  resettingInstances.value = true
  try {
    const response = await resetCircuitBreakerInstances(payload)
    const matched = response.data?.data?.matched ?? 0
    ElMessage.success(t('circuitBreaker.monitoring.messages.batchResetSuccess', { count: matched }))
    selectedInstances.value = []
    await Promise.all([loadInstances(), loadHistory()])
  } catch (error) {
    ElMessage.error(t('circuitBreaker.monitoring.messages.resetFailed'))
  } finally {
    resettingInstances.value = false
  }
}

onMounted(() => {
  loadStatus()
  loadInstances()
  loadHistory()
  connectWebSocket()
})

onUnmounted(() => {
  disconnectWebSocket()
})
</script>

<style scoped>
.control-panel {
  margin-bottom: 16px;
}

.card-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.card-title {
  font-size: 16px;
  font-weight: 600;
  color: var(--ja-text-primary);
}

.config-item {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.config-item label {
  font-size: 14px;
  color: var(--ja-text-regular);
  font-weight: 500;
}

.connection-status {
  display: flex;
  align-items: center;
  gap: 16px;
  padding-top: 24px;
}

.sampled-count {
  font-size: 14px;
  color: var(--ja-text-secondary);
}

/* 摘要条：一行 4 格、中性容器；状态色只落在数值（MetricStrip tone），不再整块铺色。
   现位于页面级 #stats（PageSkeleton 自带下外边距），故不留 margin-bottom */
.summary-strip {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  border: 1px solid var(--ja-border);
  border-radius: var(--ja-radius-lg);
  background: var(--ja-paper);
  overflow: hidden;
}

.summary-card {
  min-width: 0;
  cursor: pointer;
  background: transparent;
  /* 透明下边框占位：选中时只换颜色，不产生布局跳动 */
  border-bottom: 2px solid transparent;
  transition: background-color 0.15s ease, border-color 0.15s ease;
}

.summary-card + .summary-card {
  border-left: 1px solid var(--ja-border);
}

.summary-card:hover {
  background: var(--ja-surface-2);
}

.summary-card:focus-visible {
  outline: 2px solid var(--el-color-primary);
  outline-offset: -2px;
}

.summary-card.is-active {
  border-bottom-color: var(--el-color-primary);
}

/* MetricStrip 自带外框与内边距，嵌进可点区时收敛掉，避免双层边框 */
.summary-card :deep(.metric-strip) {
  padding: 12px 16px;
  border: 0;
  border-radius: 0;
  background: transparent;
}

@media (max-width: 767px) {
  .summary-strip {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .summary-card:nth-child(2n + 1) {
    border-left: none;
  }

  .summary-card:nth-child(n + 3) {
    border-top: 1px solid var(--ja-border);
  }
}

/* 批量重置操作行：筛选已迁到页面工具栏，这里只留破坏性操作并靠右 */
.instance-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: flex-end;
  gap: 12px;
  margin-bottom: 12px;
}

.instances-table {
  width: 100%;
}

.instance-name {
  font-weight: 500;
}

.instance-id {
  font-family: monospace;
  font-size: 12px;
}

.ratio-cell {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
}

.muted {
  color: var(--el-text-color-placeholder);
}

.pagination {
  display: flex;
  justify-content: flex-end;
  margin-top: 12px;
}

.drawer-hint {
  margin: 16px 0;
  font-size: 13px;
  color: var(--el-text-color-secondary);
  line-height: 1.6;
}

.events-card {
  box-shadow: 0 6px 20px rgba(15, 23, 42, 0.06);
  border-radius: 12px;
}

.events-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.table-scroll {
  width: 100%;
  overflow-x: auto;
}

.scroll-hint {
  display: none;
  margin: 8px 0 0;
  font-size: 12px;
  color: var(--ja-ink-3);
}

@media (max-width: 767px) {
  .scroll-hint {
    display: block;
  }
}

.events-table {
  width: 100%;
}
</style>
