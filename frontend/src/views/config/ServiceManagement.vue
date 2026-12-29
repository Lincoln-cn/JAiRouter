<template>
  <PageSkeleton :title="t('service.title')">
    <template #actions>
      <!-- 2026-11-18 统一列表页口径：actions 区只放一个主操作；版本历史属于次要跳转，移到工具栏 -->
      <el-tooltip v-if="availableTypes.length === 0" :content="t('service.allTypesAdded')" placement="left">
        <el-button type="primary" v-permission="'config:services:write'" @click="handleAddService" :disabled="availableTypes.length === 0" size="default">
          <el-icon><Plus /></el-icon>
          {{ t('service.addService') }}
        </el-button>
      </el-tooltip>
      <el-button v-else type="primary" v-permission="'config:services:write'" @click="handleAddService" size="default">
        <el-icon><Plus /></el-icon>
        {{ t('service.addService') }}
      </el-button>
    </template>

    <template #stats>
      <MetricStrip :items="metricItems" :loading="loading" :columns="4" />
    </template>

    <template #toolbar>
      <el-input
        v-model="searchQuery"
        :placeholder="t('service.searchPlaceholder')"
        clearable
        size="default"
        class="search-input"
        @clear="handleSearchClear"
        @keyup.enter="applySearch"
      >
        <template #prefix>
          <el-icon><Search /></el-icon>
        </template>
      </el-input>

      <el-select
        v-model="filterLoadBalance"
        :placeholder="t('service.filters.loadBalance')"
        clearable
        size="default"
        class="filter-select"
      >
        <el-option :label="t('service.filters.all')" value=""></el-option>
        <el-option :label="t('service.loadBalance.random')" value="random" />
        <el-option :label="t('service.loadBalance.roundRobin')" value="round-robin" />
        <el-option :label="t('service.loadBalance.leastConnections')" value="least-connections" />
        <el-option :label="t('service.loadBalance.ipHash')" value="ip-hash" />
        <el-option :label="t('service.loadBalance.consistentHash')" value="consistent-hash" />
        <el-option :label="t('service.loadBalance.latency')" value="latency" />
        <el-option :label="t('service.loadBalance.costAware')" value="cost-aware" />
      </el-select>

      <el-select
        v-model="filterAdapter"
        :placeholder="t('service.filters.adapter')"
        clearable
        size="default"
        class="filter-select adapter-filter"
      >
        <el-option
          v-for="a in uniqueAdapters"
          :key="a"
          :label="a || t('service.unset')"
          :value="a"
        />
      </el-select>

      <!-- 工具栏口径：筛选 → 刷新 → 次要动作（版本历史是跨页跳转，不属于主操作） -->
      <el-button size="default" class="refresh-button" :loading="loading" @click="handleRefresh">
        <el-icon><Refresh /></el-icon>
        {{ t('service.refresh') }}
      </el-button>
      <el-button type="info" plain size="default" @click="router.push({ name: 'version-management' })">
        <el-icon><Document /></el-icon>
        {{ t('service.actions.versionHistory') }}
      </el-button>
    </template>

    <!-- 4 步引导条默认展示；老用户可关闭（localStorage: ja-services-guide-dismissed），关闭后不再占位。
         引导属于一次性提示，不占指标位：放在指标区之下、内容之上 -->
    <div v-if="!guideDismissed" class="guide-bar">
      <OnboardingSteps :current-step="2" />
      <div class="guide-bar-footer">
        <el-button link size="small" class="guide-dismiss" @click="dismissGuide">
          {{ t('service.guideDismiss') }}
        </el-button>
      </div>
    </div>

    <el-alert
      v-if="errorMessage"
      :title="errorMessage"
      type="error"
      show-icon
      closable
      @close="errorMessage = ''"
      class="error-alert"
    />

    <el-skeleton :loading="loading && services.length === 0" :rows="6" animated>
      <template #template>
        <el-skeleton-item variant="h2" style="width: 40%; margin-bottom: 12px;" />
        <el-skeleton-item style="height: 42px; margin-bottom: 12px;" />
        <el-skeleton-item style="height: 300px" />
      </template>

      <template #default>
        <el-table
          :data="paginatedServices"
          style="width: 100%"
          v-loading="loading"
          :element-loading-text="t('service.loading')"
          class="service-table"
          :row-key="rowKey"
          border
          fit
        >
          <el-table-column prop="type" :label="t('service.table.serviceType')" sortable min-width="140">
            <template #default="scope">
              <router-link
                :to="{ name: 'instance-management', query: { serviceType: scope.row.type } }"
                class="cell-link"
                @click.stop
              >
                {{ serviceTypeLabel(scope.row.type) }}
              </router-link>
            </template>
          </el-table-column>

          <el-table-column prop="adapter" :label="t('service.table.adapter')" sortable min-width="160">
            <template #default="scope">
              <el-tooltip :content="scope.row.adapter || t('service.unset')" placement="top">
                <router-link
                  v-if="scope.row.adapter"
                  :to="{ name: 'adapter-management' }"
                  class="cell-link"
                  @click.stop
                >
                  {{ scope.row.adapter }}
                </router-link>
                <!-- 唯一保留的中性 chip：标记「未设置」这一状态，不带色彩语义 -->
                <el-tag v-else type="info" effect="plain" size="small" class="unset-chip">
                  {{ t('service.unset') }}
                </el-tag>
              </el-tooltip>
            </template>
          </el-table-column>

          <el-table-column prop="loadBalanceType" :label="t('service.table.loadBalanceType')" sortable min-width="150">
            <template #default="scope">
              <span class="cell-text">{{ formatLoadBalanceType(scope.row.loadBalanceType) }}</span>
            </template>
          </el-table-column>

          <!-- issue #1129：粘性开启且实例数>1 时提示「不会分流」，单实例或无粘性保持安静 -->
          <el-table-column :label="t('service.table.sticky')" width="130" align="center">
            <template #default="scope">
              <el-tooltip
                v-if="scope.row.stickyEnabled && (scope.row.instanceCount || 0) > 1"
                :content="t('service.sticky.listHint', { count: scope.row.instanceCount })"
                placement="top"
              >
                <el-tag type="warning" effect="plain" size="small">
                  {{ t('service.sticky.notSpreading') }}
                </el-tag>
              </el-tooltip>
              <span v-else class="cell-text">—</span>
            </template>
          </el-table-column>

          <el-table-column :label="t('service.table.actions')" fixed="right" width="140">
            <template #default="scope">
              <el-button
                link
                type="primary"
                size="small"
                v-permission="'config:services:write'"
                @click="handleEdit(scope.row)"
              >
                {{ t('service.edit') }}
              </el-button>

              <!-- 删除二次确认统一走 ConfirmAction（不再弹消息框），文案带对象名 -->
              <ConfirmAction
                :title="t('service.deleteDialog.message', { type: serviceTypeLabel(scope.row.type) })"
                :width="280"
                type="danger"
                :confirm-text="t('service.confirm')"
                :cancel-text="t('service.cancel')"
                :loading="deletingType === scope.row.type"
                :disabled="deletingType === scope.row.type"
                @confirm="handleDelete(scope.row)"
              >
                <el-button
                  link
                  size="small"
                  v-permission="'config:services:write'"
                >
                  {{ t('service.delete') }}
                </el-button>
              </ConfirmAction>
            </template>
          </el-table-column>
          <!-- 空态统一走 EmptyState（口径：集合页空态不得直写 el-empty）；
               放在表格 #empty 槽内，并区分「还没有数据」与「筛选无结果」 -->
          <template #empty>
            <EmptyState
              icon="Files"
              :title="hasActiveFilters ? t('service.table.notFound') : t('service.emptyTitle')"
              :description="hasActiveFilters ? t('service.table.notFoundHint') : t('service.emptyDescription')"
            >
              <template #actions>
                <el-button v-if="hasActiveFilters" size="default" @click="clearFilters">
                  {{ t('service.table.clearFilters') }}
                </el-button>
                <el-button
                  v-else
                  type="primary"
                  size="default"
                  v-permission="'config:services:write'"
                  :disabled="availableTypes.length === 0"
                  @click="handleAddService"
                >
                  <el-icon><Plus /></el-icon>
                  {{ t('service.addService') }}
                </el-button>
              </template>
            </EmptyState>
          </template>
        </el-table>
      </template>
    </el-skeleton>

    <template #footer>
      <div class="table-footer" v-if="services.length > 0">
        <div class="footer-info">
          {{ t('service.table.summary', { count: filteredServices.length, current: currentPage, total: totalPages }) }}
        </div>
        <div class="footer-actions">
          <el-pagination
            v-model:current-page="currentPage"
            :page-size="pageSize"
            :total="filteredServices.length"
            layout="prev, pager, next, sizes, jumper"
            :page-sizes="[5, 10, 20, 50]"
            @size-change="handleSizeChange"
            @current-change="handlePageChange"
          />
        </div>
      </div>
    </template>
  </PageSkeleton>

  <!-- 新建/编辑服务抽屉：单实例，mode 区分 create / edit（普通 520、字段多 640、窄屏 100%） -->
  <el-drawer
    v-model="dialogVisible"
    :title="drawerTitle"
    :size="drawerSize"
    direction="rtl"
    :close-on-click-modal="false"
    destroy-on-close
    class="service-drawer"
  >
    <!-- 提交失败的错误留在抽屉内展示，已填内容不清空 -->
    <el-alert
      v-if="submitError"
      :title="submitError"
      type="error"
      show-icon
      closable
      class="drawer-error"
      @close="submitError = ''"
    />

    <el-form
      :model="form"
      label-width="140px"
      ref="formRef"
      :rules="rules"
      v-loading="configLoading"
    >
      <el-form-item :label="t('service.form.serviceType')" prop="type">
        <!-- 编辑时显示不可编辑的输入，添加时显示只包含未添加类型的下拉 -->
        <el-select
          v-if="!isEdit"
          v-model="form.type"
          :placeholder="t('service.form.selectServiceType')"
          size="large"
          style="width: 100%"
        >
          <el-option
            v-for="st in availableTypes"
            :key="st"
            :label="serviceTypeLabel(st)"
            :value="st"
          />
        </el-select>

        <el-input v-else v-model="form.type" disabled size="large" />
      </el-form-item>

      <el-form-item :label="t('service.form.adapter')" prop="adapter">
        <el-select
          v-model="form.adapter"
          :placeholder="t('service.form.selectAdapter')"
          size="large"
          style="width: 100%"
          clearable
          filterable
        >
          <el-option
            v-for="adapter in adapters"
            :key="adapter.name"
            :label="adapter.name"
            :value="adapter.name"
          />
        </el-select>
      </el-form-item>

      <el-form-item :label="t('service.form.loadBalanceType')" prop="loadBalance.type">
        <el-select
          v-model="form.loadBalance.type"
          :placeholder="t('service.form.selectLoadBalance')"
          style="width: 100%"
          size="large"
        >
          <el-option :label="t('service.loadBalance.random')" value="random" />
          <el-option :label="t('service.loadBalance.roundRobin')" value="round-robin" />
          <el-option :label="t('service.loadBalance.leastConnections')" value="least-connections" />
          <el-option :label="t('service.loadBalance.ipHash')" value="ip-hash" />
        </el-select>
      </el-form-item>

      <el-form-item :label="t('service.form.description')" prop="description">
        <el-input
          type="textarea"
          v-model="form.description"
          :placeholder="t('service.form.descriptionPlaceholder')"
          rows="3"
        />
      </el-form-item>
      
      <!-- 会话粘性（issue #1095）：多实例时把同一主体+同一模型固定到同一实例 -->
      <el-form-item :label="t('service.sticky.enable')">
        <el-switch v-model="form.sticky.enabled" :active-text="t('service.enabled')" :inactive-text="t('service.disabled')" />
        <div class="sticky-hint">{{ t('service.sticky.hint') }}</div>
      </el-form-item>

      <!-- 粘性粒度（issue #1128）：只在开启时显示；关闭时保持原值，避免把服务端的 tenant 打回默认 -->
      <el-form-item v-if="form.sticky.enabled" :label="t('service.sticky.scope')">
        <el-select v-model="form.sticky.affinityKeyScope" :placeholder="t('service.sticky.selectScope')">
          <el-option :label="t('service.sticky.scopeTenantModel')" value="tenant_model" />
          <el-option :label="t('service.sticky.scopeTenant')" value="tenant" />
        </el-select>
        <div class="sticky-hint">{{ t('service.sticky.scopeHint') }}</div>
      </el-form-item>

      <!-- 服务级别限流配置 -->
      <el-divider content-position="left">{{ t('service.rateLimit.section') }}</el-divider>
      <el-form-item :label="t('service.rateLimit.enable')">
        <el-switch v-model="form.rateLimit.enabled" :active-text="t('service.enabled')" :inactive-text="t('service.disabled')" />
      </el-form-item>
      
      <div v-if="form.rateLimit.enabled">
        <el-row :gutter="20">
          <el-col :span="12">
            <el-form-item :label="t('service.rateLimit.algorithm')">
              <el-select v-model="form.rateLimit.algorithm" :placeholder="t('service.rateLimit.selectAlgorithm')">
                <el-option :label="t('service.rateLimit.tokenBucket')" value="token-bucket" />
                <el-option :label="t('service.rateLimit.leakyBucket')" value="leaky-bucket" />
                <el-option :label="t('service.rateLimit.slidingWindow')" value="sliding-window" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item :label="t('service.rateLimit.scope')">
              <el-select v-model="form.rateLimit.scope" :placeholder="t('service.rateLimit.selectScope')" disabled>
                <el-option :label="t('service.rateLimit.serviceScope')" value="service" />
              </el-select>
            </el-form-item>
          </el-col>
        </el-row>
        
        <el-row :gutter="20">
          <el-col :span="12">
            <el-form-item :label="t('service.rateLimit.capacity')">
              <el-input-number v-model="form.rateLimit.capacity" :min="1" :max="10000" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item :label="t('service.rateLimit.rate')">
              <el-input-number v-model="form.rateLimit.rate" :min="1" :max="10000" />
            </el-form-item>
          </el-col>
        </el-row>
        
        <el-row :gutter="20">
          <el-col :span="12">
            <el-form-item :label="t('service.rateLimit.key')">
              <el-input v-model="form.rateLimit.key" :placeholder="t('service.rateLimit.keyPlaceholder')" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item :label="t('service.rateLimit.clientIp')">
              <el-switch v-model="form.rateLimit.clientIpEnable" :active-text="t('service.enabled')" :inactive-text="t('service.disabled')" />
            </el-form-item>
          </el-col>
        </el-row>
      </div>
      
      <!-- 服务级别熔断器配置 -->
      <el-divider content-position="left">{{ t('service.circuitBreaker.section') }}</el-divider>
      <el-form-item :label="t('service.circuitBreaker.enable')">
        <el-switch v-model="form.circuitBreaker.enabled" :active-text="t('service.enabled')" :inactive-text="t('service.disabled')" />
      </el-form-item>
      
      <div v-if="form.circuitBreaker.enabled">
        <el-row :gutter="20">
          <el-col :span="12">
            <el-form-item :label="t('service.circuitBreaker.failureThreshold')">
              <el-input-number v-model="form.circuitBreaker.failureThreshold" :min="1" :max="100" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item :label="t('service.circuitBreaker.timeoutMs')">
              <el-input-number v-model="form.circuitBreaker.timeout" :min="1000" :max="300000" />
            </el-form-item>
          </el-col>
        </el-row>
        
        <el-row :gutter="20">
          <el-col :span="12">
            <el-form-item :label="t('service.circuitBreaker.successThreshold')">
              <el-input-number v-model="form.circuitBreaker.successThreshold" :min="1" :max="100" />
            </el-form-item>
          </el-col>
        </el-row>
      </div>
    </el-form>

    <template #footer>
      <div class="drawer-footer">
        <el-button size="large" :disabled="submitting" @click="closeDrawer">{{ t('service.cancel') }}</el-button>
        <el-button
          type="primary"
          size="large"
          v-permission="'config:services:write'"
          :loading="submitting"
          :disabled="submitting"
          @click="handleSave"
        >
          {{ t('service.save') }}
        </el-button>
      </div>
    </template>
  </el-drawer>
