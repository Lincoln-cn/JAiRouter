<template>
  <PageSkeleton :title="t('blacklist.pageTitle')">
    <template #actions>
      <el-button v-permission="'security:blacklist:manage'" type="primary" @click="handleOpenAddDrawer">
        <el-icon><Plus /></el-icon>{{ t('blacklist.add') }}
      </el-button>
      <!-- 清理过期是批量危险操作，二次确认统一走 ConfirmAction -->
      <ConfirmAction
        v-permission="'security:blacklist:manage'"
        :title="t('blacklist.cleanupConfirm')"
        :confirm-text="t('blacklist.cleanupExpired')"
        :cancel-text="t('blacklist.cancel')"
        type="danger"
        :loading="cleanupLoading"
        @confirm="handleCleanup"
      >
        <el-button :loading="cleanupLoading">
          <el-icon><Delete /></el-icon>{{ t('blacklist.cleanupExpired') }}
        </el-button>
      </ConfirmAction>
    </template>

    <template #stats>
      <!-- 黑名单指标：中性指标条；「当前生效条目数」本身不是状态，不给语义色 -->
      <MetricStrip :items="metricItems" :loading="loading" :columns="4" />
    </template>

    <template #toolbar>
      <!-- 搜索和过滤 -->
      <el-select v-model="filterForm.type" :placeholder="t('blacklist.typeFilterPlaceholder')" clearable @change="handleSearch">
        <el-option :label="t('blacklist.allTypes')" value="" />
        <el-option :label="t('blacklist.typeToken')" value="TOKEN" />
        <el-option :label="t('blacklist.typeIp')" value="IP" />
        <el-option :label="t('blacklist.typeDevice')" value="DEVICE" />
      </el-select>
      <el-select v-model="filterForm.status" :placeholder="t('blacklist.statusFilterPlaceholder')" clearable @change="handleSearch">
        <el-option :label="t('blacklist.allStatuses')" value="" />
        <el-option :label="t('blacklist.statusActive')" value="ACTIVE" />
        <el-option :label="t('blacklist.expired')" value="EXPIRED" />
        <el-option :label="t('blacklist.statusRemoved')" value="REMOVED" />
      </el-select>
      <el-input v-model="filterForm.userId" :placeholder="t('blacklist.userIdPlaceholder')" clearable @keyup.enter="handleSearch" style="width: 200px" />
      <el-button plain @click="handleSearch">{{ t('blacklist.search') }}</el-button>
      <el-button @click="handleResetFilter">{{ t('blacklist.reset') }}</el-button>
      <!-- 工具栏顺序：筛选 → 刷新 -->
      <el-button :loading="loading" @click="handleRefresh">
        <el-icon><Refresh /></el-icon>{{ t('blacklist.refresh') }}
      </el-button>
    </template>

    <!-- 黑名单列表 -->
    <el-table v-show="loading || pageData.content.length > 0" v-loading="loading" :data="pageData.content" style="width: 100%">
      <el-table-column prop="id" label="ID" width="80" />
      <el-table-column prop="blacklistType" :label="t('blacklist.type')" width="100">
        <template #default="scope">
          <el-tag type="info" effect="plain">
            {{ scope.row.blacklistType }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="targetValueMasked" :label="t('blacklist.target')" show-overflow-tooltip />
      <el-table-column prop="userId" :label="t('blacklist.relatedUser')" width="120" show-overflow-tooltip />
      <el-table-column :label="t('blacklist.reason')" width="150" show-overflow-tooltip>
          <template #default="{ row }">{{ formatReason(row.reason) }}</template>
        </el-table-column>
      <el-table-column prop="riskLevel" :label="t('blacklist.riskLevel')" width="100">
        <template #default="scope">
          <el-tag :type="getRiskTagType(scope.row.riskLevel)" effect="plain" size="small">
            {{ scope.row.riskLevel }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="addedBy" :label="t('blacklist.addedBy')" width="100" />
      <el-table-column prop="addedAt" :label="t('blacklist.addedAt')" width="160">
        <template #default="scope">
          {{ formatDateTime(scope.row.addedAt) }}
        </template>
      </el-table-column>
      <el-table-column prop="expiresAt" :label="t('blacklist.expiresAt')" width="160">
        <template #default="scope">
          <span v-if="scope.row.permanent">{{ t('blacklist.permanent') }}</span>
          <span v-else>{{ formatDateTime(scope.row.expiresAt) }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="status" :label="t('blacklist.status')" width="80">
        <template #default="scope">
          <el-tag :type="getStatusTagType(scope.row.status)" effect="plain" size="small">
            {{ scope.row.status }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column :label="t('blacklist.actions')" width="120" fixed="right">
        <template #default="scope">
          <!-- 移除二次确认统一走 ConfirmAction，气泡文案带对象名 -->
          <ConfirmAction
            v-if="scope.row.status === 'ACTIVE'"
            v-permission="'security:blacklist:manage'"
            :title="t('blacklist.removeConfirmMessage', { target: scope.row.targetValueMasked || scope.row.id })"
            :confirm-text="t('blacklist.remove')"
            :cancel-text="t('blacklist.cancel')"
            type="danger"
            @confirm="handleRemove(scope.row)"
          >
            <el-button link type="danger" size="small">
              {{ t('blacklist.remove') }}
            </el-button>
          </ConfirmAction>
          <el-button size="small" link @click="handleViewDetail(scope.row)">
            {{ t('blacklist.detail') }}
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <EmptyState
      v-if="!loading && pageData.content.length === 0"
      icon="List"
      :title="hasActiveFilter ? t('blacklist.emptySearchTitle') : t('blacklist.emptyTitle')"
      :description="hasActiveFilter ? t('blacklist.emptySearchDescription') : t('blacklist.emptyDescription')"
    >
      <template #actions>
        <el-button v-permission="'security:blacklist:manage'" type="primary" @click="handleOpenAddDrawer">
          <el-icon><Plus /></el-icon>&nbsp;{{ t('blacklist.add') }}
        </el-button>
      </template>
    </EmptyState>

    <template #footer>
      <el-pagination
        v-show="loading || pageData.content.length > 0"
        v-model:current-page="filterForm.page"
        v-model:page-size="filterForm.size"
        :page-sizes="[10, 20, 50, 100]"
        :total="pageData.totalElements"
        layout="total, sizes, prev, pager, next, jumper"
        @size-change="handleSearch"
        @current-change="handleSearch"
      />
    </template>
  </PageSkeleton>

    <!-- 添加黑名单抽屉：整页只保留这一个编辑实例 -->
    <el-drawer
      v-model="addDrawerVisible"
      direction="rtl"
      :title="t('blacklist.addTitle')"
      :size="addDrawerSize"
      :close-on-click-modal="false"
      destroy-on-close
    >
      <el-form ref="addFormRef" :model="addForm" :rules="addFormRules" label-width="100px">
        <el-form-item :label="t('blacklist.type')" prop="blacklistType">
          <el-radio-group v-model="addForm.blacklistType" @change="handleTypeChange">
            <el-radio-button value="TOKEN">{{ t('blacklist.radioToken') }}</el-radio-button>
            <el-radio-button value="IP">{{ t('blacklist.radioIp') }}</el-radio-button>
            <el-radio-button value="DEVICE">{{ t('blacklist.radioDevice') }}</el-radio-button>
          </el-radio-group>
        </el-form-item>
        
        <!-- Token选择器 -->
        <el-form-item v-if="addForm.blacklistType === 'TOKEN'" :label="t('blacklist.selectToken')" prop="targetValue">
          <div class="selector-container">
            <el-select
              v-model="addForm.targetValue"
              filterable
              remote
              reserve-keyword
              :placeholder="t('blacklist.tokenSelectPlaceholder')"
              :remote-method="searchTokens"
              :loading="tokenLoading"
              style="width: 100%"
            >
              <el-option
                v-for="token in tokenOptions"
                :key="token.id"
                :label="t('blacklist.tokenOptionLabel', { userId: token.userId, status: token.status })"
                :value="token.tokenHash"
              >
                <div class="token-option">
                  <span class="token-user">{{ token.userId }}</span>
                  <el-tag :type="getTokenStatusTagType(token.status)" size="small">{{ token.status }}</el-tag>
                  <span class="token-time">{{ formatDateTime(token.issuedAt) }}</span>
                </div>
              </el-option>
            </el-select>
            <el-button type="primary" link @click="loadActiveTokens">{{ t('blacklist.loadActiveTokens') }}</el-button>
          </div>
        </el-form-item>
        
        <!-- IP选择器 -->
        <el-form-item v-if="addForm.blacklistType === 'IP'" :label="t('blacklist.selectIp')" prop="targetValue">
          <div class="selector-container">
            <el-select
              v-model="addForm.targetValue"
              filterable
              allow-create
              default-first-option
              :placeholder="t('blacklist.ipSelectPlaceholder')"
              style="width: 100%"
            >
              <el-option
                v-for="ip in ipOptions"
                :key="ip.ip"
                :label="ip.ip"
                :value="ip.ip"
              >
                <div class="ip-option">
                  <span class="ip-address">{{ ip.ip }}</span>
                  <el-tag v-if="ip.suspicious" type="danger" size="small">{{ t('blacklist.suspicious') }}</el-tag>
                  <span class="ip-count">{{ t('blacklist.ipLoginCount', { count: ip.loginCount }) }}</span>
                </div>
              </el-option>
            </el-select>
            <el-button type="primary" link @click="loadSuspiciousIPs">{{ t('blacklist.loadSuspiciousIps') }}</el-button>
          </div>
          <div class="ip-input-hint">
            <el-text size="small" type="info">{{ t('blacklist.ipInputHint') }}</el-text>
          </div>
        </el-form-item>
        
        <!-- 设备标识输入 -->
        <el-form-item v-if="addForm.blacklistType === 'DEVICE'" :label="t('blacklist.device')" prop="targetValue">
          <el-input v-model="addForm.targetValue" :placeholder="t('blacklist.devicePlaceholder')">
            <template #append>
              <el-button @click="showDeviceSelector = true">{{ t('blacklist.pickFromToken') }}</el-button>
            </template>
          </el-input>
        </el-form-item>

        <!-- 用户选择器 -->
        <el-form-item :label="t('blacklist.relatedUser')">
          <el-select
            v-model="addForm.userId"
            filterable
            clearable
            :placeholder="t('blacklist.userPlaceholder')"
            style="width: 100%"
          >
            <el-option
              v-for="user in userOptions"
              :key="user.username"
              :label="user.username"
              :value="user.username"
            >
              <div class="user-option">
                <span>{{ user.username }}</span>
                <el-tag v-if="user.enabled" type="success" size="small">{{ t('blacklist.enabled') }}</el-tag>
                <el-tag v-else type="danger" size="small">{{ t('blacklist.disabled') }}</el-tag>
              </div>
            </el-option>
          </el-select>
        </el-form-item>
        
        <!-- 快速原因选择 -->
        <el-form-item :label="t('blacklist.addReason')">
          <div class="reason-selector">
            <el-select
              v-model="addForm.reason"
              filterable
              allow-create
              default-first-option
              :placeholder="t('blacklist.reasonPlaceholder')"
              style="width: 100%"
            >
              <el-option :label="t('blacklist.reasonMaliciousLogin')" value="MALICIOUS_LOGIN" />
              <el-option :label="t('blacklist.reasonAbnormalAccess')" value="ABNORMAL_ACCESS" />
              <el-option :label="t('blacklist.reasonCompromisedAccount')" value="COMPROMISED_ACCOUNT" />
              <el-option :label="t('blacklist.reasonViolation')" value="VIOLATION" />
              <el-option :label="t('blacklist.reasonSecurityRisk')" value="SECURITY_RISK" />
              <el-option :label="t('blacklist.reasonUserRequest')" value="USER_REQUEST" />
              <el-option :label="t('blacklist.reasonOther')" value="OTHER" />
            </el-select>
          </div>
        </el-form-item>
        
        <el-form-item :label="t('blacklist.riskLevel')">
          <el-radio-group v-model="addForm.riskLevel">
            <el-radio-button value="LOW">{{ t('blacklist.riskLow') }}</el-radio-button>
            <el-radio-button value="MEDIUM">{{ t('blacklist.riskMedium') }}</el-radio-button>
            <el-radio-button value="HIGH">{{ t('blacklist.riskHigh') }}</el-radio-button>
            <el-radio-button value="CRITICAL">{{ t('blacklist.riskCritical') }}</el-radio-button>
          </el-radio-group>
        </el-form-item>
        
        <el-form-item :label="t('blacklist.validity')">
          <el-radio-group v-model="addForm.expiryType">
            <el-radio value="permanent">{{ t('blacklist.permanent') }}</el-radio>
            <el-radio value="temporary">{{ t('blacklist.temporary') }}</el-radio>
          </el-radio-group>
          <el-input-number v-if="addForm.expiryType === 'temporary'" v-model="addForm.expiresInDays" :min="1" :max="365" style="margin-left: 10px" />
          <span v-if="addForm.expiryType === 'temporary'" style="margin-left: 5px">{{ t('blacklist.dayUnit') }}</span>
        </el-form-item>
      </el-form>
      <template #footer>
        <span class="drawer-footer">
          <el-button @click="addDrawerVisible = false">{{ t('blacklist.cancel') }}</el-button>
          <el-button type="primary" :loading="addLoading" :disabled="addLoading" @click="handleAdd">{{ t('blacklist.confirmAdd') }}</el-button>
        </span>
      </template>
    </el-drawer>

    <!-- 设备选择对话框 -->
    <el-dialog v-model="showDeviceSelector" :title="t('blacklist.deviceDialogTitle')" width="500px">
      <el-table :data="tokenOptions" @row-click="selectDeviceFromToken">
        <el-table-column prop="userId" :label="t('blacklist.user')" width="120" />
        <el-table-column prop="deviceInfo" :label="t('blacklist.deviceInfo')" show-overflow-tooltip />
        <el-table-column prop="ipAddress" label="IP" width="130" />
      </el-table>
    </el-dialog>

    <!-- 详情抽屉：只读展示，避免与「添加」编辑抽屉共用对话框层级 -->
    <el-drawer
      v-model="detailDrawerVisible"
      direction="rtl"
      :title="t('blacklist.detailTitle')"
      :size="detailDrawerSize"
      :close-on-click-modal="false"
      destroy-on-close
    >
      <el-descriptions :column="1" border>
        <el-descriptions-item label="ID">{{ detailData?.id }}</el-descriptions-item>
        <el-descriptions-item :label="t('blacklist.type')">
          <el-tag type="info" effect="plain">{{ detailData?.blacklistType }}</el-tag>
        </el-descriptions-item>
        <el-descriptions-item :label="t('blacklist.target')">{{ detailData?.targetValue }}</el-descriptions-item>
        <el-descriptions-item :label="t('blacklist.maskedTarget')">{{ detailData?.targetValueMasked }}</el-descriptions-item>
        <el-descriptions-item :label="t('blacklist.relatedUser')">{{ detailData?.userId || '-' }}</el-descriptions-item>
        <el-descriptions-item :label="t('blacklist.addReason')">{{ detailData?.reason || '-' }}</el-descriptions-item>
        <el-descriptions-item :label="t('blacklist.riskLevel')">
          <el-tag :type="getRiskTagType(detailData?.riskLevel)" effect="plain">{{ detailData?.riskLevel }}</el-tag>
        </el-descriptions-item>
        <el-descriptions-item :label="t('blacklist.addedBy')">{{ detailData?.addedBy }}</el-descriptions-item>
        <el-descriptions-item :label="t('blacklist.addedAt')">{{ formatDateTime(detailData?.addedAt) }}</el-descriptions-item>
        <el-descriptions-item :label="t('blacklist.expiresAt')">
          {{ detailData?.permanent ? t('blacklist.permanent') : formatDateTime(detailData?.expiresAt) }}
        </el-descriptions-item>
        <el-descriptions-item :label="t('blacklist.remainingTime')">
          {{ detailData?.permanent ? t('blacklist.permanentValid') : formatRemainingTime(detailData?.remainingSeconds) }}
        </el-descriptions-item>
        <el-descriptions-item :label="t('blacklist.status')">
          <el-tag :type="getStatusTagType(detailData?.status)" effect="plain">{{ detailData?.status }}</el-tag>
        </el-descriptions-item>
        <el-descriptions-item :label="t('blacklist.source')">{{ detailData?.source }}</el-descriptions-item>
      </el-descriptions>
      <template #footer>
        <span class="drawer-footer">
          <el-button @click="detailDrawerVisible = false">{{ t('blacklist.close') }}</el-button>
        </span>
      </template>
    </el-drawer>
</template>

<script setup lang="ts">
import { notifyFailure } from '@/utils/notifyFailure'
import { ref, reactive, computed, onMounted } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { Plus, Refresh, Delete } from '@element-plus/icons-vue'
import {
  getBlacklistPage,
  getBlacklistStats,
  addToBlacklist,
  removeFromBlacklist,
  cleanupExpiredBlacklist,
  type BlacklistEntry,
  type BlacklistStats,
  type AddBlacklistRequest,
  type PagedResult,
  type BlacklistType,
  type BlacklistStatus,
  type RiskLevel
} from '@/api/blacklist'
import { getTokens, type JwtTokenInfo } from '@/api/jwtToken'
import { getJwtAccounts, type JwtAccount } from '@/api/account'
import PageSkeleton from '@/components/PageSkeleton.vue'
import MetricStrip from '@/components/MetricStrip.vue'
import ConfirmAction from '@/components/ConfirmAction.vue'
import EmptyState from '@/components/EmptyState.vue'
import { useViewport } from '@/composables/useViewport'
import type { MetricStripItem } from '@/components/MetricStrip.vue'
import { formatDateTime as formatDateTimeBase } from '@/utils/format'

const { t } = useI18n()

/**
 * 黑名单原因的「值 → 语言键」映射（issue #455）。
 *
 * 值曾经是中文文案本身（`value="恶意登录尝试"`），导致英文界面下列表仍显示中文。
 * 现在提交的是与语言无关的稳定码；**中文键名同时保留映射**，用于迁移之前写入的存量行。
 * 不在表里的（用户自填 / 后端写入的自由文本，如 JWT 撤销的"手动撤销"）原样显示，不做猜测。
 */
const REASON_CODE_KEYS: Record<string, string> = {
  MALICIOUS_LOGIN: 'blacklist.reasonMaliciousLogin',
  ABNORMAL_ACCESS: 'blacklist.reasonAbnormalAccess',
  COMPROMISED_ACCOUNT: 'blacklist.reasonCompromisedAccount',
  VIOLATION: 'blacklist.reasonViolation',
  SECURITY_RISK: 'blacklist.reasonSecurityRisk',
  USER_REQUEST: 'blacklist.reasonUserRequest',
  OTHER: 'blacklist.reasonOther',
  // 迁移（Flyway V3）之前的存量值
  恶意登录尝试: 'blacklist.reasonMaliciousLogin',
  异常访问行为: 'blacklist.reasonAbnormalAccess',
  账户被盗: 'blacklist.reasonCompromisedAccount',
  违规操作: 'blacklist.reasonViolation',
  安全风险: 'blacklist.reasonSecurityRisk',
  用户请求封禁: 'blacklist.reasonUserRequest'
}

/** 把存储的原因值渲染成当前语言的文案；未知值原样返回 */
const formatReason = (reason?: string): string => {
  if (!reason) return '-'
  const key = REASON_CODE_KEYS[reason]
  return key ? t(key) : reason
}

// 状态
const loading = ref(false)
const addLoading = ref(false)
const cleanupLoading = ref(false)
const addDrawerVisible = ref(false)
const detailDrawerVisible = ref(false)
const detailData = ref<BlacklistEntry | null>(null)
const showDeviceSelector = ref(false)

const { isNarrow } = useViewport()

/** 抽屉宽度：常规 520px，窄屏占满 */
const addDrawerSize = computed(() => (isNarrow.value ? '100%' : '520px'))
const detailDrawerSize = computed(() => (isNarrow.value ? '100%' : '520px'))

// 选择器数据
const tokenLoading = ref(false)
const tokenOptions = ref<JwtTokenInfo[]>([])
const ipOptions = ref<{ ip: string; loginCount: number; suspicious: boolean }[]>([])
const userOptions = ref<JwtAccount[]>([])

// 统计数据
const stats = reactive<BlacklistStats>({
  totalActive: 0,
  typeCounts: { TOKEN: 0, IP: 0, DEVICE: 0 },
  tokenCount: 0,
  ipCount: 0,
  deviceCount: 0
})

/** 顶部指标条：数值与原统计卡一致，单位从彩色标签改为 hint 文本（全部中性） */
const metricItems = computed<MetricStripItem[]>(() => [
  {
    key: 'totalActive',
    label: t('blacklist.totalActiveTitle'),
    value: stats.totalActive,
    hint: t('blacklist.entryUnit')
  },
  {
    key: 'tokenCount',
    label: t('blacklist.tokenBlacklistTitle'),
    value: stats.tokenCount,
    hint: t('blacklist.tokenUnit')
  },
  {
    key: 'ipCount',
    label: t('blacklist.ipBlacklistTitle'),
    value: stats.ipCount,
    hint: t('blacklist.addressUnit')
  },
  {
    key: 'deviceCount',
    label: t('blacklist.deviceBlacklistTitle'),
    value: stats.deviceCount,
    hint: t('blacklist.deviceUnit')
  }
])

// 分页数据
const pageData = reactive<PagedResult<BlacklistEntry>>({
  content: [],
  totalElements: 0,
  totalPages: 0,
  size: 20,
  page: 0,
  first: true,
  last: true
})

// 过滤表单
const filterForm = reactive({
  type: '' as BlacklistType | '',
  status: '' as BlacklistStatus | '',
  userId: '',
  page: 0,
  size: 20
})

/** 是否有生效的筛选条件：决定空态文案是「暂无数据」还是「筛选无结果」 */
const hasActiveFilter = computed(() => Boolean(filterForm.type || filterForm.status || filterForm.userId))

// 添加表单
const addFormRef = ref()
const addForm = reactive<AddBlacklistRequest & { expiryType: string; expiresInDays: number }>({
  blacklistType: 'IP',
  targetValue: '',
  userId: '',
  reason: '',
  riskLevel: 'MEDIUM',
  expiresInSeconds: undefined,
  expiryType: 'permanent',
  expiresInDays: 30
})

const addFormRules = computed(() => ({
  blacklistType: [{ required: true, message: t('blacklist.validationType'), trigger: 'change' }],
  targetValue: [{ required: true, message: t('blacklist.validationTarget'), trigger: 'blur' }]
}))

// 初始化
onMounted(() => {
  loadStats()
  loadPage()
  loadUsers()
})

// 类型切换时清空目标值
function handleTypeChange() {
  addForm.targetValue = ''
  if (addForm.blacklistType === 'TOKEN') {
    loadActiveTokens()
  } else if (addForm.blacklistType === 'IP') {
    loadSuspiciousIPs()
  }
}

// 加载活跃令牌
async function loadActiveTokens() {
  tokenLoading.value = true
  try {
    const result = await getTokens(0, 50, undefined, 'ACTIVE')
    tokenOptions.value = result.content || []
  } catch (e) {
    console.error('加载令牌失败', e)
    ElMessage.warning(t('blacklist.loadTokensFailed'))
  } finally {
    tokenLoading.value = false
  }
}

// 搜索令牌
async function searchTokens(query: string) {
  if (!query) {
    loadActiveTokens()
    return
  }
  tokenLoading.value = true
  try {
    const result = await getTokens(0, 20, query)
    tokenOptions.value = result.content || []
  } catch (e) {
    notifyFailure('搜索令牌失败', e)
  } finally {
    tokenLoading.value = false
  }
}

// 从活跃令牌中提取IP列表
async function loadSuspiciousIPs() {
  try {
    const result = await getTokens(0, 50, undefined, 'ACTIVE')
    const ipMap = new Map<string, number>()
    result.content?.forEach(t => {
      if (t.ipAddress) {
        ipMap.set(t.ipAddress, (ipMap.get(t.ipAddress) || 0) + 1)
      }
    })
    ipOptions.value = Array.from(ipMap.entries()).map(([ip, count]) => ({
      ip,
      loginCount: count,
      suspicious: false
    }))
  } catch (e) {
    notifyFailure('加载IP列表失败', e)
  }
}

// 加载用户列表
async function loadUsers() {
  try {
    const accounts = await getJwtAccounts()
    userOptions.value = accounts || []
  } catch (e) {
    notifyFailure('加载用户列表失败', e)
  }
}

// 从令牌选择设备
function selectDeviceFromToken(row: JwtTokenInfo) {
  if (row.deviceInfo) {
    addForm.targetValue = row.deviceInfo
    addForm.userId = row.userId
  }
  showDeviceSelector.value = false
}

// 令牌状态标签类型
function getTokenStatusTagType(status: string) {
  switch (status) {
    case 'ACTIVE': return 'success'
    case 'REVOKED': return 'danger'
    case 'EXPIRED': return 'info'
    default: return ''
  }
}

// 加载统计
async function loadStats() {
  try {
    const res = await getBlacklistStats()
    if (res.success && res.data) {
      Object.assign(stats, res.data)
    }
  } catch (e) {
    notifyFailure('加载统计失败', e)
  }
}

// 加载分页数据
async function loadPage() {
  loading.value = true
  try {
    const params: Parameters<typeof getBlacklistPage>[0] = { page: filterForm.page, size: filterForm.size }
    if (filterForm.type) params.type = filterForm.type
    if (filterForm.status) params.status = filterForm.status

    const res = await getBlacklistPage(params)
    if (res.success && res.data) {
      Object.assign(pageData, res.data)
    }
  } catch (e) {
    notifyFailure('加载列表失败', e)
  } finally {
    loading.value = false
  }
}

// 刷新
async function handleRefresh() {
  await Promise.all([loadStats(), loadPage()])
  ElMessage.success(t('blacklist.refreshSuccess'))
}

// 搜索
function handleSearch() {
  loadPage()
}

// 重置过滤
function handleResetFilter() {
  filterForm.type = ''
  filterForm.status = ''
  filterForm.userId = ''
  filterForm.page = 0
  loadPage()
}

// 打开添加抽屉
function handleOpenAddDrawer() {
  addForm.blacklistType = 'IP'
  addForm.targetValue = ''
  addForm.userId = ''
  addForm.reason = ''
  addForm.riskLevel = 'MEDIUM'
  addForm.expiryType = 'permanent'
  addForm.expiresInDays = 30
  addDrawerVisible.value = true
  // 默认加载IP列表
  loadSuspiciousIPs()
}

// 添加黑名单
async function handleAdd() {
  try {
    await addFormRef.value.validate()
  } catch {
    return
  }

  addLoading.value = true
  try {
    const request: AddBlacklistRequest = {
      blacklistType: addForm.blacklistType,
      targetValue: addForm.targetValue,
      userId: addForm.userId || undefined,
      reason: addForm.reason || undefined,
      riskLevel: addForm.riskLevel,
      expiresInSeconds: addForm.expiryType === 'temporary' ? addForm.expiresInDays * 24 * 3600 : undefined
    }

    const res = await addToBlacklist(request)
    if (res.success) {
      ElMessage.success(t('blacklist.addSuccess'))
      addDrawerVisible.value = false
      await handleRefresh()
    } else {
      ElMessage.error(res.message || t('blacklist.addFailed'))
    }
  } catch (e) {
    ElMessage.error(t('blacklist.addFailed'))
  } finally {
    addLoading.value = false
  }
}

// 移除黑名单（二次确认由行内 ConfirmAction 负责）
async function handleRemove(row: BlacklistEntry) {
  try {
    const res = await removeFromBlacklist(row.id)
    if (res.success) {
      ElMessage.success(t('blacklist.removeSuccess'))
      await handleRefresh()
    } else {
      ElMessage.error(res.message || t('blacklist.removeFailed'))
    }
  } catch {
    ElMessage.error(t('blacklist.removeFailed'))
  }
}

// 查看详情
function handleViewDetail(row: BlacklistEntry) {
  detailData.value = row
  detailDrawerVisible.value = true
}

// 清理过期（二次确认由 ConfirmAction 负责）
async function handleCleanup() {
  cleanupLoading.value = true
  try {
    const res = await cleanupExpiredBlacklist()
    if (res.success) {
      ElMessage.success(t('blacklist.cleanupDone', { count: res.data }))
      await handleRefresh()
    } else {
      ElMessage.error(res.message || t('blacklist.cleanupFailed'))
    }
  } catch {
    ElMessage.error(t('blacklist.cleanupFailed'))
  } finally {
    cleanupLoading.value = false
  }
}

// 格式化时间（委托共享 format.ts）
function formatDateTime(dt: string | undefined) {
  if (!dt) return '-'
  return formatDateTimeBase(dt)
}

// 格式化剩余时间
function formatRemainingTime(seconds: number | undefined) {
  if (!seconds) return '-'
  if (seconds <= 0) return t('blacklist.expired')
  const days = Math.floor(seconds / 86400)
  const hours = Math.floor((seconds % 86400) / 3600)
  if (days > 0) return t('blacklist.remainingDaysHours', { days, hours })
  return t('blacklist.remainingHours', { hours })
}

// 状态标签颜色：只有真状态（启用 / 过期 / 移除）带语义色
function getStatusTagType(status: BlacklistStatus | undefined) {
  switch (status) {
    case 'ACTIVE': return 'success'
    case 'EXPIRED': return 'info'
    case 'REMOVED': return 'danger'
    default: return ''
  }
}

// 风险等级标签颜色：低风险不需要绿色（中性），只标出中/高风险
function getRiskTagType(level: RiskLevel | undefined) {
  switch (level) {
    case 'LOW': return 'info'
    case 'MEDIUM': return 'warning'
    case 'HIGH': return 'danger'
    case 'CRITICAL': return 'danger'
    default: return ''
  }
}
</script>

<style scoped>
/* 选择器容器 */
.selector-container {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.selector-container .el-button {
  align-self: flex-start;
}

/* 令牌选项样式 */
.token-option {
  display: flex;
  align-items: center;
  gap: 10px;
}

.token-user {
  font-weight: 500;
  min-width: 80px;
}

.token-time {
  color: var(--ja-ink-3);
  font-size: 12px;
  margin-left: auto;
}

/* IP选项样式 */
.ip-option {
  display: flex;
  align-items: center;
  gap: 10px;
}

.ip-address {
  font-family: monospace;
  font-weight: 500;
}

.ip-count {
  color: var(--ja-ink-3);
  font-size: 12px;
  margin-left: auto;
}

/* 用户选项样式 */
.user-option {
  display: flex;
  align-items: center;
  gap: 10px;
}

/* IP输入提示 */
.ip-input-hint {
  margin-top: 5px;
}

/* 原因选择器 */
.reason-selector {
  width: 100%;
}

/* 抽屉底部操作区：右对齐、固定间距 */
.drawer-footer {
  display: flex;
  justify-content: flex-end;
  gap: var(--ja-space-2, 8px);
}
</style>