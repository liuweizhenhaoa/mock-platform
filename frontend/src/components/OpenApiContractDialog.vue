<script setup>
import { computed, ref } from 'vue'
import { ElMessage } from '../element'
import { validateOpenApiContract } from '../api/httpRules'
import { formatDateTime } from '../utils/time'

const props = defineProps({
  visible: { type: Boolean, default: false },
  projectId: { type: [Number, String], default: null },
  environment: { type: Object, default: null }
})
const emit = defineEmits(['update:visible', 'open-rule'])

const file = ref(null)
const loading = ref(false)
const report = ref(null)
const fileName = ref('')

const summaryItems = [
  { key: 'checked', label: '已校验' },
  { key: 'valid', label: '通过', tone: 'ok' },
  { key: 'invalid', label: '有问题', tone: 'danger' },
  { key: 'skipped', label: '跳过', tone: 'warning' },
  { key: 'issues', label: '问题字段', tone: 'danger' }
]

const skippedRows = computed(() =>
  (report.value?.rows || []).filter((row) => row.status === 'skipped'))
const passPercent = computed(() => {
  const checked = report.value?.summary?.checked || 0
  const valid = report.value?.summary?.valid || 0
  return checked ? Math.round((valid * 1000) / checked) / 10 : 0
})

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
    const { data } = await validateOpenApiContract(
      props.projectId, file.value, props.environment.id)
    report.value = data
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '响应契约校验失败')
  } finally {
    loading.value = false
  }
}

function close() {
  emit('update:visible', false)
}

function openRule(ruleId) {
  emit('open-rule', ruleId)
}
</script>

<template>
  <el-dialog
    :model-value="visible"
    title="OpenAPI 响应契约"
    width="1080px"
    append-to-body
    @update:model-value="emit('update:visible', $event)"
  >
    <p class="contract-lead">
      上传文档，按 schema 校验当前环境 <b>{{ environment?.name || '-' }}</b>
      <code class="mono">{{ environment?.code || '-' }}</code> 中规则的实际响应体。只读分析，不会修改规则。
      支持 type / required / enum / nullable / items / 嵌套对象与 date、date-time、uuid 格式。
    </p>

    <div class="contract-upload">
      <input
        :key="fileName"
        class="file-input"
        type="file"
        accept=".json,.yaml,.yml,application/json,application/yaml"
        @change="onFileChange"
      />
      <span class="muted file-name">{{ fileName || '选择 OpenAPI 3.x / Swagger 2 文档，最大 20MB' }}</span>
      <el-button type="primary" :loading="loading" @click="analyze">开始校验</el-button>
    </div>

    <template v-if="report">
      <div class="contract-overview">
        <el-progress
          type="dashboard"
          :percentage="passPercent"
          :width="118"
          :status="passPercent === 100 ? 'success' : undefined"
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
        class="contract-warnings"
      >
        <template #title>
          <span v-for="(warning, index) in report.warnings" :key="index" class="warning-line">
            {{ warning }}
          </span>
        </template>
      </el-alert>

      <el-alert
        v-if="report.summary?.invalid === 0 && report.summary?.checked > 0"
        type="success"
        :closable="false"
        class="contract-warnings"
        title="已校验的规则全部符合文档 schema。"
      />

      <el-table
        v-if="report.issues?.length"
        :data="report.issues"
        border
        size="small"
        max-height="380"
      >
        <el-table-column label="规则" min-width="180">
          <template #default="{ row }">
            <button class="rule-link" type="button" @click="openRule(row.ruleId)">
              #{{ row.ruleId }} {{ row.ruleName }}
            </button>
            <div class="rule-path mono">{{ row.method }} {{ row.path }}</div>
          </template>
        </el-table-column>
        <el-table-column label="文档操作" min-width="150">
          <template #default="{ row }">
            <span class="mono">{{ row.operation }}</span>
          </template>
        </el-table-column>
        <el-table-column label="字段路径" min-width="150">
          <template #default="{ row }">
            <code class="field-path">{{ row.field }}</code>
          </template>
        </el-table-column>
        <el-table-column label="错误" min-width="300">
          <template #default="{ row }">
            <div class="issue-message">{{ row.message }}</div>
            <el-tag size="small" type="info" disable-transitions>{{ row.keyword }}</el-tag>
          </template>
        </el-table-column>
      </el-table>

      <div v-if="skippedRows.length" class="skip-block">
        <b>跳过的规则 {{ skippedRows.length }} 条</b>
        <ul>
          <li v-for="row in skippedRows" :key="row.ruleId">
            <button class="rule-link" type="button" @click="openRule(row.ruleId)">
              #{{ row.ruleId }} {{ row.ruleName }}
            </button>
            <span class="mono skip-op">{{ row.operation }}</span>
            <small class="muted">{{ row.message }}</small>
          </li>
        </ul>
      </div>

      <p class="contract-foot">
        生成于 {{ formatDateTime(report.generatedAt) }} · 文档版本 {{ report.specVersion }}
        <span v-if="report.basePath">· basePath {{ report.basePath }}</span>
        · 规则 {{ report.summary?.rules ?? 0 }} 条 / 文档操作 {{ report.summary?.operations ?? 0 }} 个
      </p>
    </template>

    <template #footer>
      <el-button @click="close">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.contract-lead {
  margin: 0 0 var(--pt-space-3);
  color: var(--pt-muted);
  font-size: var(--pt-font-sm);
  line-height: var(--pt-lh-sm);
}

.contract-upload {
  display: flex;
  align-items: center;
  gap: var(--pt-space-3);
  flex-wrap: wrap;
  padding: var(--pt-space-3);
  border: 1px dashed var(--pt-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel-2);
}

.contract-upload .file-input {
  max-width: 300px;
  font-size: var(--pt-font-xs);
}

.file-name {
  flex: 1;
  min-width: 180px;
  font-size: var(--pt-font-xs);
}

.contract-overview {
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

.contract-warnings {
  margin-bottom: var(--pt-space-3);
}

.warning-line {
  display: block;
  line-height: 1.6;
}

.rule-link {
  padding: 0;
  border: 0;
  background: none;
  color: var(--pt-primary, #3b6cf6);
  font: inherit;
  text-align: left;
  cursor: pointer;
}

.rule-link:hover {
  text-decoration: underline;
}

.rule-path {
  color: var(--pt-faint);
  font-size: 10.5px;
}

.field-path {
  color: var(--pt-text);
  font-family: var(--pt-mono);
  font-size: var(--pt-font-xs);
  word-break: break-all;
}

.issue-message {
  margin-bottom: 3px;
  line-height: 1.5;
}

.skip-block {
  margin-top: var(--pt-space-3);
  padding: var(--pt-space-3);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel-2);
}

.skip-block ul {
  margin: var(--pt-space-2) 0 0;
  padding-left: 18px;
}

.skip-block li {
  margin-bottom: 4px;
  font-size: var(--pt-font-xs);
}

.skip-op {
  margin-left: 8px;
}

.skip-block li small {
  margin-left: 8px;
}

.contract-foot {
  margin: var(--pt-space-3) 0 0;
  color: var(--pt-faint);
  font-size: var(--pt-font-xs);
}

@media (max-width: 760px) {
  .contract-overview {
    flex-direction: column;
    align-items: stretch;
  }
}
</style>