</template>

<script setup lang="ts">
import { ref, onMounted, reactive, computed, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElNotification } from 'element-plus'
import type { AdapterInfo } from '@/api/adapter'
import type { ServiceConfigEntry } from '@/types/common'
import { getErrorMessage } from '@/utils/error'
import { SERVICE_TYPE_LABELS, COMMON_SERVICE_TYPES } from '@/constants/serviceTypes'
import type { FormInstance, FormRules } from 'element-plus'
import {
  getAllServicesWithConfig,
  // 添加新导入
  getServiceConfig,
  createService,
  updateServiceConfig,
  deleteService,
  getAdapters,
  getServiceRateLimit,
  updateServiceRateLimit,
  type ServiceRateLimitConfig,
} from '@/api/service'
import PageSkeleton from '@/components/PageSkeleton.vue'
import ConfirmAction from '@/components/ConfirmAction.vue'
import EmptyState from '@/components/EmptyState.vue'
import MetricStrip from '@/components/MetricStrip.vue'
import type { MetricStripItem } from '@/components/MetricStrip.vue'
import { useViewport } from '@/composables/useViewport'
import OnboardingSteps from './adapter/OnboardingSteps.vue'
import { firstInvalidServiceRateLimitField } from './serviceRateLimitValidation'

const route = useRoute()
const router = useRouter()
const { t } = useI18n()

