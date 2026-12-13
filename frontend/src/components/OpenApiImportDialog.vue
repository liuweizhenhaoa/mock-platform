<script setup>
import { computed, nextTick, reactive, ref, watch } from 'vue'
import { ElMessage } from '../element'
import { executeOpenApiImport, previewOpenApiImport } from '../api/httpRules'
import { EXPIRY_OPTIONS, expiryPayload } from '../utils/expiry'
import PtBadge from './ui/PtBadge.vue'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  projectId: { type: Number, default: null },
  environment: { type: Object, default: null }
})
const emit = defineEmits(['update:modelValue', 'imported', 'edit'])

const visible = computed({
  get: () => props.modelValue,
  set: (value) => emit('update:modelValue', value)
})

const step = ref(0)
const fileInput = ref(null)
const file = ref(null)
const fileName = ref('')
const fileSize = ref(0)
const options = reactive({
  onlyWithExample: false,
  includeMatchConditions: false,
  stripBasePath: false,
  expiry: 'permanent'
})
const preview = ref(null)
const previewError = ref('')
const previewLoading = ref(false)
const previewExpiresAt = ref(null)
const tableRef = ref(null)
const selectedRows = ref([])
const strategy = ref('skip')
const executeLoading = ref(false)
const executeError = ref('')
const errors = ref([])
const result = ref(null)

const STATUS_LABELS = {
  new: '新增',
  conflict: '冲突',
  unchanged: '已存在',
  unsupported: '不支持'
}
const STATUS_TYPES = {
  new: 'success',
  conflict: 'warning',
  unchanged: 'info',
  unsupported: 'danger'
}

const canSubmit = computed(() => selectedRows.value.some((row) => row.status !== 'unsupported'))
const conflictCount = computed(() => preview.value?.counts?.conflict || 0)

watch(
  () => props.modelValue,
  (open) => {
    if (open) reset()
  }
)

function reset() {
  step.value = 0
  file.value = null
  fileName.value = ''
  fileSize.value = 0
  options.onlyWithExample = false
  options.includeMatchConditions = false
  options.stripBasePath = false
  options.expiry = 'permanent'
  preview.value = null
  previewError.value = ''
  previewLoading.value = false
  previewExpiresAt.value = null
  selectedRows.value = []
  strategy.value = 'skip'
  executeLoading.value = false
  executeError.value = ''
  errors.value = []
  result.value = null
}

function onFileChange(event) {
  const picked = event.target.files?.[0] || null
  file.value = picked
  fileName.value = picked?.name || ''
  fileSize.value = picked?.size || 0
  preview.value = null
  previewError.value = ''
  // Allow picking the same file again after switching documents.
  event.target.value = ''
}

