<script setup>
import { computed, ref } from 'vue'
import { ElMessage } from '../element'
import { previewOpenApiCoverage, syncOpenApiContract } from '../api/httpRules'
import { confirmAction } from '../utils/confirm'
import { formatDateTime } from '../utils/time'

const props = defineProps({
  visible: { type: Boolean, default: false },
  projectId: { type: [Number, String], default: null },
  environment: { type: Object, default: null }
})
const emit = defineEmits(['update:visible'])

const file = ref(null)
const loading = ref(false)
const report = ref(null)
const fileName = ref('')
const syncing = ref(false)
const syncResult = ref(null)
const syncOptions = ref({ createMissing: true, updateChanged: false, disableExtra: false })

const production = computed(() => props.environment?.production === true)

const statusMeta = {
  covered: { label: '已覆盖', type: 'success' },
  missing: { label: '缺失', type: 'danger' },
  disabled: { label: '仅禁用', type: 'warning' },
  expired: { label: '仅过期', type: 'danger' },
  unsupported: { label: '不支持', type: 'info' }
}

const summaryItems = [
  { key: 'operations', label: '文档操作' },
  { key: 'covered', label: '已覆盖', tone: 'ok' },
  { key: 'missing', label: '缺失', tone: 'danger' },
  { key: 'disabled', label: '仅禁用', tone: 'warning' },
  { key: 'expired', label: '仅过期', tone: 'danger' },
  { key: 'extraRules', label: '文档外规则' }
]

function onFileChange(event) {
  const chosen = event.target.files?.[0] || null
  file.value = chosen
  fileName.value = chosen?.name || ''
  report.value = null
  syncResult.value = null
}

async function analyze() {
  if (!file.value) {
    ElMessage.warning('请先选择 OpenAPI/Swagger 文件')
    return
  }
  if (!props.projectId || !props.environment?.id) {
    ElMessage.warning('请先选择项目与环境')
    return
  }
  loading.value = true
  try {
    const { data } = await previewOpenApiCoverage(
      props.projectId, file.value, props.environment.id)
    report.value = data
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '覆盖率分析失败')
  } finally {
    loading.value = false
  }
}

// 覆盖与停用是有破坏性的动作，勾选了任意一个都要二次确认；纯补缺失直接执行。
const hasWriteIntent = computed(() =>
  syncOptions.value.updateChanged || syncOptions.value.disableExtra)

async function runSync() {
  if (!file.value || !props.projectId || !props.environment?.id) {
    ElMessage.warning('请先选择文件与环境')
    return
  }
  if (!syncOptions.value.createMissing && !syncOptions.value.updateChanged
      && !syncOptions.value.disableExtra) {
    ElMessage.warning('至少勾选一个同步动作')
    return
  }
  if (production.value) {
    ElMessage.warning('生产环境禁止写入，无法执行契约同步')
    return
  }
  // 覆盖与停用是有破坏性的动作，勾选了任意一个都要二次确认；纯补缺失直接执行。
  if (hasWriteIntent.value) {
    const confirmed = await confirmAction(
      '本次同步将按勾选项改写规则：'
      + (syncOptions.value.updateChanged ? '「覆盖响应漂移」会用文档示例更新同身份的既有规则；' : '')
      + (syncOptions.value.disableExtra ? '「停用文档外规则」会禁用不在文档里的既有规则（不删除）。' : '')
      + '所有改动都会留版本历史，可逐条回滚。',
      '确认契约同步',
      { type: 'warning', confirmButtonText: '确认同步', cancelButtonText: '取消' }
    )
    if (!confirmed) return
  }
  syncing.value = true
  try {
    const { data } = await syncOpenApiContract(
      props.projectId, file.value, props.environment.id, { ...syncOptions.value })
    syncResult.value = data
    const s = data.summary || {}
    ElMessage.success(
      `同步完成：新建 ${s.created || 0}、覆盖 ${s.updated || 0}、停用 ${s.disabled || 0}`)
    // 写完立刻重跑只读分析，覆盖率与「待人工复核」按落库后的现状重算。
    await analyze()
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '契约同步失败')
  } finally {
    syncing.value = false
  }
}

function close() {
  emit('update:visible', false)
}
</script>

