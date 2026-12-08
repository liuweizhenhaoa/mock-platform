<script setup>
import { ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { listRecycle, purgeRecycleItem, restoreRecycleItem } from '../api/collaboration'
import { useProjectStore } from '../store/project'
import { actorLabel } from '../utils/actor'

const store = useProjectStore()
const loading = ref(false)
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
  try {
    const { data } = await listRecycle(store.currentId)
    rows.value = data || []
  } finally {
    loading.value = false
  }
}

async function restore(row) {
  await ElMessageBox.confirm(
    `恢复「${row.name}」？将按删除时的配置重新创建一条规则（新 ID，历史版本不恢复）。`,
    '恢复规则',
    { type: 'info' }
  )
  const { data } = await restoreRecycleItem(store.currentId, row.id)
  if (data.restoredAsDisabled) {
    ElMessage.warning(`已恢复「${data.name}」：${data.message}`)
  } else {
    ElMessage.success(`已恢复「${data.name}」`)
  }
  await load()
}

async function purge(row) {
  await ElMessageBox.confirm(`彻底删除「${row.name}」？此操作不可撤销。`, '彻底删除', {
    type: 'warning',
    confirmButtonText: '彻底删除'
  })
  await purgeRecycleItem(store.currentId, row.id)
  ElMessage.success('已彻底删除')
  await load()
}

function formatTime(value) {
  return value ? new Date(value).toLocaleString() : '-'
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <h2 class="page-title">
        回收站
        <small>删除的规则保留 30 天，期间可恢复</small>
      </h2>
      <el-button @click="load">刷新</el-button>
    </div>

    <el-alert
      type="info"
      :closable="false"
      title="快照不含账号、密码等敏感信息；恢复后相关配置按当前项目重新生效。"
      style="margin-bottom: 12px"
    />

    <el-table :data="rows" v-loading="loading" border>
      <el-table-column prop="name" label="规则" min-width="200" show-overflow-tooltip />
      <el-table-column label="类型" width="90">
        <template #default="{ row }">
          <el-tag size="small">{{ row.type }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="来源" width="90">
        <template #default="{ row }">
          <el-tooltip
            v-if="row.source === 'ANNOTATION'"
            :content="`注解 ${row.annotationKey || '-'} · Agent ${row.agentId || '-'}`"
            placement="top"
          >
            <el-tag size="small" type="warning">注解</el-tag>
          </el-tooltip>
          <el-tag v-else size="small" type="info">手工</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="环境" width="140">
        <template #default="{ row }">{{ row.environmentCode || '项目级' }}</template>
      </el-table-column>
      <el-table-column label="删除人" width="110">
        <template #default="{ row }">{{ actorLabel(row.deletedBy) }}</template>
      </el-table-column>
      <el-table-column label="删除时间" width="160">
        <template #default="{ row }">{{ formatTime(row.deletedAt) }}</template>
      </el-table-column>
      <el-table-column label="剩余保留" width="110">
        <template #default="{ row }">
          <el-tag size="small" :type="row.remainingDays <= 3 ? 'danger' : 'info'">
            {{ row.remainingDays }} 天
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="150" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" size="small" @click="restore(row)">恢复</el-button>
          <el-button link type="danger" size="small" @click="purge(row)">彻底删除</el-button>
        </template>
      </el-table-column>
    </el-table>
  </div>
</template>
