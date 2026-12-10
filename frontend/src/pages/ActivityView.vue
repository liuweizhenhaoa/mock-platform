<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from '../element'
import { exportActivity, listActivity } from '../api/collaboration'
import { describeApiError } from '../api/client'
import { useProjectStore } from '../store/project'
import { actorLabel } from '../utils/actor'
import PageHeader from '../components/ui/PageHeader.vue'
import PtBadge from '../components/ui/PtBadge.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'

const store = useProjectStore()
const loading = ref(false)
const loadError = ref('')
const page = ref(1)
const pageSize = ref(20)
const total = ref(0)
const rows = ref([])
const exporting = ref(false)
const dateRange = ref([])
const filters = reactive({ environment: '', actor: '', action: '', resourceType: '' })
const defaultRangeTime = [
  new Date(2000, 0, 1, 0, 0, 0),
  new Date(2000, 0, 1, 23, 59, 59)
]

const ACTION_OPTIONS = [
  { value: 'CREATED', label: '新增' },
  { value: 'UPDATED', label: '修改' },
  { value: 'ENABLED', label: '启用/续期' },
  { value: 'DISABLED', label: '停用' },
  { value: 'EXPIRED', label: '到期停用' },
  { value: 'DELETED', label: '删除' },
  { value: 'RESTORED', label: '恢复' },
  { value: 'ROLLED_BACK', label: '回滚' },
  { value: 'REQUESTED_DISABLE', label: '停用申请' },
  { value: 'EMERGENCY_STOP', label: '应急全停' },
  { value: 'EMERGENCY_RESTORED', label: '解除全停' }
]

const ACTION_META = Object.fromEntries(ACTION_OPTIONS.map((item) => [item.value, item]))
const TYPE_OPTIONS = [
  { value: 'HTTP', label: 'HTTP' },
  { value: 'METHOD', label: '方法' },
  { value: 'MQ', label: 'MQ' }
]

const envOptions = computed(() => store.environments || [])

watch(
  () => store.currentId,
  () => {
    page.value = 1
    load()
  },
  { immediate: true }
)

async function load() {
  if (!store.currentId) return
  loading.value = true
  loadError.value = ''
  try {
    const { data } = await listActivity(store.currentId, {
      ...queryParams(),
      page: page.value - 1,
      size: pageSize.value
    })
    rows.value = data.content || []
    total.value = data.totalElements || 0
  } catch (error) {
    rows.value = []
    total.value = 0
    loadError.value = describeApiError(error, '活动流加载失败')
  } finally {
    loading.value = false
  }
}

function queryParams() {
  const [start, end] = dateRange.value || []
  return {
    environment: filters.environment || undefined,
    actor: filters.actor || undefined,
    action: filters.action || undefined,
    resourceType: filters.resourceType || undefined,
    from: start ? new Date(start).toISOString() : undefined,
    to: end ? new Date(end).toISOString() : undefined
  }
}

function exportFilename(headers) {
  const disposition = headers?.['content-disposition'] || ''
  const utf8 = disposition.match(/filename\*=UTF-8''([^;]+)/i)
  if (utf8) return decodeURIComponent(utf8[1])
  const plain = disposition.match(/filename="?([^";]+)"?/i)
  return plain ? plain[1] : 'activity.csv'
}

async function exportCsv() {
  if (!store.currentId) return
  exporting.value = true
  try {
    const response = await exportActivity(store.currentId, queryParams())
    const blob = response.data instanceof Blob
      ? response.data
      : new Blob([response.data], { type: 'text/csv;charset=utf-8' })
    const url = URL.createObjectURL(blob)
    const anchor = document.createElement('a')
    anchor.href = url
    anchor.download = exportFilename(response.headers)
    document.body.appendChild(anchor)
    anchor.click()
    anchor.remove()
    URL.revokeObjectURL(url)
    const count = Number(response.headers?.['x-export-count'] ?? 0)
    if (response.headers?.['x-export-truncated'] === 'true') {
      ElMessage.warning(`已导出最近 ${count} 条（超过上限，较早记录未包含）`)
    } else {
      ElMessage.success(`已导出 ${count} 条活动记录`)
    }
  } catch (error) {
    ElMessage.error(describeApiError(error, '导出活动流失败'))
  } finally {
    exporting.value = false
  }
}

function applyFilters() {
  page.value = 1
  load()
}

function resetFilters() {
  filters.environment = ''
  filters.actor = ''
  filters.action = ''
  filters.resourceType = ''
  dateRange.value = []
  applyFilters()
}

function actionLabel(action) {
  return ACTION_META[action]?.label || action
}

function actionTag(action) {
  if (['DISABLED', 'EXPIRED', 'DELETED', 'EMERGENCY_STOP'].includes(action)) return 'danger'
  if (['CREATED', 'RESTORED', 'EMERGENCY_RESTORED'].includes(action)) return 'success'
  if (['REQUESTED_DISABLE', 'ROLLED_BACK'].includes(action)) return 'warning'
  return 'info'
}

