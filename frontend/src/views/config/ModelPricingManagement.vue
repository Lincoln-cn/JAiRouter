<template>
  <PageSkeleton>
    <template #title>
      <h2>{{ t('modelPricing.pageTitle') }}</h2>
      <p class="pricing-description">{{ t('modelPricing.pageDescription') }}</p>
    </template>

    <template #actions>
      <el-button v-if="canWrite" v-permission="'config:pricing:write'" type="primary" @click="openDrawer">
        <el-icon><Plus /></el-icon>
        {{ t('modelPricing.add') }}
      </el-button>
    </template>

    <template #stats>
      <!-- 价格条目指标：总数 / 币种 / 生效中；只有「生效中 < 总数」属状态色 -->
      <MetricStrip :items="metricItems" :loading="loading" :columns="3" />
    </template>

    <template #toolbar>
      <div class="pricing-toolbar">
        <el-input
          v-model="filters.provider"
          :placeholder="t('modelPricing.table.provider')"
          clearable
          style="max-width: 180px"
          @keyup.enter="handleQuery"
        />
        <el-input
          v-model="filters.modelName"
          :placeholder="t('modelPricing.table.modelName')"
          clearable
          style="max-width: 200px"
          @keyup.enter="handleQuery"
        />
        <el-button type="primary" :loading="loading" @click="handleQuery">
          {{ t('modelPricing.query') }}
        </el-button>
        <el-button @click="handleReset">{{ t('modelPricing.reset') }}</el-button>
      </div>
    </template>

    <p class="pricing-hint">{{ t('modelPricing.queryHint') }}</p>
    <p class="pricing-hint">{{ t('modelPricing.timezoneHint') }}</p>

    <el-table
      v-if="loading || rows.length > 0"
      v-loading="loading"
      :data="pagedRows"
      border
      stripe
      style="width: 100%"
    >
      <el-table-column prop="provider" :label="t('modelPricing.table.provider')" min-width="120" />
      <el-table-column prop="modelName" :label="t('modelPricing.table.modelName')" min-width="160" />
      <el-table-column :label="t('modelPricing.table.inputPrice')" min-width="150" align="right">
        <template #default="{ row }">{{ formatPricePerMillion(row.inputPricePerMillion) }}</template>
      </el-table-column>
      <el-table-column :label="t('modelPricing.table.outputPrice')" min-width="150" align="right">
        <template #default="{ row }">{{ formatPricePerMillion(row.outputPricePerMillion) }}</template>
      </el-table-column>
      <el-table-column prop="currency" :label="t('modelPricing.table.currency')" width="100" />
      <el-table-column :label="t('modelPricing.table.effectiveFrom')" min-width="180">
        <template #default="{ row }">{{ formatDateTime(row.effectiveFrom) }}</template>
      </el-table-column>
      <el-table-column v-if="canWrite" :label="t('modelPricing.table.actions')" width="120" fixed="right">
        <template #default="{ row }">
          <!-- 删除二次确认统一走 ConfirmAction（气泡文案带模型名） -->
          <ConfirmAction
            v-permission="'config:pricing:write'"
            :title="t('modelPricing.deleteConfirmTitle', { model: row.provider + ' / ' + row.modelName })"
            :confirm-text="t('modelPricing.delete')"
            :cancel-text="t('modelPricing.cancel')"
            :loading="deletingId === row.id"
            type="danger"
            @confirm="handleDelete(row)"
          >
            <el-button link type="danger" :title="t('modelPricing.delete')" :aria-label="t('modelPricing.delete')">
              {{ t('modelPricing.delete') }}
            </el-button>
          </ConfirmAction>
        </template>
      </el-table-column>
    </el-table>

    <!-- 前端分页：筛选结果全量在内存里，分页只切展示，不发新请求 -->
    <el-pagination
      v-if="!loading && rows.length > pageSize"
      v-model:current-page="page"
      v-model:page-size="pageSize"
      class="pricing-pagination"
      layout="total, sizes, prev, pager, next"
      :total="rows.length"
      :page-sizes="[20, 50, 100]"
      @current-change="syncQueryToUrl"
      @size-change="handleSizeChange"
    />

    <!-- 读取失败与「确实没有数据」必须分开展示，否则失败会被当成空表并引导重复录入 -->
    <EmptyState
      v-if="!loading && loadError && rows.length === 0"
      icon="WarningFilled"
      :title="t('modelPricing.loadFailedTitle')"
      :description="t('modelPricing.loadFailedDescription')"
    >
      <template #actions>
        <el-button type="primary" @click="loadRows">{{ t('modelPricing.retry') }}</el-button>
      </template>
    </EmptyState>

    <EmptyState
      v-else-if="!loading && rows.length === 0"
      icon="PriceTag"
      :title="hasFilters ? t('modelPricing.emptyFilteredTitle') : t('modelPricing.notReadyTitle')"
      :description="hasFilters ? t('modelPricing.emptyFilteredDescription') : t('modelPricing.notReadyDescription')"
    >
      <template #actions>
        <el-button v-if="canWrite" v-permission="'config:pricing:write'" type="primary" @click="openDrawer">
          <el-icon><Plus /></el-icon>&nbsp;{{ t('modelPricing.add') }}
        </el-button>
      </template>
    </EmptyState>

    <!-- 新增价格条目：整页只保留这一个抽屉实例 -->
    <el-drawer
      v-model="drawerVisible"
      direction="rtl"
      :title="t('modelPricing.formTitle')"
      size="560px"
      :close-on-click-modal="false"
      destroy-on-close
    >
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
          <el-select v-model="form.currency" style="max-width: 140px">
            <el-option v-for="item in currencyOptions" :key="item" :label="item" :value="item" />
          </el-select>
          <p class="pricing-form-hint">{{ t('modelPricing.form.currencyHint') }}</p>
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
        <el-button @click="drawerVisible = false">{{ t('modelPricing.cancel') }}</el-button>
        <el-button type="primary" :loading="saving" @click="handleSubmit">
          {{ t('modelPricing.save') }}
        </el-button>
      </template>
    </el-drawer>
  </PageSkeleton>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import PageSkeleton from '@/components/PageSkeleton.vue'
