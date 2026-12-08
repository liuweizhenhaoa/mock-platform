<script setup>
import { ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { getVersionDiff, listVersions, rollbackVersion } from '../api/collaboration'
import { formatExpiry } from '../utils/expiry'

const props = defineProps({
  projectId: { type: Number, default: null },
  ruleId: { type: Number, default: null },
  ruleLabel: { type: String, default: '' },
  rule: { type: Object, default: null }
})
const emit = defineEmits(['rolled-back'])

const versions = ref([])
const loading = ref(false)
const diff = ref(null)
const diffVisible = ref(false)
const rollingBack = ref(false)

watch(
  () => [props.projectId, props.ruleId],
  () => load(),
  { immediate: true }
)

async function load() {
  if (!props.projectId || !props.ruleId) {
    versions.value = []
    return
  }
  loading.value = true
  try {
    const { data } = await listVersions(props.projectId, 'HTTP', props.ruleId)
    versions.value = data || []
  } catch (error) {
    versions.value = []
  } finally {
    loading.value = false
  }
}

async function showDiff(version) {
  try {
    const { data } = await getVersionDiff(props.projectId, 'HTTP', props.ruleId, version.id)
    diff.value = data
    diffVisible.value = true
  } catch (error) {
    ElMessage.error('版本对比加载失败')
  }
}

async function rollback(version) {
  try {
    await ElMessageBox.confirm(
      `回滚到版本 v${version.versionNumber}？回滚会生成一个新版本，当前配置会被覆盖。`,
      '回滚规则',
      { type: 'warning' }
    )
  } catch (error) {
    return
  }
  rollingBack.value = true
  try {
    await rollbackVersion(props.projectId, 'HTTP', props.ruleId, version.id)
    ElMessage.success('已回滚，并生成了新版本')
    emit('rolled-back')
    await load()
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '回滚失败')
  } finally {
    rollingBack.value = false
  }
}

function formatTime(value) {
  return value ? new Date(value).toLocaleString() : '-'
}

function display(value) {
  if (value === null || value === undefined) return '∅'
  if (typeof value === 'object') return JSON.stringify(value, null, 2)
  return String(value)
}
</script>

<template>
  <div class="version-panel">
    <div v-if="rule" class="version-meta">
      <div class="meta-cell">
        <span class="k">规则 ID</span>
        <span class="v mono">#{{ rule.id }}</span>
      </div>
      <div class="meta-cell">
        <span class="k">创建人</span>
        <span class="v">{{ rule.createdBy || '-' }}</span>
      </div>
      <div class="meta-cell">
        <span class="k">创建时间</span>
        <span class="v">{{ formatTime(rule.createdAt) }}</span>
      </div>
      <div class="meta-cell">
        <span class="k">最后更新</span>
        <span class="v">{{ formatTime(rule.updatedAt) }}</span>
      </div>
      <div class="meta-cell">
        <span class="k">有效期</span>
        <span class="v">{{ rule.expiresAt ? formatExpiry(rule.expiresAt) : '永久' }}</span>
      </div>
    </div>

    <div class="version-head">
      <div>
        <h3>版本历史{{ ruleLabel ? ` · ${ruleLabel}` : '' }}</h3>
        <p>每次保存都会生成一个版本；回滚本身也会生成新版本，快照不包含 Token、密码等凭据。</p>
      </div>
      <el-button size="small" :loading="loading" @click="load">刷新</el-button>
    </div>

    <el-table v-if="versions.length" :data="versions" v-loading="loading" border size="small">
      <el-table-column prop="versionNumber" label="版本" width="70">
        <template #default="{ row }"><span class="mono">v{{ row.versionNumber }}</span></template>
      </el-table-column>
      <el-table-column prop="summary" label="变更摘要" min-width="180" show-overflow-tooltip />
      <el-table-column prop="actor" label="操作人" width="110" />
      <el-table-column label="时间" width="170">
        <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="140">
        <template #default="{ row }">
          <el-button link type="primary" size="small" @click="showDiff(row)">对比</el-button>
          <el-button link type="warning" size="small" :loading="rollingBack" @click="rollback(row)">回滚</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-empty v-else-if="!loading" description="暂无版本记录，保存规则后会生成第一个版本" :image-size="64" />

    <el-dialog v-model="diffVisible" title="版本对比" width="760px">
      <template v-if="diff">
        <div class="muted diff-summary">
          v{{ diff.version?.versionNumber }} 对比
          <template v-if="diff.against">v{{ diff.against.versionNumber }}</template>
          <template v-else>（初始版本）</template>
          ，共 {{ diff.changes?.length || 0 }} 处变化
        </div>
        <el-empty v-if="!(diff.changes || []).length" description="两个版本没有差异" :image-size="60" />
        <el-table v-else :data="diff.changes" border size="small" max-height="420">
          <el-table-column label="字段" width="180">
            <template #default="{ row }">
              <span class="mono">{{ row.path || '（初始版本整条规则）' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="旧值" min-width="200">
            <template #default="{ row }"><span class="mono diff-value">{{ display(row.before) }}</span></template>
          </el-table-column>
          <el-table-column label="新值" min-width="200">
            <template #default="{ row }"><span class="mono diff-value">{{ display(row.after) }}</span></template>
          </el-table-column>
        </el-table>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.version-meta {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: var(--mp-space-2) var(--mp-space-4);
  padding: var(--mp-space-3);
  margin-bottom: var(--mp-space-4);
  background: var(--mp-surface-hover);
  border-radius: var(--mp-radius);
}

.meta-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.k {
  font-size: var(--mp-font-xs);
  line-height: var(--mp-line-xs);
  color: var(--mp-text-tertiary);
}

.v {
  font-size: var(--mp-font-sm);
  color: var(--mp-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.version-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--mp-space-3);
  margin-bottom: var(--mp-space-3);
}

.version-head h3 {
  margin: 0;
  font-size: var(--mp-font-base);
  line-height: var(--mp-line-base);
  font-weight: 600;
  color: var(--mp-text);
}

.version-head p {
  margin: 2px 0 0;
  font-size: var(--mp-font-xs);
  line-height: var(--mp-line-xs);
  color: var(--mp-text-tertiary);
}

.diff-summary {
  margin-bottom: var(--mp-space-3);
  font-size: var(--mp-font-xs);
}

.diff-value {
  font-size: var(--mp-font-xs);
  white-space: pre-wrap;
  word-break: break-all;
}

.muted {
  color: var(--mp-text-tertiary);
}

.mono {
  font-family: var(--mp-font-mono);
}
</style>