function typeLabel(type) {
  return { HTTP_RULE: 'HTTP', METHOD_RULE: 'METHOD', MQ_RULE: 'MQ', ENVIRONMENT: '环境' }[type] || type
}

function pad(value) {
  return String(value).padStart(2, '0')
}

function formatTime(value) {
  if (!value) return '-'
  const date = new Date(value)
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} `
    + `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
}
</script>

<template>
  <div class="page">
    <PageHeader
      title="活动流"
      subtitle="记录谁在什么时候改了哪条规则，可按时间、环境、操作人与动作过滤并导出审计 CSV。"
    >
      <template #actions>
        <el-button :loading="exporting" :disabled="!store.currentId" @click="exportCsv">导出 CSV</el-button>
        <el-button @click="load">刷新</el-button>
      </template>
    </PageHeader>

    <div class="data-panel">
      <div class="filter-bar panel-toolbar">
        <el-date-picker
          v-model="dateRange"
          type="datetimerange"
          unlink-panels
          range-separator="至"
          start-placeholder="开始时间"
          end-placeholder="结束时间"
          :default-time="defaultRangeTime"
          class="filter-range"
          @change="applyFilters"
        />
        <el-select v-model="filters.environment" clearable placeholder="全部环境" class="filter-select" @change="applyFilters">
          <el-option v-for="env in envOptions" :key="env.id" :label="env.name" :value="env.code" />
        </el-select>
        <el-input
          v-model="filters.actor"
          clearable
          placeholder="操作人 / 本机用户"
          class="filter-select"
          @keyup.enter="applyFilters"
        />
        <el-select v-model="filters.action" clearable placeholder="操作类型" class="filter-select" @change="applyFilters">
          <el-option v-for="item in ACTION_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
        </el-select>
        <el-select v-model="filters.resourceType" clearable placeholder="资源类型" class="filter-select filter-select-sm" @change="applyFilters">
          <el-option v-for="item in TYPE_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
        </el-select>
        <div class="filter-actions">
          <el-button type="primary" @click="applyFilters">筛选</el-button>
          <el-button @click="resetFilters">重置</el-button>
        </div>
      </div>

      <div v-if="loadError" class="panel-body">
        <ErrorState title="活动流加载失败" :message="loadError" @retry="load" />
      </div>
      <div v-else-if="loading && !rows.length" class="panel-body">
        <LoadingSkeleton :rows="6" />
      </div>
      <EmptyState
        v-else-if="!rows.length"
        plain
        title="当前筛选条件下没有活动记录"
        description="修改 Mock 规则后这里会记录操作人、动作与变更摘要；也可以清空筛选条件后重试。"
      >
        <template #actions>
          <el-button @click="resetFilters">清空筛选</el-button>
        </template>
      </EmptyState>
      <template v-else>
        <el-table :data="rows" v-loading="loading">
          <el-table-column label="时间" width="172">
            <template #default="{ row }"><span class="time-cell">{{ formatTime(row.createdAt) }}</span></template>
          </el-table-column>
          <el-table-column label="操作人" width="120">
            <template #default="{ row }"><PtBadge tone="neutral">{{ actorLabel(row.actor) }}</PtBadge></template>
          </el-table-column>
          <el-table-column label="操作" width="110">
            <template #default="{ row }">
              <PtBadge :type="actionTag(row.action)">{{ actionLabel(row.action) }}</PtBadge>
            </template>
          </el-table-column>
          <el-table-column label="资源" width="90">
            <template #default="{ row }">
              <span class="mono">{{ typeLabel(row.resourceType) }}</span>
            </template>
          </el-table-column>
          <el-table-column prop="resourceName" label="规则" min-width="170" show-overflow-tooltip />
          <el-table-column prop="environmentCode" label="环境" width="130">
            <template #default="{ row }">{{ row.environmentCode || '-' }}</template>
          </el-table-column>
          <el-table-column prop="summary" label="变更摘要" min-width="260" show-overflow-tooltip />
        </el-table>

        <div class="pager">
          <el-pagination
            v-model:current-page="page"
            v-model:page-size="pageSize"
            :total="total"
            :page-sizes="[20, 50, 100]"
            layout="total, sizes, prev, pager, next"
            @current-change="load"
            @size-change="applyFilters"
          />
        </div>
      </template>
    </div>
  </div>
</template>

<style scoped>
.filter-bar {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  flex-wrap: wrap;
}

.filter-select {
  width: 150px;
}

.filter-range {
  width: 360px;
  max-width: 100%;
}

.filter-select-sm {
  width: 124px;
}

.filter-actions {
  display: flex;
  gap: var(--pt-space-2);
  margin-left: auto;
}

.time-cell {
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.pager {
  display: flex;
  justify-content: flex-end;
}

@media (max-width: 960px) {
  .filter-range,
  .filter-select,
  .filter-select-sm {
    width: calc(50% - var(--pt-space-1));
  }
  .filter-actions {
    width: 100%;
    margin-left: 0;
  }
}
</style>