import MetricStrip from '@/components/MetricStrip.vue'
import ConfirmAction from '@/components/ConfirmAction.vue'
import EmptyState from '@/components/EmptyState.vue'
import type { MetricStripItem } from '@/components/MetricStrip.vue'
import { usePermission } from '@/composables/usePermission'
import { notifyFailure } from '@/utils/notifyFailure'
import { formatDateTime } from '@/utils/format'
import { countEffectiveTiers, formatPricePerMillion } from './pricingFormat'
import {
  deletePricing,
  listPricing,
  upsertPricing,
  type ModelPricingRow,
  type PricingPayload,
} from '@/api/cost'

const { t } = useI18n()
const { hasPermission } = usePermission()
const route = useRoute()
const router = useRouter()

const canWrite = computed(() => hasPermission('config:pricing:write'))

const rows = ref<ModelPricingRow[]>([])
const loading = ref(false)
const loadError = ref(false)
const saving = ref(false)
const deletingId = ref<number | null>(null)
const drawerVisible = ref(false)
const filters = reactive({ provider: '', modelName: '' })
const page = ref(1)
const pageSize = ref(20)

const hasFilters = computed(() => filters.provider.trim() !== '' || filters.modelName.trim() !== '')

/** 前端分页：listPricing 返回筛选后的全量行，分页只切展示，不发新请求 */
const pagedRows = computed(() => {
  const start = (page.value - 1) * pageSize.value
  return rows.value.slice(start, start + pageSize.value)
})

/** 与后端 PricingCurrencies.SUPPORTED 保持一致（写入端点只接受这五种） */
const currencyOptions = ['USD', 'CNY', 'EUR', 'JPY', 'GBP']

const form = reactive({
  provider: '',
  modelName: '',
  inputPerMillion: 0,
  outputPerMillion: 0,
  currency: 'USD',
  effectiveFrom: '' as string,
})