// 支持的服务类型列表（保持原有）
const supportedTypes: string[] = [
  ...COMMON_SERVICE_TYPES
]

// 服务定义
interface Service {
  type: string
  adapter: string
  loadBalanceType: string
  description?: string
  // issue #1129：列表页要能一眼看出「粘性开启 + 多实例」= 不会按策略分流
  stickyEnabled?: boolean
  instanceCount?: number
}

// 表单定义
interface ServiceForm {
  type: string
  adapter: string
  loadBalance: {
    type: string
  }
  description: string
  // 添加服务级别的限流和熔断配置
  rateLimit: {
    enabled: boolean
    algorithm: string
    capacity: number
    rate: number
    scope: string
    key: string
    clientIpEnable: boolean
  }
  circuitBreaker: {
    enabled: boolean
    failureThreshold: number
    timeout: number
    successThreshold: number
  }
  /**
   * 会话粘性（issue #1095）。3.8.6 起服务器侧缺省关闭，开启后多实例不再按策略分摊。
   * 表现为「加实例、切策略，路由却始终落在同一实例」。
   */
  sticky: {
    enabled: boolean
    affinityKeyScope: string
  }
}

// 状态管理
const services = ref<Service[]>([])
const loading = ref(false)
// 抽屉内的配置拉取 loading 与提交 loading 分开：提交期间表单要保留已填内容
const configLoading = ref(false)
const submitting = ref(false)
const dialogVisible = ref(false)
// 服务端限流原始 map 中界面未展示的字段（如 warmUpPeriod / keyDimension）。
// 第二次 canonical PUT 会整体替换 rateLimit 块，这里原样带回，避免保存时被静默抹掉。
const rateLimitExtraFields = ref<Record<string, unknown>>({})
const RATE_LIMIT_FORM_KEYS = new Set([
  'enabled', 'algorithm', 'capacity', 'rate', 'scope', 'key', 'clientIpEnable'
])
// 单实例抽屉：create / edit 两态，标题由 drawerTitle 派生
const drawerMode = ref<'create' | 'edit'>('create')
const submitError = ref('')
const deletingType = ref('')
const isEdit = computed(() => drawerMode.value === 'edit')
const errorMessage = ref('')
const formRef = ref<FormInstance>()
const searchQuery = ref('')
const filterLoadBalance = ref('')
const filterAdapter = ref<string | undefined>(undefined)
const currentPage = ref(1)
const pageSize = ref(20)