<template>
  <el-dialog
    :model-value="visible"
    title="OpenAPI 覆盖率"
    width="960px"
    append-to-body
    @update:model-value="emit('update:visible', $event)"
  >
    <p class="coverage-lead">
      上传文档并与当前环境 <b>{{ environment?.name || '-' }}</b>
      <code class="mono">{{ environment?.code || '-' }}</code> 的规则比对。分析本身只读，勾选同步动作后可一键写回规则。
    </p>

    <div class="coverage-upload">
      <input
        :key="fileName"
        class="file-input"
        type="file"
        accept=".json,.yaml,.yml,application/json,application/yaml"
        @change="onFileChange"
      />
      <span class="muted file-name">{{ fileName || '选择 OpenAPI 3.x / Swagger 2 文档，最大 20MB' }}</span>
      <el-button type="primary" :loading="loading" @click="analyze">开始分析</el-button>
    </div>

    <template v-if="report">
      <div class="coverage-overview">
        <el-progress
          type="dashboard"
          :percentage="Math.min(100, report.summary?.coveragePercent || 0)"
          :width="118"
        />
        <div class="summary-grid">
          <div
            v-for="item in summaryItems"
            :key="item.key"
            class="summary-card"
            :class="item.tone ? `is-${item.tone}` : ''"
          >
            <span class="summary-value">{{ report.summary?.[item.key] ?? 0 }}</span>
            <span class="summary-label">{{ item.label }}</span>
          </div>
        </div>
      </div>

      <el-alert
        v-if="report.warnings?.length"
        type="info"
        :closable="false"
        class="coverage-warnings"
      >
        <template #title>
          <span v-for="(warning, index) in report.warnings" :key="index" class="warning-line">
            {{ warning }}
          </span>
        </template>
      </el-alert>

      <el-table :data="report.rows || []" border size="small" max-height="360">
        <el-table-column label="状态" width="88">
          <template #default="{ row }">
            <el-tag :type="statusMeta[row.status]?.type || 'info'" size="small" disable-transitions>
              {{ statusMeta[row.status]?.label || row.status }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" min-width="240">
          <template #default="{ row }">
            <div class="op-cell">
              <span class="mono">{{ row.method }} {{ row.path }}</span>
              <small>{{ row.name }}</small>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="命中规则" min-width="200">
          <template #default="{ row }">
            <span v-if="!row.matchedRules?.length" class="muted">无</span>
            <span v-else class="rule-ids">
              #{{ row.matchedRules.map((item) => item.ruleId).join('、#') }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="说明" min-width="230" prop="reason" />
      </el-table>

      <div v-if="report.extraRules?.length" class="extra-block">
        <b>文档外规则 {{ report.extraRules.length }} 条</b>
        <ul>
          <li v-for="rule in report.extraRules" :key="rule.ruleId">
            <span class="mono">#{{ rule.ruleId }} {{ rule.method }} {{ rule.path }}</span>
            <small class="muted">{{ rule.ruleName }}</small>
          </li>
        </ul>
      </div>

      <div class="sync-block">
        <div class="sync-head">
          <b>一键同步契约差异</b>
          <span class="muted">
            缺失 {{ report.summary?.missing || 0 }} 条 · 文档外规则 {{ report.summary?.extraRules || 0 }} 条
          </span>
        </div>
        <p v-if="production" class="sync-warn">
          当前是生产环境，平台禁止向生产写入 mock 规则，同步不可用。
        </p>
        <template v-else>
          <div class="sync-options">
            <el-checkbox v-model="syncOptions.createMissing">补缺失规则（用文档示例生成响应）</el-checkbox>
            <el-checkbox v-model="syncOptions.updateChanged">覆盖响应漂移（仅同身份且属于自己的规则）</el-checkbox>
            <el-checkbox v-model="syncOptions.disableExtra">停用文档外规则（只停用，不删除）</el-checkbox>
          </div>
          <div v-if="syncResult" class="sync-result">
            <el-alert
              :type="((syncResult.summary?.updated || 0) + (syncResult.summary?.disabled || 0)) > 0
                ? 'warning' : 'success'"
              :closable="false"
            >
              <template #title>
                上次同步：新建 {{ syncResult.summary?.created || 0 }} · 覆盖
                {{ syncResult.summary?.updated || 0 }} · 停用 {{ syncResult.summary?.disabled || 0 }}
                · 待人工复核 {{ syncResult.summary?.pendingReview || 0 }}
              </template>
            </el-alert>
            <ul v-if="syncResult.pendingReview?.length" class="sync-review-list">
              <li v-for="item in syncResult.pendingReview.slice(0, 8)" :key="item.key">
                <span class="mono">{{ item.key }}</span>
                <small class="muted">{{ item.reason }}</small>
              </li>
            </ul>
          </div>
          <div class="sync-actions">
            <el-button type="primary" :loading="syncing" :disabled="!report" @click="runSync">
              执行同步
            </el-button>
            <span class="muted sync-hint">
              他人规则与仅禁用/仅过期的匹配不会被自动改写，会列入「待人工复核」；改动均留版本历史可回滚。
            </span>
          </div>
        </template>
      </div>

      <p class="coverage-foot">
        生成于 {{ formatDateTime(report.generatedAt) }} · 文档版本 {{ report.specVersion }}
        <span v-if="report.basePath">· basePath {{ report.basePath }}</span>
      </p>
    </template>

    <template #footer>
      <el-button @click="close">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.coverage-lead {
  margin: 0 0 var(--pt-space-3);
  color: var(--pt-muted);
  font-size: var(--pt-font-sm);
  line-height: var(--pt-lh-sm);
}

.coverage-upload {
  display: flex;
  align-items: center;
  gap: var(--pt-space-3);
  flex-wrap: wrap;
  padding: var(--pt-space-3);
  border: 1px dashed var(--pt-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel-2);
}

.coverage-upload .file-input {
  max-width: 300px;
  font-size: var(--pt-font-xs);
}

.file-name {
  flex: 1;
  min-width: 180px;
  font-size: var(--pt-font-xs);
}

.coverage-overview {
  display: flex;
  align-items: center;
  gap: var(--pt-space-4);
  margin: var(--pt-space-4) 0 var(--pt-space-3);
}

.summary-grid {
  display: grid;
  flex: 1;
  grid-template-columns: repeat(auto-fit, minmax(92px, 1fr));
  gap: var(--pt-space-2);
}

.summary-card {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: var(--pt-space-2) var(--pt-space-3);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel);
}

