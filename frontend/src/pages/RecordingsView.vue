<script setup>
import { computed, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from '../element'
import { useProjectStore } from '../store/project'
import { useListSelection } from '../composables/useListSelection'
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
import PtBadge from '../components/ui/PtBadge.vue'
import PtIcon from '../components/ui/PtIcon.vue'
import RecordingsToRulesDialog from '../components/RecordingsToRulesDialog.vue'
import HarImportDialog from '../components/HarImportDialog.vue'
import RecordingMethodRuleDialog from '../components/RecordingMethodRuleDialog.vue'
import { MAX_BATCH_CONVERSION } from '../utils/recordingsToRules'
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

const selection = useListSelection({
  items,
  getId: (item) => item.id,
  param: 'id',
  fallback: false
})
const selected = computed(() => selection.selected.value)

// 批量转规则（R24）：勾选模式 + 对话框（选择 → 预检 → 生成）
const batchMode = ref(false)
const batchIds = ref(new Set())
const batchCount = computed(() => batchIds.value.size)
const batchChecked = computed(() => [...batchIds.value].map(Number))
const toRulesVisible = ref(false)
// HAR 流量文件导入（R27）：任意环境（生产除外）可打开，不依赖当前录制列表
const harVisible = ref(false)
// 录制转方法规则（R40）：单条录制 → JVM 方法级规则草稿
const methodRuleVisible = ref(false)

function openMethodRuleDialog() {
  if (isProduction.value) return
  if (!selected.value) return
  methodRuleVisible.value = true
}

function onMethodRuleCreated({ ruleId }) {
  methodRuleVisible.value = false
  if (project.value && environment.value && ruleId) {
    router.push({
      path: `/p/${project.value.code}/e/${environment.value.code}/method-rules`,
      query: { editRuleId: String(ruleId) }
    })
  }
}

function toggleBatchMode() {
  batchMode.value = !batchMode.value
  if (!batchMode.value) batchIds.value = new Set()
}

function toggleBatchId(row) {
  const key = String(row?.id ?? '')
  if (!key) return
  const next = new Set(batchIds.value)
  if (next.has(key)) {
    next.delete(key)
  } else if (next.size >= MAX_BATCH_CONVERSION) {
    ElMessage.warning(`一次最多转换 ${MAX_BATCH_CONVERSION} 条录制`)
    return
  } else {
    next.add(key)
  }
  batchIds.value = next
}

function isBatchChecked(row) {
  return batchIds.value.has(String(row?.id))
}

function checkAllVisible() {
  const next = new Set(batchIds.value)
  for (const row of items.value.slice(0, MAX_BATCH_CONVERSION)) next.add(String(row.id))
  batchIds.value = next
}

function clearBatchIds() {
  batchIds.value = new Set()
}

function openToRulesDialog(mode = 'auto') {
  if (isProduction.value) return
  if (!items.value.length) {
    ElMessage.warning('当前环境还没有录制')
    return
  }
  if (mode === 'selector') clearBatchIds()
  if (!batchMode.value) batchMode.value = true
  toRulesVisible.value = true
}

function onRulesGenerated({ ruleIds }) {
  batchMode.value = false
  batchIds.value = new Set()
  load()
  if (project.value && environment.value && ruleIds.length) {
    router.push({
      path: `/p/${project.value.code}/e/${environment.value.code}/http-rules`,
      query: { editRuleId: String(ruleIds[0]) }
    })
  }
}

function onHarImported({ ruleIds }) {
  load()
  if (project.value && environment.value && ruleIds.length) {
    router.push({
      path: `/p/${project.value.code}/e/${environment.value.code}/http-rules`,
      query: { editRuleId: String(ruleIds[0]) }
    })
  }
}

const duplicateCounts = computed(() => {
  const counts = new Map()
  for (const item of items.value) {
    const key = `${String(item.method || '').toUpperCase()} ${item.path || ''}`
    counts.set(key, (counts.get(key) || 0) + 1)
  }
  return counts
})

function duplicateCount(row) {
  return duplicateCounts.value.get(`${String(row?.method || '').toUpperCase()} ${row?.path || ''}`) || 0
}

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
  async ([id, envId], old) => {
    const changed = Boolean(old) && (old[0] !== id || old[1] !== envId)
    items.value = []
    if (changed) {
      selection.clear({ history: 'replace' })
      batchMode.value = false
      batchIds.value = new Set()
    }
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

function closeDetail() {
  selection.clear()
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
  const wasSelected = String(selection.selectedId.value) === String(row.id)
  try {
    await deleteRecording(row.id)
    if (wasSelected) selection.clear({ history: 'replace' })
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
    selection.clear({ history: 'replace' })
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
        <el-button
          :type="batchMode ? 'primary' : 'default'"
          :disabled="!items.length || isProduction"
          :title="isProduction ? '生产环境不允许批量转规则' : '勾选多条录制，一键生成停用规则草稿'"
          class="batch-rules-btn"
          @click="batchMode ? openToRulesDialog() : toggleBatchMode()"
        >{{ batchMode ? '转换向导…' : '批量转规则' }}</el-button>
        <el-button
          :disabled="isProduction"
          :title="isProduction ? '生产环境不允许导入 HAR 生成规则' : '导入浏览器 DevTools 导出的 HAR 文件，预检后生成停用规则草稿'"
          class="har-import-btn"
          @click="harVisible = true"
        >导入 HAR</el-button>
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

    <div v-if="batchMode" class="recording-batch-bar">
      <span class="recording-batch-count">已勾选 {{ batchCount }} / {{ MAX_BATCH_CONVERSION }}</span>
      <el-button size="small" plain :disabled="!items.length" @click="checkAllVisible">全选当前列表</el-button>
      <el-button size="small" plain :disabled="!batchCount" @click="clearBatchIds">清除勾选</el-button>
      <el-button size="small" plain @click="openToRulesDialog('selector')">按条件批量选…</el-button>
      <el-button size="small" type="primary" :disabled="!batchCount" @click="openToRulesDialog()">
        转换选中 {{ batchCount }} 条…
      </el-button>
      <el-button size="small" text @click="toggleBatchMode">退出批量</el-button>
    </div>

    <div
      class="md-layout recording-layout"
      :class="{ 'has-selection': Boolean(selected) }"
      @keydown="selection.onKeydown"
    >
      <aside class="md-list-panel">
        <div class="md-list-head">
          <div class="md-list-title">
            <span>录制记录</span>
            <small>{{ items.length }} 条</small>
          </div>
        </div>
        <div class="md-list-scroll" v-loading="loading">
          <ErrorState
            v-if="loadError"
            title="录制列表加载失败"
            :message="loadError"
            @retry="load"
          />
          <EmptyState
            v-else-if="!items.length && !loading"
            plain
            title="还没有录制"
            description="确认探针已设置 recordEnabled=true，并在右上角开启录制；探针会在下一次心跳后开始上传。"
          >
            <template #actions>
              <el-button size="small" @click="load">刷新</el-button>
            </template>
          </EmptyState>
          <template v-else>
            <div
              v-for="row in items"
              :key="row.id"
              class="md-item recording-item"
              :class="{ 'is-active': !batchMode && String(selected?.id) === String(row.id) }"
              role="button"
              tabindex="0"
              :aria-pressed="batchMode ? String(isBatchChecked(row)) : undefined"
              @click="batchMode ? toggleBatchId(row) : selection.select(row)"
              @keydown.enter.prevent="batchMode ? toggleBatchId(row) : selection.select(row)"
            >
              <el-checkbox
                v-if="batchMode"
                class="recording-check"
                :model-value="isBatchChecked(row)"
                @click.stop
                @keydown.stop
                @change="toggleBatchId(row)"
              />
              <span class="md-item-main">
                <span class="md-item-title">
                  <el-tag :type="methodType(row.method)" size="small" effect="plain">{{ row.method }}</el-tag>
                  <span class="mono recording-path" :title="row.path">{{ row.path }}</span>
                  <span v-if="row.query" class="mono recording-query" :title="row.query">?{{ row.query }}</span>
                </span>
                <span class="md-item-meta">
                  <span>{{ formatDateTime(row.recordedAt) }}</span>
                  <span>·</span>
                  <span>{{ row.targetHost || '未知目标服务' }}</span>
                  <span>·</span>
                  <span>{{ row.durationMs }} ms</span>
                </span>
              </span>
              <span class="md-item-flags recording-flags">
                <PtBadge v-if="duplicateCount(row) > 1" tone="warn">重复 {{ duplicateCount(row) }}</PtBadge>
                <el-tag :type="statusType(row.responseStatus)" size="small" effect="plain">
                  {{ row.responseStatus || '无状态' }}
                </el-tag>
              </span>
            </div>
          </template>
        </div>
        <div class="md-list-foot">
          <div class="md-kbd-hint">
            <kbd>↑</kbd><kbd>↓</kbd> 切换记录
            <span class="muted">·</span>
            <kbd>Esc</kbd> 取消选中
          </div>
        </div>
      </aside>

      <button type="button" class="md-scrim" aria-label="关闭详情" @click="closeDetail" />

      <section v-if="selected" class="md-detail-panel recording-detail">
        <button type="button" class="md-detail-close" aria-label="关闭详情" @click="closeDetail">
          <PtIcon name="x" :size="16" />
        </button>
        <div class="md-detail-head">
          <div class="md-detail-title">
            <div class="md-tag-row">
              <el-tag :type="methodType(selected.method)" size="small" effect="plain">{{ selected.method }}</el-tag>
              <el-tag :type="statusType(selected.responseStatus)" size="small" effect="plain">
                {{ selected.responseStatus || '无状态' }}
              </el-tag>
              <PtBadge v-if="duplicateCount(selected) > 1" tone="warn">
                重复 {{ duplicateCount(selected) }}
              </PtBadge>
            </div>
            <h2 class="mono recording-detail-title">{{ selected.method }} {{ selected.path }}</h2>
            <p>
              {{ selected.targetHost || '未知目标服务' }} · {{ formatDateTime(selected.recordedAt) }}
              · {{ selected.durationMs }} ms
            </p>
          </div>
          <div class="md-detail-actions">
            <el-button
              size="small"
              type="primary"
              :loading="generatingId === selected.id"
              @click="generate(selected)"
            >生成停用规则</el-button>
            <el-button
              size="small"
              :disabled="isProduction || selected.responseSkipped || !selected.responseBody"
              :title="isProduction
                ? '生产环境不允许录制转方法规则'
                : '把这条录制的响应体变成 JVM 方法级规则草稿（类名/方法名由你指定）'"
              data-testid="open-method-rule"
              @click="openMethodRuleDialog"
            >转方法规则</el-button>
            <el-button size="small" type="danger" plain @click="removeItem(selected)">删除</el-button>
          </div>
        </div>

        <div class="md-detail-body">
          <section class="md-section">
            <div class="md-section-title">概览</div>
            <dl class="md-fields">
              <div class="md-field">
                <dt>状态码</dt>
                <dd>{{ selected.responseStatus || '无' }}</dd>
              </div>
              <div class="md-field">
                <dt>耗时</dt>
                <dd>{{ selected.durationMs }} ms</dd>
              </div>
              <div class="md-field">
                <dt>Content-Type</dt>
                <dd>{{ selected.contentType || '-' }}</dd>
              </div>
              <div class="md-field">
                <dt>查询参数</dt>
                <dd class="mono">{{ selected.query || '-' }}</dd>
              </div>
            </dl>
          </section>

          <section class="md-section">
            <div class="md-section-title">
              请求头
              <small>已脱敏</small>
            </div>
            <pre class="code-block">{{ prettyHeaders(selected.requestHeaders) }}</pre>
          </section>
          <section class="md-section">
            <div class="md-section-title">
              请求体
              <small v-if="selected.requestSkipped" class="warn">二进制或不可读，已跳过</small>
              <small v-else-if="selected.requestTruncated" class="warn">超过上限，已截断</small>
              <small v-else>{{ bodyLabel(selected.requestBody, selected.requestTruncated, selected.requestSkipped) }}</small>
            </div>
            <pre class="code-block">{{ selected.requestBody || '（空）' }}</pre>
          </section>
          <section class="md-section">
            <div class="md-section-title">
              响应头
              <small>已脱敏</small>
            </div>
            <pre class="code-block">{{ prettyHeaders(selected.responseHeaders) }}</pre>
          </section>
          <section class="md-section">
            <div class="md-section-title">
              响应体
              <small v-if="selected.responseSkipped" class="warn">二进制或超大，已跳过</small>
              <small v-else-if="selected.responseTruncated" class="warn">超过上限，已截断</small>
              <small v-else>{{ bodyLabel(selected.responseBody, selected.responseTruncated, selected.responseSkipped) }}</small>
            </div>
            <pre class="code-block">{{ selected.responseBody || '（空）' }}</pre>
          </section>
        </div>
      </section>

      <section v-else class="md-detail-panel">
        <div class="md-empty">
          <div class="md-empty-icon"><PtIcon name="file" :size="20" /></div>
          <h3>{{ items.length ? '选择一条录制' : '还没有可查看的录制' }}</h3>
          <p v-if="items.length">点左侧任意记录即可在右侧查看请求头、请求体、响应头与响应体，并生成停用规则。</p>
          <p v-else>开启录制并确认探针已设置 recordEnabled=true 后，探针上传的请求会出现在左侧列表。</p>
          <div class="md-empty-actions">
            <el-button size="small" @click="load">刷新</el-button>
          </div>
          <div class="md-kbd-hint"><kbd>↑</kbd><kbd>↓</kbd> 切换记录 · <kbd>Esc</kbd> 取消选中</div>
        </div>
      </section>
    </div>

    <RecordingsToRulesDialog
      v-model="toRulesVisible"
      :project-id="store.currentId"
      :environment="environment"
      :checked-ids="batchChecked"
      @done="onRulesGenerated"
    />

    <HarImportDialog
      v-model="harVisible"
      :project-id="store.currentId"
      :environment="environment"
      @done="onHarImported"
    />

    <RecordingMethodRuleDialog
      v-model="methodRuleVisible"
      :project-id="store.currentId"
      :recording="selected"
      :environment="environment"
      @done="onMethodRuleCreated"
    />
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

.recording-item {
  align-items: center;
}

.recording-batch-bar {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  align-items: center;
  padding: 8px 12px;
  margin-bottom: 10px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-surface-2);
}

.recording-batch-count {
  font-size: 12px;
  font-weight: 600;
}

.recording-check {
  flex: none;
}

.recording-item .md-item-title > :first-child {
  flex: none;
  overflow: visible;
  text-overflow: clip;
}

.recording-path {
  flex: 1 1 auto;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.recording-query {
  flex: none;
  max-width: 90px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 11px;
  font-weight: 400;
  color: var(--pt-muted);
}

.recording-flags {
  flex-direction: column;
  align-items: flex-end;
}

.recording-detail-title {
  overflow-wrap: anywhere;
}

.code-block {
  max-height: 240px;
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

.warn {
  color: var(--pt-warning);
}
</style>
