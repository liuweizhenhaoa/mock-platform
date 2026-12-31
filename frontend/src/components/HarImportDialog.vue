<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from '../element'
import { commitHarImport, previewHarImport } from '../api/recordings'
import {
  MAX_HAR_ENTRIES,
  buildHarPayload,
  harReasonTitle,
  harResultActionLabel,
  harSummary,
  harWriteCount,
  parseHarText
} from '../utils/harImport'
import {
  STRATEGY_OPTIONS,
  actionLabel,
  maskedKindsText,
  summarizeMaskings
} from '../utils/recordingsToRules'
import PtBadge from './ui/PtBadge.vue'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  projectId: { type: Number, default: null },
  environment: { type: Object, default: null }
})
const emit = defineEmits(['update:modelValue', 'done'])

const visible = computed({
  get: () => props.modelValue,
  set: (value) => emit('update:modelValue', value)
})

const step = ref(0)
const form = reactive({ text: '' })
const strategy = ref('skip')
const fileError = ref('')
const preview = ref(null)
const previewError = ref('')
const previewLoading = ref(false)
const commitLoading = ref(false)
const commitError = ref('')
const result = ref(null)
const fileInput = ref(null)

const envId = computed(() => props.environment?.id ?? null)
const envLabel = computed(() =>
  props.environment ? `${props.environment.name || props.environment.code} (${props.environment.code})` : '默认环境'
)
const localCheck = computed(() => {
  if (!form.text.trim()) return null
  return parseHarText(form.text)
})
const entryCount = computed(() => localCheck.value?.entryCount || 0)
const writeCount = computed(() => harWriteCount(preview.value))

watch(
  () => props.modelValue,
  (open) => {
    if (open) reset()
  }
)

function reset() {
  step.value = 0
  form.text = ''
  strategy.value = 'skip'
  fileError.value = ''
  preview.value = null
  previewError.value = ''
  previewLoading.value = false
  commitLoading.value = false
  commitError.value = ''
  result.value = null
  if (fileInput.value) fileInput.value.value = ''
}

async function onFileChange(event) {
  const file = event?.target?.files?.[0]
  fileError.value = ''
  if (!file) return
  try {
    form.text = await file.text()
  } catch (error) {
    fileError.value = `读取文件失败：${error?.message || '未知错误'}`
  }
}

function pickFile() {
  fileInput.value?.click()
}

function currentPayload() {
  const parsed = parseHarText(form.text)
  if (parsed.error) return { error: parsed.error }
  return buildHarPayload(envId.value, parsed.har, strategy.value)
}

async function runPreview() {
  const { payload, error } = currentPayload()
  if (error) {
    previewError.value = error
    return
  }
  previewError.value = ''
  previewLoading.value = true
  try {
    const { data } = await previewHarImport(props.projectId, payload)
    preview.value = data
    step.value = 1
  } catch (err) {
    previewError.value = err?.response?.data?.message || err?.message || '预检失败'
  } finally {
    previewLoading.value = false
  }
}

async function runCommit() {
  const { payload, error } = currentPayload()
  if (error) {
    commitError.value = error
    return
  }
  commitError.value = ''
  commitLoading.value = true
  try {
    const { data } = await commitHarImport(props.projectId, payload)
    result.value = data
    step.value = 2
    ElMessage.success(data.message || 'HAR 导入完成')
  } catch (err) {
    commitError.value = err?.response?.data?.message || err?.message || 'HAR 导入失败'
  } finally {
    commitLoading.value = false
  }
}

function finish(jump) {
  const rows = result.value?.results || []
  const ruleIds = rows.map((row) => row.ruleId).filter(Boolean)
  visible.value = false
  if (jump && ruleIds.length) emit('done', { ruleIds, results: rows })
}

function maskingsOf(row) {
  return summarizeMaskings(row.maskings)
}
</script>

