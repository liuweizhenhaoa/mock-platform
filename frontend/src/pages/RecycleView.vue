<script setup>
import { ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { listRecycle, purgeRecycleItem, restoreRecycleItem } from '../api/collaboration'
import { describeApiError } from '../api/client'
import { useProjectStore } from '../store/project'
import { actorLabel } from '../utils/actor'
import PageHeader from '../components/ui/PageHeader.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'

const store = useProjectStore()
const loading = ref(false)
const loadError = ref('')
const rows = ref([])

watch(
  () => store.currentId,
  async (id) => {
    rows.value = []
    if (id) await load()
  },
  { immediate: true }
)

async function load() {
  if (!store.currentId) return
  loading.value = true
  loadError.value = ''
  try {
    const { data } = await listRecycle(store.currentId)
    rows.value = data || []
  } catch (error) {
    rows.value = []
    loadError.value = describeApiError(error, '回收站加载失败')
  } finally {
    loading.value = false
  }
}

async function restore(row) {
  try {
    await ElMessageBox.confirm(
      `恢复「${row.name}」？将按删除时的配置重新创建一条规则（新 ID，历史版本不恢复）。`,
      '恢复规则',
      { type: 'info' }
    )
  } catch (error) {
    return
  }
  const { data } = await restoreRecycleItem(store.currentId, row.id)
  if (data.restoredAsDisabled) {
    ElMessage.warning(`已恢复「${data.name}」：${data.message}`)
  } else {
    ElMessage.success(`已恢复「${data.name}」`)
  }
  await load()
}

async function purge(row) {
  try {
    await ElMessageBox.confirm(`彻底删除「${row.name}」？此操作不可撤销。`, '彻底删除', {
      type: 'warning',
      confirmButtonText: '彻底删除'
    })
  } catch (error) {
    return
  }
  await purgeRecycleItem(store.currentId, row.id)
  ElMessage.success('已彻底删除')
  await load()
}

function typeLabel(type) {
  return { HTTP_RULE: 'HTTP', METHOD_RULE: '方法', MQ_RULE: 'MQ' }[type] || type || '-'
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
      title="回收站"
      subtitle="删除的规则保留 30 天，期间可按删除时配置恢复（生成新 ID，不恢复历史版本）。"
    >
      <template #actions>
        <el-button @click="load">刷新</el-button>
      </template>
    </PageHeader>

    <div class="data-panel">
      <div class="panel-toolbar recycle-note">
        <span class="recycle-note-dot" aria-hidden="true">i</span>
        <span>快照不包含账号、密码等敏感信息；恢复后相关配置按当前项目重新生效。</span>
      </div>

      <div v-if="loadError" class="panel-body">
        <ErrorState title="回收站加载失败" :message="loadError" @retry="load" />
      </div>
      <div v-else-if="loading && !rows.length" class="panel-body">
        <LoadingSkeleton :rows="5" />
      </div>
      <EmptyState
        v-else-if="!rows.length"
        plain
        title="回收站是空的"
        description="删除的规则会在这里保留 30 天，期间可以恢复或彻底删除。"
        icon="box"
      />
      <el-table v-else :data="rows" v-loading="loading">
        <el-table-column prop="name" label="规则" min-width="200" show-overflow-tooltip />
        <el-table-column label="类型" width="96">
          <template #default="{ row }">
            <span class="pt-badge pt-badge--neutral">{{ typeLabel(row.type) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="来源" width="96">
          <template #default="{ row }">
            <el-tooltip
              v-if="row.source === 'ANNOTATION'"
              :content="`注解 ${row.annotationKey || '-'} · 探针 ${row.agentId || '-'}`"
              placement="top"
            >
              <span class="pt-badge pt-badge--warn">注解</span>
            </el-tooltip>
            <span v-else class="pt-badge pt-badge--neutral">手工</span>
          </template>
        </el-table-column>
        <el-table-column label="环境" width="130">
          <template #default="{ row }">{{ row.environmentCode || '项目级' }}</template>
        </el-table-column>
        <el-table-column label="删除人" width="110">
          <template #default="{ row }">{{ actorLabel(row.deletedBy) }}</template>
        </el-table-column>
        <el-table-column label="删除时间" width="172">
          <template #default="{ row }"><span class="time-cell">{{ formatTime(row.deletedAt) }}</span></template>
        </el-table-column>
        <el-table-column label="剩余保留" width="104">
          <template #default="{ row }">
            <span class="pt-pill" :class="{ 'is-danger': row.remainingDays <= 3 }">{{ row.remainingDays }} 天</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="150" fixed="right">
          <template #default="{ row }">
            <div class="row-actions">
              <el-button link type="primary" @click="restore(row)">恢复</el-button>
              <el-button link type="danger" @click="purge(row)">彻底删除</el-button>
            </div>
          </template>
        </el-table-column>
      </el-table>
    </div>
  </div>
</template>

<style scoped>
.recycle-note {
  display: flex;
  align-items: center;
  gap: var(--mp-space-2);
  font-size: var(--mp-font-xs);
  line-height: var(--mp-line-xs);
  color: var(--mp-text-secondary);
}

.recycle-note-dot {
  width: 16px;
  height: 16px;
  flex: none;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 50%;
  background: var(--mp-surface-selected);
  color: var(--mp-primary);
  font-size: 10px;
  font-weight: 700;
  font-style: normal;
}

.time-cell {
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.row-actions {
  display: flex;
  align-items: center;
  gap: var(--mp-space-2);
  white-space: nowrap;
}
</style>
