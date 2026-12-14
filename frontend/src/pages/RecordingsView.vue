<script setup>
import { computed, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from '../element'
import { useProjectStore } from '../store/project'
import {
  clearRecordings,
  deleteRecording,
  generateRecordingRule,
  listRecordings,
  updateRecordingSettings
} from '../api/recordings'
import PageHeader from '../components/ui/PageHeader.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import { formatDateTime } from '../utils/time'

const store = useProjectStore()
const router = useRouter()

const project = computed(() => store.currentProject)
const environment = computed(() => store.currentEnvironment)
const environmentCode = computed(() => store.currentEnvironmentCode || undefined)
const isProduction = computed(() => store.isProduction)
const envLabel = computed(() =>
  environment.value ? `${environment.value.name} (${environment.value.code})` : '默认环境'
)

const items = ref([])
const settings = ref({ enabled: false, maxBodyBytes: 0, maxEntries: 0, retentionSeconds: 0 })
const loading = ref(false)
const loadError = ref('')
const savingSwitch = ref(false)
const generatingId = ref(null)
const detail = ref(null)
const detailOpen = computed({
  get: () => Boolean(detail.value),
  set: (value) => { if (!value) detail.value = null }
})

const duplicateCounts = computed(() => {
  const counts = new Map()
  for (const item of items.value) {
    const key = `${String(item.method || '').toUpperCase()} ${item.path || ''}`
    counts.set(key, (counts.get(key) || 0) + 1)
  }
  return counts
})

const limitsText = computed(() => {
  const mb = settings.value.maxBodyBytes
    ? `${(settings.value.maxBodyBytes / 1024).toFixed(1)} KB`
    : '未配置'
  const minutes = settings.value.retentionSeconds
    ? Math.round(settings.value.retentionSeconds / 60)
    : 0
  return `单个体 ${mb} · 最多 ${settings.value.maxEntries || 0} 条 · 保留 ${minutes} 分钟`
})

watch(
  () => [store.currentId, store.currentEnvironmentId],
  async ([id]) => {
    items.value = []
    detail.value = null
    if (id) await load()
  },
  { immediate: true }
)

function errorText(error, fallback) {
  return error?.response?.data?.message || error?.message || fallback
}

async function load() {
  if (!store.currentId) return
  loading.value = true
  loadError.value = ''
  try {
    const { data } = await listRecordings(store.currentId, environmentCode.value)
    items.value = data.items || []
    settings.value = data.settings || settings.value
  } catch (error) {
    loadError.value = errorText(error, '录制列表加载失败')
  } finally {
    loading.value = false
  }
}

async function toggleRecording(value) {
  savingSwitch.value = true
  try {
    const { data } = await updateRecordingSettings(store.currentId, environmentCode.value, value)
    settings.value = data
    ElMessage.success(value
      ? '已开启录制；探针会在下一次心跳（约 10 秒）后开始上传'
      : '已暂停录制；已录制的数据仍保留在原保留期内')
  } catch (error) {
    ElMessage.error(errorText(error, '录制开关更新失败'))
    await load()
  } finally {
    savingSwitch.value = false
  }
}

async function removeItem(row) {
  try {
    await ElMessageBox.confirm(
      `删除 ${row.method} ${row.path} 的这条录制？此操作不可恢复。`,
      '删除录制',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }
    )
  } catch (error) {
    return
  }
  try {
    await deleteRecording(row.id)
    if (detail.value?.id === row.id) detail.value = null
    await load()
    ElMessage.success('录制已删除')
  } catch (error) {
    ElMessage.error(errorText(error, '删除失败'))
  }
}

async function clearAll() {
  try {
    await ElMessageBox.confirm(
      `将清空环境「${envLabel.value}」的全部录制（当前 ${items.value.length} 条），其他环境不受影响。`,
      '清空录制',
      { type: 'warning', confirmButtonText: '清空当前环境', cancelButtonText: '取消' }
    )
  } catch (error) {
    return
  }
  try {
    const { data } = await clearRecordings(store.currentId, environmentCode.value)
    detail.value = null
    await load()
    ElMessage.success(`已清空 ${data.deleted} 条录制`)
  } catch (error) {
    ElMessage.error(errorText(error, '清空失败'))
  }
}