// 抽屉尺寸：普通 640（字段多：限流 + 熔断 + 粘性），窄屏 100%
const { isNarrow } = useViewport()
const drawerSize = computed(() => (isNarrow.value ? '100%' : '640px'))
const drawerTitle = computed(() =>
  drawerMode.value === 'create'
    ? t('service.createTitle')
    : t('service.editTitle', { type: serviceTypeLabel(form.type) })
)

// 行数型指标：服务总数 / 已绑定适配器 / 实例总数 / 粘性未分流（后者只在出现时用警示色）
const metricItems = computed<MetricStripItem[]>(() => {
  const list = services.value
  const stickyNotSpreading = list.filter(
    (item) => item.stickyEnabled && (item.instanceCount || 0) > 1
  ).length
  return [
    { key: 'total', label: t('service.metrics.total'), value: list.length },
    {
      key: 'adapter',
      label: t('service.metrics.withAdapter'),
      value: list.filter((item) => Boolean(item.adapter)).length
    },
    {
      key: 'instances',
      label: t('service.metrics.instances'),
      value: list.reduce((sum, item) => sum + (item.instanceCount || 0), 0)
    },
    {
      key: 'stickyNotSpreading',
      label: t('service.metrics.stickyNotSpreading'),
      value: stickyNotSpreading,
      tone: stickyNotSpreading > 0 ? 'warning' : 'default'
    }
  ]
})

