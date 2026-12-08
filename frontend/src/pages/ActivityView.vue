<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { listActivity } from '../api/collaboration'
import { describeApiError } from '../api/client'
import { useProjectStore } from '../store/project'
import { actorLabel } from '../utils/actor'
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
const filters = reactive({ environment: '', actor: '', action: '', resourceType: '' })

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
      environment: filters.environment || undefined,
      actor: filters.actor || undefined,
      action: filters.action || undefined,
      resourceType: filters.resourceType || undefined,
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

function applyFilters() {
  page.value = 1
  load()
}

function resetFilters() {
  filters.environment = ''
  filters.actor = ''
  filters.action = ''
  filters.resourceType = ''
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

function formatTime(value) {
  return value ? new Date(value).toLocaleString() : '-'
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <h2 class="page-title">
        活动流
        <small>谁在什么时候改了哪条规则</small>
      </h2>
      <el-button @click="load">刷新</el-button>
    </div>

    <div class="filter-bar">
      <el-select v-model="filters.environment" clearable placeholder="全部环境" style="width: 160px">
        <el-option v-for="env in envOptions" :key="env.id" :label="env.name" :value="env.code" />
      </el-select>
      <el-input v-model="filters.actor" clearable placeholder="操作人 / 本机用户" style="width: 160px" />
      <el-select v-model="filters.action" clearable placeholder="操作类型" style="width: 150px">
        <el-option v-for="item in ACTION_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
      </el-select>
      <el-select v-model="filters.resourceType" clearable placeholder="资源类型" style="width: 130px">
        <el-option v-for="item in TYPE_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
      </el-select>
      <el-button type="primary" @click="applyFilters">筛选</el-button>
      <el-button @click="resetFilters">重置</el-button>
    </div>

    <ErrorState v-if="loadError" title="活动流加载失败" :message="loadError" @retry="load" />
    <LoadingSkeleton v-else-if="loading && !rows.length" :rows="6" />
    <EmptyState
      v-else-if="!rows.length"
      title="当前筛选条件下没有活动记录"
      description="修改 Mock 规则后这里会记录操作人、动作与变更摘要；也可以清空筛选条件后重试。"
    >
      <template #actions>
        <el-button @click="resetFilters">清空筛选</el-button>
      </template>
    </EmptyState>
    <el-table v-else :data="rows" v-loading="loading" border>
      <el-table-column label="时间" width="160">
        <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column label="操作人" width="120">
        <template #default="{ row }"><el-tag size="small">{{ actorLabel(row.actor) }}</el-tag></template>
      </el-table-column>
      <el-table-column label="操作" width="110">
        <template #default="{ row }">
          <el-tag size="small" :type="actionTag(row.action)">{{ actionLabel(row.action) }}</el-tag>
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

    <div v-if="!loadError && rows.length" class="pager">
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
  </div>
</template>

<style scoped>
.filter-bar {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}
.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 12px;
}
</style>
