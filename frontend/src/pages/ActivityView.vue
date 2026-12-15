<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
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
import PtIcon from '../components/ui/PtIcon.vue'
import { useListSelection } from '../composables/useListSelection'
import {
  activityFilterQuery,
  appliedActivityFilterQuery,
  hasPendingActivityFilters,
  mergeActivityFilterQuery,
  readActivityFilters
} from '../utils/activityQuery'

const store = useProjectStore()
const route = useRoute()
const router = useRouter()
const loading = ref(false)
const loadError = ref('')
const page = ref(1)
const pageSize = ref(20)
const total = ref(0)
const rows = ref([])
const exporting = ref(false)

const eventSelection = useListSelection({
  items: rows,
  getId: (row) => row.id,
  param: 'id',
  fallback: true
})
const selectedEvent = computed(() => eventSelection.selected.value)
const initialActivityFilters = readActivityFilters(route.query)
const dateRange = ref(initialActivityFilters.dateRange)
const filters = reactive({ ...initialActivityFilters.filters })
const filtersPending = computed(() => hasPendingActivityFilters(route.query, filters, dateRange.value))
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

function filtersSignature(filterState, range) {
  return JSON.stringify(activityFilterQuery(filterState, range))
}

function querySignature(query) {
  const keys = Object.keys(query || {}).sort()
  return JSON.stringify(keys.map((key) => [key, query[key]]))
}

function routeFilterSignature() {
  const parsed = readActivityFilters(route.query)
  return filtersSignature(parsed.filters, parsed.dateRange)
}

let lastRouteFilterKey = routeFilterSignature()

watch(
  routeFilterSignature,
  (nextKey) => {
    if (nextKey === lastRouteFilterKey) return
    lastRouteFilterKey = nextKey
    const parsed = readActivityFilters(route.query)
    Object.assign(filters, parsed.filters)
    dateRange.value = parsed.dateRange
    page.value = 1
    load()
  }
)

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
      ...appliedQueryParams(),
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

function appliedQueryParams() {
  return appliedActivityFilterQuery(route.query)
}