// 空态文案：有筛选条件时说「未找到」，无筛选时说「还没有服务」
const hasActiveFilters = computed(() =>
  Boolean((searchQuery.value || '').trim() || filterLoadBalance.value || filterAdapter.value)
)

// 引导条关闭状态（老用户不再需要 4 步引导）：仅记在本地，默认展示
const GUIDE_DISMISS_KEY = 'ja-services-guide-dismissed'

const readGuideDismissed = (): boolean => {
  try {
    return window.localStorage.getItem(GUIDE_DISMISS_KEY) === '1'
  } catch {
    // 隐私模式/禁用存储时按「未关闭」处理，不影响功能
    return false
  }
}

const guideDismissed = ref(readGuideDismissed())

const dismissGuide = () => {
  guideDismissed.value = true
  try {
    window.localStorage.setItem(GUIDE_DISMISS_KEY, '1')
  } catch {
    // 写不进去也不影响本次会话的关闭效果
  }
}

// v2.10.4: SERVICE_TYPE_LABELS 值 = 顶层 serviceTypes.* i18n key，渲染点用 t() 翻译；未知类型回退原值
const serviceTypeMap: Record<string, string> = SERVICE_TYPE_LABELS as Record<string, string>

// 服务类型显示名（未知类型回退原值）
const serviceTypeLabel = (type: string): string => {
  const key = serviceTypeMap[type]
  return key ? t(key) : type
}

// 服务数据缓存
/**
 * 页面级缓存条目（#523）：`data` 是服务列表或单服务配置，`timestamp` 用于 30s 过期判断。
 * 两种用途共用一张表，故 `data` 只能是 unknown，读取处按用途收窄（不用 any）。
 */
interface ServiceCacheEntry {
  data: unknown
  timestamp: number
}

const serviceCache = ref<Record<string, ServiceCacheEntry>>({})
// 适配器数据缓存
const adaptersCache = ref<AdapterInfo[]>([])
// 请求防抖定时器
let fetchTimer: ReturnType<typeof setTimeout> | null = null

// 表单数据
const form = reactive<ServiceForm>({
  type: '',
  adapter: '',
  loadBalance: { type: 'random' },
  description: '',
  // 初始化服务级别的限流和熔断配置
  rateLimit: {
    enabled: false,
    algorithm: 'token-bucket',
    capacity: 100,
    rate: 10,
    scope: 'service', // 服务级别
    key: '',
    clientIpEnable: false
  },
  circuitBreaker: {
    enabled: false,
    failureThreshold: 5,
    timeout: 60000,
    successThreshold: 2
  },
  // #1095 / 3.8.6：默认与服务器一致（关闭）；此时多实例按负载均衡策略分流
  sticky: {
    enabled: false,
    affinityKeyScope: 'tenant_model'
  }
})

// 验证规则（v2.10.3: computed 化，语言切换后校验文案即时更新）
const rules = computed<FormRules<ServiceForm>>(() => ({
  type: [
    { required: true, message: t('service.form.selectServiceType'), trigger: 'change' }
  ],
  adapter: [
    { required: true, message: t('service.form.selectAdapter'), trigger: 'change' }
  ],
  'loadBalance.type': [
    { required: true, message: t('service.form.selectLoadBalance'), trigger: 'change' }
  ]
}))

// 修复表格行键的类型问题
const rowKey = (row: Service) => row.type

const formatLoadBalanceType = (type: string) => {
  switch (type) {
    case 'random': return t('service.loadBalance.random')
    case 'round-robin': return t('service.loadBalance.roundRobin')
    case 'least-connections': return t('service.loadBalance.leastConnections')
    case 'ip-hash': return t('service.loadBalance.ipHash')
    default: return type
  }
}

function debounce<T extends (...args: never[]) => void>(fn: T, wait = 300) {
  let timeout: ReturnType<typeof setTimeout> | null = null
  return (...args: Parameters<T>) => {
    if (timeout) clearTimeout(timeout)
    timeout = setTimeout(() => fn(...args), wait)
  }
}

const applySearch = debounce(() => { currentPage.value = 1 }, 350)
const handleSearchClear = () => { currentPage.value = 1 }

// 空态里的「清除筛选」：一次清掉关键字、负载均衡与适配器筛选
const clearFilters = () => {
  searchQuery.value = ''
  filterLoadBalance.value = ''
  filterAdapter.value = ''
  currentPage.value = 1
}

// 添加适配器相关数据
const adapters = ref<AdapterInfo[]>([])

// 计算当前尚未被添加的类型
const availableTypes = computed(() => {
  const added = new Set(services.value.map(s => s.type))
  return supportedTypes.filter(t => !added.has(t))
})

const uniqueAdapters = computed(() => {
  const set = new Set<string>()
  services.value.forEach(s => set.add(s.adapter || ''))
  return Array.from(set)
})

const filteredServices = computed(() => {
  const q = (searchQuery.value || '').trim().toLowerCase()
  return services.value.filter(s => {
    if (filterLoadBalance.value && s.loadBalanceType !== filterLoadBalance.value) return false
    if (filterAdapter.value !== undefined && filterAdapter.value !== '' && s.adapter !== filterAdapter.value) return false
    if (!q) return true
    return (
      s.type.toLowerCase().includes(q) ||
      (s.adapter && s.adapter.toLowerCase().includes(q)) ||
      (s.description && s.description.toLowerCase().includes(q))
    )
  })
})