/** 价格条目指标：条目数与币种数都是中性统计，「生效中」少于此前的条目数才算状态 */
const metricItems = computed<MetricStripItem[]>(() => {
  const total = rows.value.length
  const currencies = new Set(rows.value.map(row => row.currency || 'USD'))
  const now = Date.now()
  const effective = countEffectiveTiers(rows.value, now)
  return [
    { key: 'total', label: t('modelPricing.metric.total'), value: total },
    { key: 'currencies', label: t('modelPricing.metric.currencies'), value: currencies.size },
    {
      key: 'effective',
      label: t('modelPricing.metric.effective'),
      value: effective,
      tone: effective < total ? 'warning' : 'default',
    },
  ]
})

/** 单价必须是有限非负数；空值、NaN、负数一律拒（后端也要 > = 0） */
const isNonNegativeAmount = (value: unknown): boolean => {
  if (value === null || value === undefined || value === '') return false
  const parsed = typeof value === 'number' ? value : Number(value)
  return Number.isFinite(parsed) && parsed >= 0
}

/** 请求序号：只采纳最后一次 loadRows 的响应，避免慢请求覆盖新结果（#1820） */
let loadSeq = 0

const loadRows = async (): Promise<void> => {
  const seq = ++loadSeq
  loading.value = true
  loadError.value = false
  try {
    const data = await listPricing({
      provider: filters.provider.trim(),
      modelName: filters.modelName.trim(),
    })
    if (seq !== loadSeq) return
    rows.value = data
    // 行数变少后当前页可能越界，回退到第一页而不是展示空表
    if (rows.value.length > 0 && (page.value - 1) * pageSize.value >= rows.value.length) {
      page.value = 1
    }
  } catch (error) {
    if (seq !== loadSeq) return
    // 失败不清空 rows：已展示的数据比空表更接近真相；错误态与空态在模板里分开渲染
    loadError.value = true
    notifyFailure(t('modelPricing.loadFailedError'), error)
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

const handleReset = (): void => {
  filters.provider = ''
  filters.modelName = ''
  page.value = 1
  syncQueryToUrl()
  void loadRows()
}

/** 查询：回到第一页，并把筛选与分页写进 URL，刷新/分享后可复现 */
const handleQuery = (): void => {
  page.value = 1
  syncQueryToUrl()
  void loadRows()
}

const handleSizeChange = (): void => {
  page.value = 1
  syncQueryToUrl()
}

/** 从 URL 恢复筛选与分页（刷新/回退后不丢） */
const readFiltersFromUrl = (): void => {
  filters.provider = typeof route.query.provider === 'string' ? route.query.provider : ''
  filters.modelName = typeof route.query.modelName === 'string' ? route.query.modelName : ''
  page.value = Math.max(1, Number(route.query.page) || 1)
  pageSize.value = Number(route.query.size) || 20
}

const syncQueryToUrl = (): void => {
  const query: Record<string, string> = {}
  if (filters.provider.trim()) query.provider = filters.provider.trim()
  if (filters.modelName.trim()) query.modelName = filters.modelName.trim()
  if (page.value > 1) query.page = String(page.value)
  if (pageSize.value !== 20) query.size = String(pageSize.value)
  void router.replace({ query })
}

const openDrawer = (): void => {
  form.provider = ''
  form.modelName = ''
  form.inputPerMillion = 0
  form.outputPerMillion = 0
  form.currency = 'USD'
  form.effectiveFrom = ''
  drawerVisible.value = true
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
    drawerVisible.value = false
    await loadRows()
  } catch (error) {
    // 保存失败不关抽屉，用户可修正后重试
    notifyFailure(t('modelPricing.saveFailedError'), error)
  } finally {
    saving.value = false
  }
}

const handleDelete = async (row: ModelPricingRow): Promise<void> => {
  if (deletingId.value !== null) return
  deletingId.value = row.id
  try {
    await deletePricing(row.id)
    ElMessage.success(t('modelPricing.deleteSuccess'))
    await loadRows()
  } catch (error) {
    notifyFailure(t('modelPricing.deleteFailedError'), error)
  } finally {
    deletingId.value = null
  }
}

onMounted(() => {
  readFiltersFromUrl()
  void loadRows()
})
</script>

<style scoped>
.pricing-description {
  margin: 4px 0 0;
  color: var(--el-text-color-secondary);
  font-size: 13px;
}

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