<template>
  <el-dialog
    v-model="visible"
    title="导入 HAR 生成规则"
    width="min(880px, 94vw)"
    top="6vh"
    class="har-dialog"
    :close-on-click-modal="false"
  >
    <div class="har-steps">
      <span :class="{ on: step >= 0 }">1 选择 HAR 与策略</span>
      <span :class="{ on: step >= 1 }">2 预检（不落库）</span>
      <span :class="{ on: step >= 2 }">3 导入结果</span>
    </div>

    <!-- step 0：HAR 文件 + 策略 -->
    <div v-if="step === 0" class="har-scope">
      <div class="har-block">
        <div class="har-block-title">HAR 流量文件（环境 {{ envLabel }}）</div>
        <div class="har-file-row">
          <el-button size="small" @click="pickFile">选择 .har 文件…</el-button>
          <input ref="fileInput" type="file" accept=".har,.json,application/json" class="har-file-input"
            @change="onFileChange" />
          <span v-if="entryCount" class="har-muted">已识别 {{ entryCount }} 条记录（上限 {{ MAX_HAR_ENTRIES }}）</span>
          <span v-else class="har-muted">浏览器 DevTools → Network → 右键「Save all as HAR with content」</span>
        </div>
        <el-input v-model="form.text" type="textarea" :rows="8" class="har-text"
          placeholder="也可以直接粘贴 HAR JSON 内容（log.entries 数组），或在上方选择 .har 文件" />
        <p v-if="fileError" class="har-error">{{ fileError }}</p>
        <p v-else-if="localCheck?.error" class="har-error">{{ localCheck.error }}</p>
      </div>

      <div class="har-block">
        <div class="har-block-title">遇到同名规则（同 method+path+目标服务）时</div>
        <el-radio-group v-model="strategy" class="har-strategy">
          <el-radio v-for="option in STRATEGY_OPTIONS" :key="option.value" :value="option.value">
            {{ option.label }}
            <span class="har-muted">{{ option.hint }}</span>
          </el-radio>
        </el-radio-group>
      </div>

      <div class="har-block">
        <div class="har-block-title">导入规则说明</div>
        <p class="har-muted">
          只接受 http/https 请求的记录；无响应、响应体缺失或为二进制、超过 2MB、站点根路径的条目会逐条跳过并列出原因。
          同 method+path 在 HAR 内重复时保留最后一条；敏感值按模式自动脱敏（手机号、身份证、卡号、邮箱、JWT、凭证），
          路径里的敏感段泛化为 * 通配段，敏感响应头丢弃；生成的规则一律默认停用，需人工确认后启用。
        </p>
      </div>

      <p v-if="previewError" class="har-error">{{ previewError }}</p>
    </div>

    <!-- step 1：预检 -->
    <div v-else-if="step === 1 && preview" class="har-preview">
      <div class="har-stats">
        <PtBadge tone="info">{{ harSummary(preview.stats) }}</PtBadge>
        <span class="har-muted">脱敏汇总：{{ maskedKindsText(preview.stats.maskedKinds) }}</span>
      </div>

      <div v-if="preview.candidates.length" class="har-list">
        <div v-for="row in preview.candidates" :key="`${row.entryIndex}-${row.path}`" class="har-row">
          <PtBadge :tone="row.action === 'update' ? 'warn' : 'ok'">{{ actionLabel(row.action) }}</PtBadge>
          <span class="mono har-row-title">{{ row.method }} {{ row.path }}</span>
          <span class="har-muted">← HAR 第 {{ row.entryIndex }} 条 · {{ row.statusCode }} ·
            {{ row.responseChars }} 字符</span>
          <span v-if="row.existingRuleId" class="har-muted">
            （已有 #{{ row.existingRuleId }} {{ row.existingRuleName }}）
          </span>
          <span class="har-masks">
            <PtBadge v-for="m in maskingsOf(row)" :key="m.kind" tone="danger">{{ m.label }}×{{ m.count }}</PtBadge>
          </span>
        </div>
      </div>
      <p v-else class="har-muted">没有可生成的规则（全部被跳过），调整 HAR 或策略后重试。</p>

      <div v-if="preview.skipped.length" class="har-list har-skipped">
        <div v-for="(row, index) in preview.skipped" :key="`${row.entryIndex}-${row.reasonCode}-${index}`" class="har-row">
          <PtBadge tone="neutral">跳过</PtBadge>
          <span class="har-muted">第 {{ row.entryIndex }} 条</span>
          <span>{{ harReasonTitle(row.reasonCode) }}</span>
          <span class="har-muted">{{ row.reason }}</span>
        </div>
      </div>

      <ul v-if="preview.warnings?.length" class="har-warnings">
        <li v-for="(warning, index) in preview.warnings" :key="index">{{ warning }}</li>
      </ul>

      <p v-if="commitError" class="har-error">{{ commitError }}</p>
    </div>

    <!-- step 2：结果 -->
    <div v-else class="har-result">
      <p class="har-result-line">{{ result?.message || 'HAR 导入完成' }}</p>
      <p class="har-muted">{{ harSummary(result?.stats) }}</p>
      <div class="har-list">
        <div v-for="row in result?.results || []" :key="row.ruleId" class="har-row">
          <PtBadge :tone="row.action === 'updated' ? 'warn' : 'ok'">
            {{ harResultActionLabel(row.action) }}
          </PtBadge>
          <span class="mono har-row-title">{{ row.method }} {{ row.path }}</span>
          <span class="har-muted">规则 #{{ row.ruleId }}「{{ row.name }}」· {{ row.enabled ? '启用中' : '默认停用' }}</span>
        </div>
      </div>
      <p v-if="!(result?.results || []).length" class="har-muted">本次没有写入：{{ result?.message }}</p>
    </div>

    <template #footer>
      <template v-if="step === 0">
        <el-button size="small" @click="visible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="previewLoading" class="har-preview-btn"
          @click="runPreview">预检 HAR</el-button>
      </template>
      <template v-else-if="step === 1">
        <el-button size="small" @click="step = 0">返回调整</el-button>
        <el-button size="small" type="primary" :disabled="!writeCount" :loading="commitLoading"
          class="har-commit-btn" @click="runCommit">确认写入 {{ writeCount }} 条</el-button>
      </template>
      <template v-else>
        <el-button size="small" @click="visible = false">留在本页</el-button>
        <el-button size="small" type="primary" class="har-jump-btn"
          :disabled="!(result?.results || []).length" @click="finish(true)">去规则页检查</el-button>
      </template>
    </template>
  </el-dialog>