const totalPages = computed(() => Math.max(1, Math.ceil(filteredServices.value.length / pageSize.value)))
const paginatedServices = computed(() => {
  const start = (currentPage.value - 1) * pageSize.value
  return filteredServices.value.slice(start, start + pageSize.value)
})

watch([filteredServices, pageSize], () => {
  if (currentPage.value > totalPages.value) currentPage.value = totalPages.value
})

// Cross-link: 从路由 query 中读取 serviceType，设置搜索过滤
watch(() => route.query.serviceType, (val) => {
  if (val && typeof val === 'string') {
    searchQuery.value = val
    currentPage.value = 1
  }
}, { immediate: true })

// 获取服务数据（带缓存和防抖）
const fetchServices = async () => {
  // 清除之前的定时器
  if (fetchTimer) {
    clearTimeout(fetchTimer)
  }
  
  // 设置新的定时器（防抖）
  fetchTimer = setTimeout(async () => {
    loading.value = true
    errorMessage.value = ''
    try {
      // 检查缓存
      const cacheKey = 'services_data'
      const cachedData = serviceCache.value[cacheKey]
      if (cachedData && Date.now() - cachedData.timestamp < 30000) { // 30秒内使用缓存
        // 该 key 只存服务列表（写入处见下方 `serviceCache.value[cacheKey] = { data: [...serviceList] }`）
        services.value = [...(cachedData.data as Service[])]
        loading.value = false
        return
      }
      
      // 并行获取所有服务配置和适配器列表（优化：使用单个请求获取所有服务配置）
      const [servicesResponse, adaptersResponse] = await Promise.all([
        getAllServicesWithConfig(), // 使用优化接口
        getAdapters()
      ])
      
      // 处理适配器数据
      if (adaptersResponse.data?.success) {
        const adapterData = adaptersResponse.data.data || []
        adapters.value = adapterData
        // 缓存适配器数据
        adaptersCache.value = adapterData
      } else {
        // 使用缓存的适配器数据
        if (adaptersCache.value.length > 0) {
          adapters.value = [...adaptersCache.value]
        }
        ElNotification({ 
          title: t('service.messages.warning'), 
          message: t('service.messages.fetchAdaptersFailed', { message: adaptersResponse.data?.message || t('service.messages.unknownError') }), 
          type: 'warning', 
          duration: 3000 
        })
      }
      
      // 处理服务数据（优化：单次请求获取所有服务配置）
      if (servicesResponse.data?.success) {
        const servicesData: Record<string, ServiceConfigEntry> = servicesResponse.data.data || {}
        const serviceList: Service[] = []

        // 遍历所有服务类型并构建服务列表
        for (const [type, cfg] of Object.entries(servicesData)) {
          const serviceData = {
            type,
            adapter: cfg.adapter || '',
            loadBalanceType: cfg.loadBalance?.type || 'random',
            description: cfg.description || '',
            stickyEnabled: cfg.sticky?.enabled === true,
            instanceCount: (cfg.instances || []).length
          }
          serviceList.push(serviceData)
          
          // 缓存服务配置
          const serviceCacheKey = `service_config_${type}`
          serviceCache.value[serviceCacheKey] = {
            data: serviceData,
            timestamp: Date.now()
          }
        }

        serviceList.sort((a, b) => a.type.localeCompare(b.type))
        services.value = serviceList
        // 缓存服务列表
        serviceCache.value[cacheKey] = {
          data: [...serviceList],
          timestamp: Date.now()
        }
      } else {
        const errorMsg = servicesResponse.data?.message || t('service.messages.fetchServicesFailed')
        errorMessage.value = errorMsg
        ElMessage.error(errorMsg)
      }
    } catch (error) {
      console.error('获取服务列表失败:', error)
      const errorMsg = getErrorMessage(error) || t('service.messages.networkError')
      errorMessage.value = errorMsg
      ElMessage.error(errorMsg)
    } finally {
      loading.value = false
    }
  }, 300) // 300ms防抖延迟
}

// 刷新：清掉列表缓存后重取（工具栏「筛选 → 刷新」口径）
const handleRefresh = async () => {
  delete serviceCache.value['services_data']
  if (fetchTimer) {
    clearTimeout(fetchTimer)
    fetchTimer = null
  }
  await fetchServices()
  ElMessage.success(t('service.messages.refreshed'))
}

// 打开抽屉：新建
const handleAddService = () => {
  // 如果没有可添加类型，提示并返回（防止打开空选择框）
  if (availableTypes.value.length === 0) {
    ElMessage.info(t('service.allTypesAdded'))
    return
  }

  rateLimitExtraFields.value = {}
  drawerMode.value = 'create'
  submitError.value = ''
  form.type = '' // 由下拉选择填入
  form.adapter = ''
  form.loadBalance.type = 'random'
  form.description = ''
  form.sticky.enabled = false
  form.sticky.affinityKeyScope = 'tenant_model'
  dialogVisible.value = true
}

