<script setup>
import { ref, watch } from 'vue'
import { ElMessage } from '../element'
import { getVersionDiff, listVersions, rollbackVersion } from '../api/collaboration'
import { formatDateTime } from '../utils/time'
import { confirmAction } from '../utils/confirm'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  projectId: { type: Number, required: true },
  resourceType: { type: String, required: true },
  ruleId: { type: Number, required: true },
  ruleLabel: { type: String, default: '' }
})
const emit = defineEmits(['update:modelValue', 'rolled-back'])

const versions = ref([])
const loading = ref(false)
const diff = ref(null)
const diffVisible = ref(false)
const rollingBack = ref(false)

watch(
  () => props.modelValue,
  (visible) => {
    if (visible) load()
  },
  { immediate: true }
)

async function load() {
  if (!props.projectId || !props.ruleId) return
  loading.value = true
  try {
    const { data } = await listVersions(props.projectId, props.resourceType, props.ruleId)
    versions.value = data || []
  } finally {
    loading.value = false
  }
}

async function showDiff(version) {
  try {
    const { data } = await getVersionDiff(props.projectId, props.resourceType, props.ruleId, version.id)
    diff.value = data
    diffVisible.value = true
  } catch (error) {
    ElMessage.error('版本对比加载失败')
  }
}

async function rollback(version) {
  if (!(await confirmAction(
    `回滚到版本 v${version.versionNumber}？回滚会生成一个新版本，当前配置会被覆盖。`,
    '回滚规则',
    { type: 'warning' }
  ))) return
  rollingBack.value = true
  try {
    await rollbackVersion(props.projectId, props.resourceType, props.ruleId, version.id)
    ElMessage.success('已回滚，并生成了新版本')
    emit('rolled-back')
    await load()
  } finally {
    rollingBack.value = false
  }
}

function formatTime(value) {
  return value ? formatDateTime(value) : '-'
}

function display(value) {
  if (value === null || value === undefined) return '∅'
  if (typeof value === 'object') return JSON.stringify(value)
  return String(value)
}
</script>

<template>
  <el-drawer
    :model-value="modelValue"
    :title="`版本历史 · ${ruleLabel || '规则'}`"
    size="700px"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <el-alert
      type="info"
      :closable="false"
      title="每次保存都会生成一个版本；回滚本身也会生成新版本。快照不包含账号、密码等敏感信息。"
      style="margin-bottom: 12px"
    />
    <el-table :data="versions" v-loading="loading" border size="small">
      <el-table-column prop="versionNumber" label="版本" width="70">
        <template #default="{ row }">v{{ row.versionNumber }}</template>
      </el-table-column>
      <el-table-column prop="summary" label="变更摘要" min-width="180" show-overflow-tooltip />
      <el-table-column prop="actor" label="操作人" width="110" />
      <el-table-column label="时间" width="160">
        <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="150" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" size="small" @click="showDiff(row)">对比</el-button>
          <el-button link type="warning" size="small" :loading="rollingBack" @click="rollback(row)">
            回滚
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="diffVisible" title="版本对比" width="760px">
      <template v-if="diff">
        <div class="muted" style="margin-bottom: 10px">
          v{{ diff.version?.versionNumber }} 对比
          <template v-if="diff.against">v{{ diff.against.versionNumber }}</template>
          <template v-else>（初始版本）</template>
          ，共 {{ diff.changes?.length || 0 }} 处变化
        </div>
        <el-empty v-if="!(diff.changes || []).length" description="两个版本没有差异" :image-size="60" />
        <el-table v-else :data="diff.changes" border size="small" max-height="420">
          <el-table-column prop="path" label="字段" width="220" />
          <el-table-column label="旧值" min-width="200">
            <template #default="{ row }"><span class="mono diff-value">{{ display(row.before) }}</span></template>
          </el-table-column>
          <el-table-column label="新值" min-width="200">
            <template #default="{ row }"><span class="mono diff-value">{{ display(row.after) }}</span></template>
          </el-table-column>
        </el-table>
      </template>
    </el-dialog>
  </el-drawer>
</template>

<style scoped>
.diff-value {
  white-space: pre-wrap;
  word-break: break-all;
  font-size: 12px;
}
</style>