.summary-value {
  font-size: 20px;
  font-weight: 650;
  line-height: 1.1;
}

.summary-label {
  color: var(--pt-muted);
  font-size: var(--pt-font-xs);
}

.summary-card.is-ok .summary-value {
  color: var(--pt-ok-text);
}

.summary-card.is-danger .summary-value {
  color: var(--pt-danger);
}

.summary-card.is-warning .summary-value {
  color: var(--pt-warn-text);
}

.coverage-warnings {
  margin-bottom: var(--pt-space-3);
}

.warning-line {
  display: block;
  line-height: 1.6;
}

.op-cell {
  display: flex;
  flex-direction: column;
  gap: 1px;
}

.op-cell small {
  color: var(--pt-faint);
  font-size: 10.5px;
}

.rule-ids {
  font-family: var(--pt-mono);
  font-size: var(--pt-font-xs);
}

.extra-block {
  margin-top: var(--pt-space-3);
  padding: var(--pt-space-3);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel-2);
}

.extra-block ul {
  margin: var(--pt-space-2) 0 0;
  padding-left: 18px;
}

.extra-block li {
  margin-bottom: 3px;
  font-size: var(--pt-font-xs);
}

.extra-block li small {
  margin-left: 8px;
}

.sync-block {
  margin-top: var(--pt-space-3);
  padding: var(--pt-space-3);
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel);
}

.sync-head {
  display: flex;
  align-items: baseline;
  gap: var(--pt-space-2);
  flex-wrap: wrap;
  font-size: var(--pt-font-sm);
}

.sync-warn {
  margin: var(--pt-space-2) 0 0;
  color: var(--pt-warn-text);
  font-size: var(--pt-font-xs);
}

.sync-options {
  display: flex;
  flex-direction: column;
  gap: 2px;
  margin-top: var(--pt-space-2);
}

.sync-options :deep(.el-checkbox) {
  height: auto;
  margin-right: 0;
}

.sync-options :deep(.el-checkbox__label) {
  font-size: var(--pt-font-xs);
}

.sync-result {
  margin-top: var(--pt-space-2);
}

.sync-review-list {
  margin: var(--pt-space-2) 0 0;
  padding-left: 18px;
}

.sync-review-list li {
  margin-bottom: 3px;
  font-size: var(--pt-font-xs);
}

.sync-review-list li small {
  margin-left: 8px;
}

.sync-actions {
  display: flex;
  align-items: center;
  gap: var(--pt-space-3);
  flex-wrap: wrap;
  margin-top: var(--pt-space-3);
}

.sync-hint {
  font-size: var(--pt-font-xs);
  line-height: 1.5;
}

.coverage-foot {
  margin: var(--pt-space-3) 0 0;
  color: var(--pt-faint);
  font-size: var(--pt-font-xs);
}

@media (max-width: 760px) {
  .coverage-overview {
    flex-direction: column;
    align-items: stretch;
  }
}
</style>
