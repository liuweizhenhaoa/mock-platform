<script setup>
import { ref } from 'vue'
import { ElMessage } from '../element'
import { previewOpenApiCoverage } from '../api/httpRules'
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
      <code class="mono">{{ environment?.code || '-' }}</code> 的规则比对。只读分析，不会创建或修改规则。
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
  color: var(--pt-success, #2f855a);
}

.summary-card.is-danger .summary-value {
  color: var(--pt-danger);
}

.summary-card.is-warning .summary-value {
  color: var(--pt-warning, #b7791f);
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