// 打开抽屉：编辑（先拉配置，成功才打开，避免出现半空的抽屉）
const handleEdit = async (row: Service) => {
  drawerMode.value = 'edit'
  submitError.value = ''
  rateLimitExtraFields.value = {}
  configLoading.value = true
  try {
    const response = await getServiceConfig(row.type)
    if (response.data?.success) {
      const cfg = response.data.data || {}
      form.type = row.type
      form.adapter = cfg.adapter || row.adapter || ''
      form.loadBalance.type = cfg.loadBalance?.type || row.loadBalanceType || 'random'
      form.description = cfg.description || ''
      // 添加服务级别的限流和熔断配置
      form.rateLimit = {
        enabled: cfg.rateLimit?.enabled || false,
        algorithm: cfg.rateLimit?.algorithm || 'token-bucket',
        capacity: cfg.rateLimit?.capacity || 100,
        rate: cfg.rateLimit?.rate || 10,
        scope: cfg.rateLimit?.scope || 'service',
        key: cfg.rateLimit?.key || '',
        clientIpEnable: cfg.rateLimit?.clientIpEnable || false
      }
      form.circuitBreaker = {
        enabled: cfg.circuitBreaker?.enabled || false,
        failureThreshold: cfg.circuitBreaker?.failureThreshold || 5,
        timeout: cfg.circuitBreaker?.timeout || 60000,
        successThreshold: cfg.circuitBreaker?.successThreshold || 2
      }
      // #1095 / 3.8.6：配置里没有 sticky 时按服务器默认值（关闭）显示，避免开关状态与真实行为相反
      form.sticky = {
        enabled: cfg.sticky?.enabled === true,
        affinityKeyScope: cfg.sticky?.affinityKeyScope || 'tenant_model'
      }
      // v2.8.8: 从 ratelimit 端点加载 canonical 格式的限流配置(覆盖通用配置里可能缺失的字段)
      const rateLimitRes = await getServiceRateLimit(row.type)
      const rl = rateLimitRes.data?.data
      if (rl && Object.keys(rl).length > 0) {
        rateLimitExtraFields.value = Object.fromEntries(
          Object.entries(rl).filter(([key, value]) => !RATE_LIMIT_FORM_KEYS.has(key) && value !== undefined)
        )
        form.rateLimit = {
          enabled: rl.enabled ?? false,
          algorithm: rl.algorithm || 'token-bucket',
          capacity: rl.capacity || 100,
          rate: rl.rate || 10,
          scope: rl.scope || 'service',
          key: rl.key || '',
          clientIpEnable: rl.clientIpEnable || false
        }
      }
      dialogVisible.value = true
    } else {
      ElMessage.error(response.data?.message || t('service.messages.fetchConfigFailed'))
    }
  } catch (error) {
    console.error('获取服务配置失败:', error)
    ElMessage.error(getErrorMessage(error) || t('service.messages.networkError'))
  } finally {
    configLoading.value = false
  }
}

// 删除（二次确认由 ConfirmAction 承担，此处只做「确认后」的提交）
const handleDelete = async (row: Service) => {
  deletingType.value = row.type
  try {
    const response = await deleteService(row.type)
    if (response.data?.success) {
      ElMessage.success(t('service.messages.deleteSuccess'))
      await fetchServices()
    } else {
      ElMessage.error(response.data?.message || t('service.messages.deleteFailed'))
    }
  } catch (error) {
    console.error('删除服务失败:', error)
    ElMessage.error(getErrorMessage(error) || t('service.messages.networkError'))
  } finally {
    deletingType.value = ''
  }
}

// 关闭抽屉：提交中不允许关闭，避免请求还在飞就丢了上下文
const closeDrawer = () => {
  if (submitting.value) return
  dialogVisible.value = false
  if (formRef.value) formRef.value.clearValidate()
}