async function generate(row, allowDuplicate = false) {
  if (generatingId.value) return
  generatingId.value = row.id
  try {
    const { data } = await generateRecordingRule(row.id, allowDuplicate)
    if (data.duplicate && !data.created) {
      const existing = (data.existingRules || [])
        .map((rule) => `#${rule.id} ${rule.name}（${rule.enabled ? '启用中' : '已停用'}）`)
        .join('\n')
      try {
        await ElMessageBox.confirm(
          `已存在同一 method+path+目标服务的规则：\n${existing}\n\n继续会再生成一条默认停用的草稿，建议先编辑合并。`,
          '存在重复规则',
          { type: 'warning', confirmButtonText: '仍然生成草稿', cancelButtonText: '取消' }
        )
      } catch (error) {
        return
      }
      await generate(row, true)
      return
    }
    if (data.created) {
      try {
        await ElMessageBox.confirm(
          `已生成规则 #${data.ruleId}「${data.ruleName}」，默认停用。请检查响应内容和目标服务后再启用。`,
          '规则已生成',
          { type: 'success', confirmButtonText: '去编辑', cancelButtonText: '留在本页' }
        )
        openRule(data.ruleId)
      } catch (error) {
        // Staying on the recording page is a valid choice.
      }
    }
  } catch (error) {
    ElMessage.error(errorText(error, '生成规则失败'))
  } finally {
    generatingId.value = null
  }
}

function openRule(ruleId) {
  if (!project.value || !environment.value) return
  router.push({
    path: `/p/${project.value.code}/e/${environment.value.code}/http-rules`,
    query: { editRuleId: String(ruleId) }
  })
}

function prettyHeaders(raw) {
  if (!raw) return '{}'
  try {
    return JSON.stringify(JSON.parse(raw), null, 2)
  } catch (error) {
    return raw
  }
}

function bodyLabel(value, truncated, skipped) {
  if (skipped) return '已跳过'
  if (value == null) return '空'
  if (truncated) return `已截断 · ${value.length} 字符`
  return `${value.length} 字符`
}

function statusType(status) {
  if (!status) return 'info'
  if (status >= 500) return 'danger'
  if (status >= 400) return 'warning'
  return 'success'
}

function methodType(method) {
  const value = String(method || '').toUpperCase()
  if (value === 'GET') return 'success'
  if (value === 'POST') return 'primary'
  if (value === 'PUT' || value === 'PATCH') return 'warning'
  if (value === 'DELETE') return 'danger'
  return 'info'
}
</script>

<template>
  <div class="page">
    <PageHeader title="流量录制" :subtitle="`记录探针出站请求/响应并生成停用规则 · 当前环境 ${envLabel}`">
      <template #actions>
        <el-button :loading="loading" @click="load">刷新</el-button>
        <el-button :disabled="!items.length" @click="clearAll">清空</el-button>
        <span class="switch-label">录制</span>
        <el-switch
          :model-value="settings.enabled"
          :loading="savingSwitch"
          :disabled="isProduction"
          @update:model-value="toggleRecording"
        />
      </template>
    </PageHeader>

    <div class="recording-tip">
      <strong>探针侧需显式开启</strong>
      ：启动参数或环境变量设置 <code>recordEnabled=true</code>（默认关闭）后，此处开关才能生效；
      关闭时探针不做任何抓取。上传前已脱敏 Authorization、Cookie、Token/密码字段，二进制与超限体只保留标记。
      <span v-if="isProduction" class="prod">生产环境不允许开启录制。</span>
    </div>

    <div class="recording-meta">
      <span>{{ limitsText }}</span>
      <span v-if="settings.enabled" class="live">探针约 10 秒内同步开关</span>
      <span v-else class="paused">当前已暂停</span>
    </div>

    <ErrorState v-if="loadError" :message="loadError" @retry="load" />

    <el-table
      v-else
      v-loading="loading"
      :data="items"
      class="recording-table"
      empty-text="暂无录制"
      @row-dblclick="(row) => (detail = row)"
    >
      <el-table-column label="时间" width="170">
        <template #default="{ row }">{{ formatDateTime(row.recordedAt) }}</template>
      </el-table-column>
      <el-table-column label="请求" min-width="300">
        <template #default="{ row }">
          <div class="request-cell">
            <el-tag :type="methodType(row.method)" size="small" effect="plain">{{ row.method }}</el-tag>
            <span class="path" :title="row.path">{{ row.path }}</span>
            <span v-if="row.query" class="query" :title="row.query">?{{ row.query }}</span>
            <el-tag
              v-if="(duplicateCounts.get(`${String(row.method || '').toUpperCase()} ${row.path}`) || 0) > 1"
              type="warning"
              size="small"
              effect="light"
            >
              重复 {{ duplicateCounts.get(`${String(row.method || '').toUpperCase()} ${row.path}`) }}
            </el-tag>
          </div>
          <div class="sub">{{ row.targetHost || '未知目标服务' }}</div>
        </template>
      </el-table-column>
      <el-table-column label="响应" width="120">
        <template #default="{ row }">
          <el-tag :type="statusType(row.responseStatus)" size="small" effect="plain">
            {{ row.responseStatus || '无状态' }}
          </el-tag>
          <div class="sub">{{ row.contentType || '-' }}</div>
        </template>
      </el-table-column>
      <el-table-column label="耗时" width="90">
        <template #default="{ row }">{{ row.durationMs }} ms</template>
      </el-table-column>
      <el-table-column label="请求体 / 响应体" width="220">
        <template #default="{ row }">
          <div class="sub">请求：{{ bodyLabel(row.requestBody, row.requestTruncated, row.requestSkipped) }}</div>
          <div class="sub">响应：{{ bodyLabel(row.responseBody, row.responseTruncated, row.responseSkipped) }}</div>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="190" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="detail = row">详情</el-button>
          <el-button
            link
            type="primary"
            :loading="generatingId === row.id"
            @click="generate(row)"
          >
            生成规则
          </el-button>
          <el-button link type="danger" @click="removeItem(row)">删除</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <EmptyState
          title="还没有录制"
          description="确认探针已设置 recordEnabled=true，并在右上角开启录制；探针会在下一次心跳后开始上传。"
        />
      </template>
    </el-table>

    <el-drawer v-model="detailOpen" title="录制详情" size="560px">
      <template v-if="detail">
        <div class="detail-title">{{ detail.method }} {{ detail.path }}</div>
        <div class="detail-sub">{{ detail.targetHost || '未知目标服务' }} · {{ formatDateTime(detail.recordedAt) }}</div>
        <el-descriptions :column="2" border size="small" class="detail-desc">
          <el-descriptions-item label="状态码">{{ detail.responseStatus || '无' }}</el-descriptions-item>
          <el-descriptions-item label="耗时">{{ detail.durationMs }} ms</el-descriptions-item>
          <el-descriptions-item label="Content-Type">{{ detail.contentType || '-' }}</el-descriptions-item>
          <el-descriptions-item label="查询参数">{{ detail.query || '-' }}</el-descriptions-item>
        </el-descriptions>

        <div class="detail-section">
          <div class="detail-heading">请求头（已脱敏）</div>
          <pre class="code-block">{{ prettyHeaders(detail.requestHeaders) }}</pre>
        </div>
        <div class="detail-section">
          <div class="detail-heading">
            请求体
            <span v-if="detail.requestSkipped" class="warn">二进制或不可读，已跳过</span>
            <span v-else-if="detail.requestTruncated" class="warn">超过上限，已截断</span>
          </div>
          <pre class="code-block">{{ detail.requestBody || '（空）' }}</pre>
        </div>
        <div class="detail-section">
          <div class="detail-heading">响应头（已脱敏）</div>
          <pre class="code-block">{{ prettyHeaders(detail.responseHeaders) }}</pre>
        </div>
        <div class="detail-section">
          <div class="detail-heading">
            响应体
            <span v-if="detail.responseSkipped" class="warn">二进制或超大，已跳过</span>
            <span v-else-if="detail.responseTruncated" class="warn">超过上限，已截断</span>
          </div>
          <pre class="code-block">{{ detail.responseBody || '（空）' }}</pre>
        </div>
        <el-button type="primary" @click="generate(detail)">生成停用规则</el-button>
      </template>
    </el-drawer>
  </div>