function sizeText(bytes) {
  if (!bytes) return ''
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / 1024 / 1024).toFixed(2)} MB`
}

function expiresAtFor(mode) {
  return expiryPayload(mode).expiresAt || null
}

function baseOptions() {
  return {
    environmentId: props.environment?.id,
    onlyWithExample: options.onlyWithExample,
    includeMatchConditions: options.includeMatchConditions,
    stripBasePath: options.stripBasePath
  }
}

async function runPreview() {
  if (!props.projectId || !props.environment?.id) {
    ElMessage.warning('请先选择项目和目标环境')
    return
  }
  if (!file.value) {
    ElMessage.warning('请先选择 OpenAPI/Swagger 或 Postman 集合文件')
    return
  }
  previewLoading.value = true
  previewError.value = ''
  executeError.value = ''
  errors.value = []
  const expiresAt = expiresAtFor(options.expiry)
  try {
    const { data } = await previewOpenApiImport(props.projectId, file.value, {
      ...baseOptions(),
      expiresAt
    })
    preview.value = data
    previewExpiresAt.value = expiresAt
    step.value = 1
    await nextTick()
    selectMatching(() => true)
  } catch (error) {
    preview.value = null
    previewError.value = error.response?.data?.message || '预览失败，请确认文件内容'
  } finally {
    previewLoading.value = false
  }
}

function selectMatching(predicate) {
  const table = tableRef.value
  if (!table || !preview.value) return
  table.clearSelection()
  preview.value.rows.forEach((row) => {
    if (predicate(row)) table.toggleRowSelection(row, true)
  })
}

function selectImportable() {
  selectMatching((row) => row.status !== 'unsupported')
}

function selectConflicts() {
  selectMatching((row) => row.status === 'conflict')
}

function selectUnsupported() {
  selectMatching((row) => row.status === 'unsupported')
}

function clearSelection() {
  tableRef.value?.clearSelection()
}

function onSelectionChange(rows) {
  selectedRows.value = rows
}

function statusLabel(status) {
  return STATUS_LABELS[status] || status
}

function statusType(status) {
  return STATUS_TYPES[status] || 'info'
}

function rowNote(row) {
  const notes = row.notes || []
  return [row.reason, ...notes].filter(Boolean).join('；')
}

function openInEditor(row) {
  if (!row.rule) return
  emit('edit', row)
}

async function runExecute() {
  if (!preview.value || !selectedRows.value.length) {
    ElMessage.warning('请至少勾选一条规则')
    return
  }
  executeLoading.value = true
  executeError.value = ''
  errors.value = []
  try {
    const { data } = await executeOpenApiImport(props.projectId, file.value, {
      ...baseOptions(),
      expiresAt: previewExpiresAt.value,
      specHash: preview.value.specHash,
      conflictStrategy: strategy.value,
      include: selectedRows.value.map((row) => row.key)
    })
    result.value = data
    step.value = 2
    emit('imported', data)
  } catch (error) {
    executeError.value = error.response?.data?.message || '导入失败，本批次未写入任何规则'
    errors.value = error.response?.data?.errors || []
  } finally {
    executeLoading.value = false
  }
}

function backToUpload() {
  step.value = 0
  executeError.value = ''
  errors.value = []
}

function close() {
  visible.value = false
}
</script>

<template>
  <el-dialog
    v-model="visible"
    title="从文档导入"
    width="980px"
    top="6vh"
    append-to-body
    destroy-on-close
  >
    <el-steps :active="step" finish-status="success" simple class="import-steps">
      <el-step title="选择文件" />
      <el-step title="预览确认" />
      <el-step title="导入完成" />
    </el-steps>

    <div v-if="environment" class="scope-line">
      导入到环境
      <b>{{ environment.name }}</b>
      <code class="mono">{{ environment.code }}</code>
      <span v-if="environment.production" class="scope-warn">生产环境禁止导入</span>
    </div>

    <!-- Step 1: upload -->
    <div v-show="step === 0" class="step-body">
      <div class="upload-row">
        <input
          ref="fileInput"
          class="hidden-file"
          type="file"
          accept=".json,.yaml,.yml,application/json,application/yaml,text/yaml"
          @change="onFileChange"
        />
        <el-button @click="fileInput?.click()">选择文件</el-button>
        <span v-if="fileName" class="file-name">
          {{ fileName }} <span class="muted">· {{ sizeText(fileSize) }}</span>
        </span>
        <span v-else class="muted">支持 OpenAPI 3.x / Swagger 2 / Postman Collection v2.1，JSON 或 YAML，最大 20MB；Postman 中同方法同路径的重复请求只导入第一条</span>
      </div>

      <div class="option-list">
        <el-checkbox v-model="options.onlyWithExample">
          只导入带示例的响应（没有示例的接口仍会列出，但标记为不支持）
        </el-checkbox>
        <el-checkbox v-model="options.includeMatchConditions">
          把必填参数作为匹配条件（更严格：请求需带上必填的 query/header/body 字段）
        </el-checkbox>
        <el-checkbox v-model="options.stripBasePath">
          去掉文档里的 basePath 前缀（默认拼在路径前面）
        </el-checkbox>
      </div>

      <div class="expiry-row">
        <span>规则有效期</span>
        <el-select v-model="options.expiry" size="small" style="width: 150px">
          <el-option
            v-for="item in EXPIRY_OPTIONS"
            :key="item.value"
            :label="item.label"
            :value="item.value"
          />
        </el-select>
        <span class="muted">默认永久，选择其他时长会写入到期时间</span>
      </div>

      <el-alert
        v-if="previewError"
        type="error"
        :closable="false"
        :title="previewError"
        show-icon
        class="step-alert"
      />
    </div>

    <!-- Step 2: preview -->
    <div v-show="step === 1" class="step-body">
      <div v-if="preview" class="preview-head">
        <div class="counts">
          <PtBadge type="success">新增 {{ preview.counts.new }}</PtBadge>
          <PtBadge type="warning">冲突 {{ preview.counts.conflict }}</PtBadge>
          <PtBadge type="info">已存在 {{ preview.counts.unchanged }}</PtBadge>
          <PtBadge type="danger">不支持 {{ preview.counts.unsupported }}</PtBadge>
          <span class="muted">
            {{ preview.specVersion }} · 共 {{ preview.totalOperations }} 个操作
            <template v-if="preview.basePath"> · basePath <code class="mono">{{ preview.basePath }}</code></template>
          </span>
        </div>
        <div class="preview-actions">
          <el-button size="small" @click="selectImportable">全选可导入</el-button>
          <el-button size="small" :disabled="!conflictCount" @click="selectConflicts">仅选冲突</el-button>
          <el-button size="small" @click="selectUnsupported">仅选不支持</el-button>
          <el-button size="small" text @click="clearSelection">清空</el-button>
        </div>
      </div>

      <el-alert
        v-if="preview?.warnings?.length"
        type="warning"
        :closable="false"
        title="文档中有部分内容被忽略"
        class="step-alert"
      >
        <div v-for="(warning, index) in preview.warnings" :key="index">{{ warning }}</div>
      </el-alert>

      <el-table
        ref="tableRef"
        :data="preview?.rows || []"
        row-key="key"
        border
        size="small"
        max-height="390"
        class="preview-table"
        @selection-change="onSelectionChange"
      >
        <el-table-column type="selection" width="42" />
        <el-table-column label="方法" width="78">
          <template #default="{ row }"><PtBadge tone="accent">{{ row.method }}</PtBadge></template>
        </el-table-column>
        <el-table-column prop="path" label="路径" min-width="170" show-overflow-tooltip />
        <el-table-column prop="name" label="规则名称" min-width="140" show-overflow-tooltip />
        <el-table-column label="状态" width="86">
          <template #default="{ row }">
            <PtBadge :type="statusType(row.status)">{{ statusLabel(row.status) }}</PtBadge>
          </template>
        </el-table-column>
        <el-table-column label="响应" width="140">
          <template #default="{ row }">
            <template v-if="row.statusCode">
              <span class="mono">{{ row.statusCode }}</span>
              <span class="muted"> · {{ row.contentType }}</span>
            </template>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column prop="sampleSource" label="示例来源" width="110" show-overflow-tooltip />
        <el-table-column label="说明" min-width="190" show-overflow-tooltip>
          <template #default="{ row }">{{ rowNote(row) || '-' }}</template>
        </el-table-column>
        <el-table-column label="操作" width="112" fixed="right">
          <template #default="{ row }">
            <el-button v-if="row.rule" link type="primary" size="small" @click="openInEditor(row)">
              在编辑器中打开
            </el-button>
          </template>
        </el-table-column>
      </el-table>

      <div class="strategy-row">
        <span>遇到冲突时</span>
        <el-radio-group v-model="strategy" :disabled="!conflictCount">
          <el-radio value="skip">跳过（保留已有规则）</el-radio>
          <el-radio value="overwrite">覆盖（用文档内容更新已有规则）</el-radio>
        </el-radio-group>
        <span class="muted">已勾选 {{ selectedRows.length }} 条，可导入 {{ selectedRows.filter((row) => row.status !== 'unsupported').length }} 条</span>
      </div>

      <el-alert
        v-if="executeError"
        type="error"
        :closable="false"
        :title="executeError"
        class="step-alert"
        show-icon
      >
        <div v-for="(item, index) in errors" :key="index" class="error-line">
          {{ item.key || item.path || '-' }}：{{ item.message }}
        </div>
      </el-alert>
    </div>

    <!-- Step 3: result -->
    <div v-show="step === 2" class="step-body">
      <el-alert type="success" :closable="false" title="导入完成" show-icon class="step-alert" />
      <el-descriptions v-if="result" :column="4" border size="small">
        <el-descriptions-item label="新建">{{ result.created }}</el-descriptions-item>
        <el-descriptions-item label="更新">{{ result.updated }}</el-descriptions-item>
        <el-descriptions-item label="跳过">{{ result.skipped }}</el-descriptions-item>
        <el-descriptions-item label="不支持">{{ result.unsupported }}</el-descriptions-item>
      </el-descriptions>
      <div v-if="result?.notes?.length" class="result-notes">
        <div class="muted">提示</div>
        <ul>
          <li v-for="(note, index) in result.notes" :key="index">{{ note }}</li>
        </ul>
      </div>
      <el-alert
        v-if="result?.errors?.length"
        type="error"
        :closable="false"
        title="部分条目未写入"
        class="step-alert"
      >
        <div v-for="(item, index) in result.errors" :key="index" class="error-line">
          {{ item.key || item.path || '-' }}：{{ item.message }}
        </div>
      </el-alert>
    </div>

    <template #footer>
      <el-button @click="close">{{ step === 2 ? '完成' : '取消' }}</el-button>
      <template v-if="step === 0">
        <el-button type="primary" :loading="previewLoading" @click="runPreview">开始预览</el-button>
      </template>
      <template v-else-if="step === 1">
        <el-button @click="backToUpload">上一步</el-button>
        <el-button
          type="primary"
          :loading="executeLoading"
          :disabled="!canSubmit"
          @click="runExecute"
        >
          导入选中 {{ selectedRows.filter((row) => row.status !== 'unsupported').length }} 条
        </el-button>
      </template>
    </template>
  </el-dialog>
</template>

<style scoped>
.import-steps {
  margin-bottom: 16px;
}

.scope-line {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  margin-bottom: 12px;
  color: var(--el-text-color-regular);
}

.scope-warn {
  color: var(--el-color-danger);
}

.step-body {
  min-height: 220px;
}

.hidden-file {
  display: none;
}

.upload-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 14px;
}

.file-name {
  font-size: 13px;
  word-break: break-all;
}

.option-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-bottom: 14px;
}

.expiry-row {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 13px;
}

.muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.step-alert {
  margin-top: 12px;
}

.preview-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}

.counts {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.preview-actions {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
}

.preview-table {
  margin-bottom: 10px;
}

.strategy-row {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  font-size: 13px;
}

.error-line {
  font-size: 12px;
  line-height: 1.6;
}

.result-notes {
  margin-top: 12px;
  font-size: 13px;
}

.result-notes ul {
  margin: 6px 0 0;
  padding-left: 18px;
  color: var(--el-text-color-secondary);
}
</style>