</template>

<style scoped>
.har-steps {
  display: flex;
  gap: 18px;
  margin-bottom: 14px;
  font-size: 12px;
  color: var(--pt-faint);
}

.har-steps .on {
  color: var(--pt-text);
  font-weight: 600;
}

.har-block {
  margin-bottom: 14px;
}

.har-block-title {
  margin-bottom: 6px;
  font-size: 12.5px;
  font-weight: 600;
}

.har-file-row {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
  margin-bottom: 8px;
}

.har-file-input {
  display: none;
}

.har-text :deep(textarea) {
  font-family: var(--pt-font-mono, ui-monospace, SFMono-Regular, Menlo, monospace);
  font-size: 12px;
}

.har-strategy {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.har-strategy :deep(.el-radio__label) {
  display: flex;
  flex-direction: column;
  gap: 2px;
  white-space: normal;
  line-height: 1.5;
}

.har-muted {
  font-size: 11.5px;
  color: var(--pt-muted);
}

.har-error {
  margin: 8px 0 0;
  font-size: 12px;
  color: var(--pt-danger);
}

.har-stats {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
  margin-bottom: 10px;
}

.har-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 280px;
  overflow: auto;
  margin-bottom: 10px;
  padding: 8px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-sm);
  background: var(--pt-surface-2);
}

.har-skipped {
  background: transparent;
}

.har-row {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
  font-size: 12px;
}

.har-row-title {
  font-weight: 600;
  overflow-wrap: anywhere;
}

.har-masks {
  display: inline-flex;
  gap: 4px;
}

.har-warnings {
  margin: 0 0 8px 18px;
  padding: 0;
  font-size: 11.5px;
  color: var(--pt-warning);
}

.har-result-line {
  margin: 0 0 4px;
  font-size: 13px;
  font-weight: 600;
}
</style>