const handleSave = async () => {
  if (!formRef.value || submitting.value) return
  submitError.value = ''
  // 校验通过才提交；校验失败只在抽屉内提示，不清空已填内容
  try {
    await formRef.value.validate()
  } catch {
    submitError.value = t('service.form.validationFailed')
    return
  }
  submitting.value = true
  try {
    // #2075：关闭总开关只表示停用，不能清掉已配置的参数或界面未展示的字段。
    // 通用配置首次 PUT 与 canonical 限流 PUT 共用同一份完整载荷，保持停用前后的配置一致。
    const rateLimitPayload: ServiceRateLimitConfig & Record<string, unknown> = {
      ...rateLimitExtraFields.value,
      enabled: form.rateLimit.enabled,
      algorithm: form.rateLimit.algorithm,
      capacity: form.rateLimit.capacity,
      rate: form.rateLimit.rate,
      scope: form.rateLimit.scope,
      key: form.rateLimit.key,
      clientIpEnable: form.rateLimit.clientIpEnable
    }
    // #2101：先拦截非法限流参数，避免通用 PUT 先落库、第二次 canonical PUT 才失败。
    const invalidRateLimitField = firstInvalidServiceRateLimitField(rateLimitPayload)
    if (invalidRateLimitField) {
      submitError.value = t(`service.form.rateLimitInvalid.${invalidRateLimitField}`)
      return
    }
    const serviceConfig: ServiceConfigEntry = {
      adapter: form.adapter || undefined,
      loadBalance: form.loadBalance,
      description: form.description || undefined,
      // #1095：粘性开关；服务器缺省开启，所以这里始终显式提交当前状态
      sticky: {
        enabled: form.sticky.enabled,
        affinityKeyScope: form.sticky.affinityKeyScope
      },
      // 添加服务级别的限流和熔断配置
      rateLimit: rateLimitPayload,
      circuitBreaker: form.circuitBreaker.enabled ? form.circuitBreaker : { enabled: false }
    }
    let response
    if (isEdit.value) response = await updateServiceConfig(form.type, serviceConfig)
    else response = await createService(form.type, serviceConfig)

    if (response.data?.success) {
      // v2.8.8: 服务级限流配置持久化 + 热生效(独立端点,canonical 格式)
      try {
        await updateServiceRateLimit(form.type, rateLimitPayload)
      } catch (rateLimitError) {
        console.error('保存服务限流配置失败:', rateLimitError)
        ElMessage.warning(getErrorMessage(rateLimitError) || t('service.messages.savedButRateLimitFailed'))
      }
      ElMessage.success(isEdit.value ? t('service.messages.editSuccess') : t('service.messages.addSuccess'))
      dialogVisible.value = false
      // 清除所有缓存，强制刷新数据
      const cacheKey = 'services_data'
      delete serviceCache.value[cacheKey]
      const serviceCacheKey = `service_config_${form.type}`
      delete serviceCache.value[serviceCacheKey]
      // 立即刷新列表，不使用防抖
      if (fetchTimer) {
        clearTimeout(fetchTimer)
        fetchTimer = null
      }
      await fetchServices()
      // 如果是编辑，刷新后高亮显示
      if (isEdit.value) {
        setTimeout(() => {
          const row = document.querySelector(`[data-type="${form.type}"]`)
          if (row) {
            row.scrollIntoView({ behavior: 'smooth', block: 'center' })
            row.classList.add('highlight-row')
            setTimeout(() => row.classList.remove('highlight-row'), 2000)
          }
        }, 500)
      }
    } else {
      // 失败信息展示在抽屉内，抽屉与已填内容保持不变
      submitError.value =
        response.data?.message ||
        (isEdit.value ? t('service.messages.editFailed') : t('service.messages.addFailed'))
    }
  } catch (error) {
    console.error(isEdit.value ? '编辑服务失败:' : '添加服务失败:', error)
    submitError.value = getErrorMessage(error) || t('service.messages.networkError')
  } finally {
    submitting.value = false
  }
}

const handleSizeChange = (size: number) => { pageSize.value = size; currentPage.value = 1 }
const handlePageChange = (page: number) => { currentPage.value = page }

onMounted(() => { fetchServices() })
</script>

<style scoped>
/* 粘性开关下方的说明（issue #1095） */
.sticky-hint {
  width: 100%;
  margin-top: 6px;
  font-size: 12px;
  line-height: 1.5;
  color: var(--el-text-color-secondary);
}

/* 搜索/筛选工具栏宽度 */
.search-input {
  width: 360px;
  min-width: 220px;
}

.filter-select {
  width: 160px;
  min-width: 120px;
}

.adapter-filter {
  width: 180px;
  min-width: 140px;
}

.refresh-button {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.error-alert {
  margin-bottom: 16px;
}

/* 表格样式 */
.service-table {
  width: 100%;
  background: var(--ja-bg-card);
  border-radius: var(--ja-radius);
  overflow: hidden;
}

.service-table :deep(.el-table__row:hover) {
  background-color: var(--el-fill-color-light);
}

.service-table :deep(.el-table__cell) {
  font-size: 14px;
  padding: 14px 12px;
}

.service-table :deep(.el-table__header th) {
  font-size: 14px;
  font-weight: 600;
  color: var(--ja-text-primary);
  background-color: var(--ja-main-bg);
}

/* 引导条：默认展示，可关闭（避免长期占位）；放在指标区之下，需要与内容拉开间距 */
.guide-bar {
  position: relative;
  margin-bottom: var(--ja-space-4);
}

.guide-bar-footer {
  display: flex;
  justify-content: flex-end;
  margin-top: 4px;
}

.guide-dismiss {
  color: var(--ja-text-secondary);
  font-size: 12px;
}

/* Cross-link: 单元格内可点击链接 */
.cell-link {
  text-decoration: none;
  cursor: pointer;
  color: var(--ja-accent);
}

.cell-link:hover {
  text-decoration: underline;
}

.cell-text {
  color: var(--ja-text-primary);
}

.unset-chip {
  font-size: 12px;
}

/* 底栏/分页 */
.table-footer {
  display: flex;
  justify-content: space-between;
  align-items: center;
  width: 100%;
}

.footer-info {
  color: var(--ja-text-secondary);
  font-size: 14px;
  font-weight: 500;
}

.footer-actions {
  display: flex;
  align-items: center;
}

/* 抽屉（新建/编辑服务） */
.drawer-footer {
  display: flex;
  justify-content: flex-end;
  gap: 15px;
  padding: 10px 20px;
}

.drawer-error {
  margin-bottom: 16px;
}

.service-drawer :deep(.el-drawer__header) {
  margin-bottom: 0;
  background-color: var(--ja-main-bg);
  border-bottom: 1px solid var(--ja-border-light);
  padding: 14px 20px;
}

.service-drawer :deep(.el-drawer__title) {
  font-weight: 600;
  color: var(--ja-text-primary);
  font-size: 18px;
}

.service-drawer :deep(.el-drawer__body) {
  padding: 20px;
}

.service-drawer :deep(.el-form-item__label) {
  font-weight: 600;
  font-size: 14px;
  color: var(--ja-text-primary);
}

.service-drawer :deep(.el-input__inner),
.service-drawer :deep(.el-select) {
  font-size: 14px;
}
</style>