// Pagination, refresh and export all read the filters already active in the URL, never pending input.
function handleSizeChange() {
  page.value = 1
  load()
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
    const response = await exportActivity(store.currentId, appliedQueryParams())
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

async function applyFilters() {
  const nextQuery = mergeActivityFilterQuery(route.query, filters, dateRange.value)
  const nextKey = filtersSignature(filters, dateRange.value)
  if (querySignature(route.query) === querySignature(nextQuery)) {
    lastRouteFilterKey = nextKey
    page.value = 1
    await load()
    return
  }
  const filtersChanged = nextKey !== lastRouteFilterKey
  await router.push({ path: route.path, query: nextQuery, hash: route.hash })
  if (!filtersChanged) {
    page.value = 1
    await load()
  }
}

async function resetFilters() {
  filters.environment = ''
  filters.actor = ''
  filters.action = ''
  filters.resourceType = ''
  dateRange.value = []
  await applyFilters()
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

function handleKeydown(event) {
  eventSelection.onKeydown(event)
}

function closeDetail() {
  eventSelection.clear()
}

function prettyDetail(value) {
  if (!value) return ''
  try {
    return JSON.stringify(JSON.parse(value), null, 2)
  } catch (error) {
    return value
  }
}

async function copyEvent() {
  const row = selectedEvent.value
  if (!row) return
  const text = [
    `${actionLabel(row.action)} · ${typeLabel(row.resourceType)} · ${row.resourceName || '-'}`,
    `${actorLabel(row.actor)} · ${formatTime(row.createdAt)} · ${row.environmentCode || '-'}`,
    row.summary || '',
    prettyDetail(row.detail)
  ].filter(Boolean).join('\n')
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success('活动详情已复制')
  } catch (error) {
    ElMessage.warning('复制失败，请手动选择文本')
  }
}

function openResource() {
  const row = selectedEvent.value
  if (!row?.resourceId) return
  const projectCode = store.currentProject?.code
  const envCode = row.environmentCode || store.currentEnvironmentCode
  if (!projectCode || !envCode) return
  const section = {
    HTTP_RULE: 'http-rules',
    METHOD_RULE: 'method-rules',
    MQ_RULE: 'mq'
  }[row.resourceType]
  if (!section) return
  const path = `/p/${projectCode}/e/${envCode}/${section}`
  const query = section === 'mq' ? undefined : { editRuleId: String(row.resourceId) }
  router.push({ path, query })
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

    <div class="data-panel activity-filter-panel">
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
      <p v-if="filtersPending" class="activity-filter-pending" role="status">
        筛选条件已修改但尚未应用：翻页、刷新和导出仍使用地址栏中已生效的筛选；按回车或点「筛选」应用新条件。
      </p>
      <p v-else class="activity-filter-hint">条件会同步到地址栏，刷新或分享可恢复当前筛选；回车或点「筛选」立即生效。</p>
    </div>

    <div v-if="loadError" class="data-panel activity-state">
      <ErrorState title="活动流加载失败" :message="loadError" @retry="load" />
    </div>
    <div v-else-if="loading && !rows.length" class="data-panel activity-state">
      <LoadingSkeleton :rows="6" />
    </div>
    <div v-else-if="!rows.length" class="data-panel activity-state">
      <EmptyState
        plain
        title="当前筛选条件下没有活动记录"
        description="修改 Mock 规则后这里会记录操作人、动作与变更摘要；也可以清空筛选条件后重试。"
      >
        <template #actions>
          <el-button @click="resetFilters">清空筛选</el-button>
        </template>
      </EmptyState>
    </div>

    <div
      v-else
      class="md-layout activity-layout"
      :class="{ 'has-selection': Boolean(selectedEvent) }"
      @keydown="handleKeydown"
    >
      <aside class="md-list-panel">
        <div class="md-list-head">
          <div class="md-list-title">
            <span>活动记录</span>
            <small>{{ total }} 条</small>
          </div>
        </div>
        <div class="md-list-scroll" v-loading="loading">
          <div
            v-for="row in rows"
            :key="row.id"
            class="md-item activity-item"
            :class="{ 'is-active': selectedEvent?.id === row.id }"
            role="button"
            tabindex="0"
            @click="eventSelection.select(row)"
            @keydown.enter.self="eventSelection.select(row)"
          >
            <div class="md-item-main">
              <div class="activity-item-top">
                <span class="activity-item-time mono">{{ formatTime(row.createdAt) }}</span>
                <PtBadge :type="actionTag(row.action)">{{ actionLabel(row.action) }}</PtBadge>
              </div>
              <div class="md-item-title">
                <span>{{ row.resourceName || '-' }}</span>
              </div>
              <div class="md-item-meta">
                <span>{{ typeLabel(row.resourceType) }}</span>
                <span>·</span>
                <span>{{ row.environmentCode || '-' }}</span>
                <span>·</span>
                <span>{{ actorLabel(row.actor) }}</span>
              </div>
              <div class="activity-item-summary">{{ row.summary || '-' }}</div>
            </div>
          </div>
        </div>
        <div class="md-list-foot">
          <el-pagination
            v-model:current-page="page"
            v-model:page-size="pageSize"
            :total="total"
            :page-sizes="[20, 50, 100]"
            layout="sizes, prev, pager, next"
            small
            @current-change="load"
            @size-change="handleSizeChange"
          />
          <div class="md-kbd-hint activity-kbd">
            <kbd>↑</kbd><kbd>↓</kbd> 切换记录
            <span class="muted">·</span>
            <kbd>Esc</kbd> 取消选中
          </div>
        </div>
      </aside>

      <section class="md-detail-panel activity-detail">
        <button type="button" class="md-detail-close" aria-label="关闭详情" @click="closeDetail">
          <PtIcon name="x" :size="16" />
        </button>
        <template v-if="selectedEvent">
          <div class="md-detail-head">
            <div>
              <div class="md-detail-title">{{ selectedEvent.resourceName || '活动记录' }}</div>
              <div class="activity-detail-sub">
                <PtBadge :type="actionTag(selectedEvent.action)">{{ actionLabel(selectedEvent.action) }}</PtBadge>
                <span class="mono">{{ typeLabel(selectedEvent.resourceType) }}</span>
                <span>{{ formatTime(selectedEvent.createdAt) }}</span>
              </div>
            </div>
            <div class="md-detail-actions">
              <el-button size="small" @click="copyEvent">复制详情</el-button>
              <el-button
                v-if="selectedEvent.resourceId"
                size="small"
                type="primary"
                @click="openResource"
              >打开相关规则</el-button>
            </div>
          </div>
          <div class="md-detail-body">
            <section class="md-section">
              <h4>变更摘要</h4>
              <p class="activity-summary">{{ selectedEvent.summary || '-' }}</p>
            </section>
            <section class="md-section">
              <h4>事件信息</h4>
              <dl class="md-fields">
                <div class="md-field">
                  <dt>操作人</dt>
                  <dd>{{ actorLabel(selectedEvent.actor) }}</dd>
                </div>
                <div class="md-field">
                  <dt>动作</dt>
                  <dd>{{ actionLabel(selectedEvent.action) }}</dd>
                </div>
                <div class="md-field">
                  <dt>资源类型</dt>
                  <dd>{{ typeLabel(selectedEvent.resourceType) }}</dd>
                </div>
                <div class="md-field">
                  <dt>资源 ID</dt>
                  <dd class="mono">{{ selectedEvent.resourceId || '-' }}</dd>
                </div>
                <div class="md-field">
                  <dt>环境</dt>
                  <dd>{{ selectedEvent.environmentCode || '-' }}</dd>
                </div>
                <div class="md-field">
                  <dt>发生时间</dt>
                  <dd>{{ formatTime(selectedEvent.createdAt) }}</dd>
                </div>
                <div class="md-field">
                  <dt>事件 ID</dt>
                  <dd class="mono">#{{ selectedEvent.id }}</dd>
                </div>
              </dl>
            </section>
            <section v-if="selectedEvent.detail" class="md-section">
              <h4>变更明细</h4>
              <pre class="md-json">{{ prettyDetail(selectedEvent.detail) }}</pre>
            </section>
          </div>
        </template>
        <div v-else class="md-empty">
          <div class="md-empty-icon"><PtIcon name="activity" :size="20" /></div>
          <h3>选择一条活动记录</h3>
          <p>点左侧任意记录即可在右侧查看操作人、动作、环境与完整变更明细，不需要跳转页面。</p>
          <div class="md-empty-actions">
            <el-button :disabled="!rows.length" @click="eventSelection.resume()">回到默认选中</el-button>
          </div>
          <div class="md-kbd-hint">
            <kbd>↑</kbd><kbd>↓</kbd> 切换记录
            <span class="muted">·</span>
            <kbd>Esc</kbd> 取消选中
          </div>
        </div>
      </section>

      <div v-if="selectedEvent" class="md-scrim" @click="closeDetail" />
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

.activity-filter-panel {
  margin-bottom: 12px;
}

.activity-filter-panel > .filter-bar {
  border-bottom: none;
}

.activity-filter-hint {
  margin: 0;
  padding: 0 14px 10px;
  color: var(--pt-faint);
  font-size: 11px;
  line-height: 1.5;
}

.activity-filter-pending {
  margin: 0;
  padding: 8px 14px;
  border-top: 1px solid var(--el-color-warning-light-7);
  background: var(--el-color-warning-light-9);
  color: var(--el-color-warning);
  font-size: 12px;
  line-height: 1.5;
}

.activity-state {
  margin-bottom: 12px;
}

.activity-state > .panel-body {
  padding: 14px;
}

.activity-layout {
  margin-top: 0;
}

.activity-item {
  align-items: flex-start;
}

.activity-item-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 2px;
}

.activity-item-time {
  flex: none;
  font-size: 10.5px;
  line-height: 16px;
  color: var(--pt-faint);
}

.activity-item-summary {
  margin-top: 3px;
  font-size: 11px;
  line-height: 16px;
  color: var(--pt-muted);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.activity-item .md-item-flags {
  align-items: flex-start;
}

.md-list-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.activity-kbd {
  margin-left: auto;
}

.md-list-foot :deep(.el-pagination) {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  align-items: center;
  row-gap: 6px;
  white-space: normal;
}

/* The fixed 300px sidebar cannot fit the size selector and pager on one line:
   give the selector its own centered row and keep the pager on the second. */
@media (min-width: 1101px) {
  .md-list-foot :deep(.el-pagination__sizes) {
    flex: 0 0 100%;
    margin-left: 0;
    display: flex;
    justify-content: center;
  }

  .md-list-foot :deep(.el-pagination .btn-prev) {
    margin-left: 0;
  }
}

.activity-detail-sub {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: 6px;
  font-size: 11px;
  color: var(--pt-muted);
}

.activity-summary {
  margin: 0;
  font-size: 13px;
  line-height: 1.7;
  color: var(--pt-text);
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