</template>

<style scoped>
.switch-label {
  margin-left: 4px;
  font-size: 12px;
  color: var(--pt-muted);
}

.recording-tip {
  padding: 10px 12px;
  margin-bottom: 10px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-surface-2);
  font-size: 12px;
  line-height: 1.7;
  color: var(--pt-muted);
}

.recording-tip code {
  padding: 1px 4px;
  border-radius: 4px;
  background: var(--pt-bg);
  color: var(--pt-text);
}

.recording-tip .prod {
  margin-left: 8px;
  color: var(--pt-danger);
}

.recording-meta {
  display: flex;
  gap: 14px;
  align-items: center;
  margin-bottom: 8px;
  font-size: 12px;
  color: var(--pt-muted);
}

.recording-meta .live {
  color: var(--pt-success);
}

.recording-meta .paused {
  color: var(--pt-warning);
}

.recording-table {
  --el-table-border-color: var(--pt-line);
}

.request-cell {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.request-cell .path {
  font-family: var(--pt-font-mono);
  font-size: 12px;
  color: var(--pt-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.request-cell .query {
  font-family: var(--pt-font-mono);
  font-size: 11px;
  color: var(--pt-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 140px;
}

.sub {
  margin-top: 3px;
  font-size: 11px;
  color: var(--pt-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.detail-title {
  font-family: var(--pt-font-mono);
  font-size: 14px;
  font-weight: 600;
  color: var(--pt-text);
}

.detail-sub {
  margin: 4px 0 14px;
  font-size: 12px;
  color: var(--pt-muted);
}

.detail-desc {
  margin-bottom: 14px;
}

.detail-section {
  margin-bottom: 14px;
}

.detail-heading {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 6px;
  font-size: 12px;
  font-weight: 600;
  color: var(--pt-text);
}

.detail-heading .warn {
  font-weight: 400;
  color: var(--pt-warning);
}

.code-block {
  max-height: 220px;
  margin: 0;
  padding: 10px;
  overflow: auto;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-sm);
  background: var(--pt-bg);
  font-family: var(--pt-font-mono);
  font-size: 11.5px;
  line-height: 1.55;
  white-space: pre-wrap;
  word-break: break-all;
}
</style>
