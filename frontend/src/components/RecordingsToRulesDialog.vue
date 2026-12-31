<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from '../element'
import { commitRecordingsToRules, previewRecordingsToRules } from '../api/recordings'
import {
  MAX_BATCH_CONVERSION,
  STRATEGY_OPTIONS,
  actionLabel,
  buildToRulesPayload,
  conversionSummary,
  maskedKindsText,
  newIdempotencyKey,
  reasonTitle,
  summarizeMaskings
} from '../utils/recordingsToRules'
import PtBadge from './ui/PtBadge.vue'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  projectId: { type: Number, default: null },
  environment: { type: Object, default: null },
  checkedIds: { type: Array, default: () => [] }
})
const emit = defineEmits(['update:modelValue', 'done'])

const visible = computed({
  get: () => props.modelValue,
  set: (value) => emit('update:modelValue', value)
})

const step = ref(0)
const mode = ref('ids')
const form = reactive({ path: '', method: '', hours: '', limit: MAX_BATCH_CONVERSION })
const strategy = ref('skip')
const preview = ref(null)
const previewError = ref('')
const previewLoading = ref(false)
const commitLoading = ref(false)
const commitError = ref('')
const result = ref(null)
// 幂等键：一次「预检 → 提交」意图一个键；提交失败重试复用同键，重新预检换新键（R25）
const idempotencyKey = ref('')

const envId = computed(() => props.environment?.id ?? null)
const envLabel = computed(() =>
  props.environment ? `${props.environment.name || props.environment.code} (${props.environment.code})` : '默认环境'
)
const selectedCount = computed(() => props.checkedIds.length)
const hasPreview = computed(() => Boolean(preview.value))
const writeCount = computed(() =>
  (preview.value?.stats?.creates || 0) + (preview.value?.stats?.updates || 0)
)
const canOpen = computed(() => visible.value && step.value === 0)

watch(
  () => props.modelValue,
  (open) => {
    if (open) reset()
  }
)

function reset() {
  step.value = 0
  mode.value = selectedCount.value ? 'ids' : 'selector'
  form.path = ''
  form.method = ''
  form.hours = ''
  form.limit = MAX_BATCH_CONVERSION
  strategy.value = 'skip'
  preview.value = null
  previewError.value = ''
  previewLoading.value = false
  commitLoading.value = false
  commitError.value = ''
  result.value = null
  idempotencyKey.value = newIdempotencyKey()
}

function currentPayload() {
  return buildToRulesPayload(
    {
      mode: mode.value,
      ids: props.checkedIds,
      selector: { path: form.path, method: form.method, hours: form.hours, limit: form.limit },
      strategy: strategy.value,
      idempotencyKey: idempotencyKey.value
    },
    envId.value
  )
}

async function runPreview() {
  // 每次预检开启一次新的「转换意图」：换新幂等键，提交重试仍复用此键
  idempotencyKey.value = newIdempotencyKey()
  const { payload, error } = currentPayload()
  if (error) {
    previewError.value = error
    return
  }
  previewError.value = ''
  previewLoading.value = true
  try {
    const { data } = await previewRecordingsToRules(props.projectId, payload)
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
    const { data } = await commitRecordingsToRules(props.projectId, payload)
    result.value = data
    step.value = 2
    ElMessage.success(data.message || '批量转换完成')
  } catch (err) {
    commitError.value = err?.response?.data?.message || err?.message || '批量转换失败'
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
    title="录制批量转规则"
    width="min(880px, 94vw)"
    top="6vh"
    class="r2r-dialog"
    :close-on-click-modal="false"
  >
    <div class="r2r-steps">
      <span :class="{ on: step >= 0 }">1 选择范围与策略</span>
      <span :class="{ on: step >= 1 }">2 预检（不落库）</span>
      <span :class="{ on: step >= 2 }">3 生成结果</span>
    </div>

    <!-- step 0：范围 + 策略 -->
    <div v-if="step === 0" class="r2r-scope">
      <div class="r2r-block">
        <div class="r2r-block-title">选择要转换的录制（环境 {{ envLabel }}）</div>
        <el-radio-group v-model="mode" class="r2r-mode">
          <el-radio value="ids" :disabled="!selectedCount">
            已勾选的 {{ selectedCount }} 条
          </el-radio>
          <el-radio value="selector">按条件批量选（取最新）</el-radio>
        </el-radio-group>
        <div v-if="mode === 'selector'" class="r2r-selector">
          <el-input v-model="form.path" size="small" class="r2r-path"
            placeholder="路径包含，如 /orders" clearable />
          <el-select v-model="form.method" size="small" class="r2r-method" placeholder="方法" clearable>
            <el-option v-for="m in ['GET', 'POST', 'PUT', 'PATCH', 'DELETE']" :key="m" :value="m" :label="m" />
          </el-select>
          <el-select v-model="form.hours" size="small" class="r2r-hours" placeholder="时间窗" clearable>
            <el-option value="" label="不限时间" />
            <el-option value="1" label="最近 1 小时" />
            <el-option value="6" label="最近 6 小时" />
            <el-option value="24" label="最近 24 小时" />
            <el-option value="72" label="最近 3 天" />
          </el-select>
          <el-input-number v-model="form.limit" size="small" :min="1" :max="MAX_BATCH_CONVERSION"
            class="r2r-limit" />
          <span class="r2r-muted">条上限（≤{{ MAX_BATCH_CONVERSION }}）</span>
        </div>
        <p v-else-if="!selectedCount" class="r2r-muted">
          先在列表「批量」模式勾选录制，或切换为按条件批量选。
        </p>
      </div>

      <div class="r2r-block">
        <div class="r2r-block-title">遇到同名规则（同 method+path+目标服务）时</div>
        <el-radio-group v-model="strategy" class="r2r-strategy">
          <el-radio v-for="option in STRATEGY_OPTIONS" :key="option.value" :value="option.value">
            {{ option.label }}
            <span class="r2r-muted">{{ option.hint }}</span>
          </el-radio>
        </el-radio-group>
      </div>

      <div class="r2r-block">
        <div class="r2r-block-title">脱敏说明</div>
        <p class="r2r-muted">
          转换时按值模式自动脱敏：手机号、身份证号、银行卡号（Luhn 校验）、邮箱、JWT、Bearer/Basic
          凭证替换为 &lt;REDACTED:类型&gt; 占位符；路径里的敏感段泛化为 * 通配段；敏感响应头直接丢弃。
          生成的规则一律默认停用，需人工确认后启用。
        </p>
      </div>

      <p v-if="previewError" class="r2r-error">{{ previewError }}</p>
    </div>

    <!-- step 1：预检 -->
    <div v-else-if="step === 1 && hasPreview" class="r2r-preview">
      <div class="r2r-stats">
        <PtBadge tone="info">扫描 {{ preview.stats.scanned }}</PtBadge>
        <PtBadge tone="ok">将新建 {{ preview.stats.creates }}</PtBadge>
        <PtBadge v-if="preview.stats.updates" tone="warn">将覆盖响应 {{ preview.stats.updates }}</PtBadge>
        <PtBadge v-if="preview.stats.skipped" tone="warn">跳过 {{ preview.stats.skipped }}</PtBadge>
        <span class="r2r-muted">脱敏汇总：{{ maskedKindsText(preview.stats.maskedKinds) }}</span>
      </div>

      <div v-if="preview.candidates.length" class="r2r-list">
        <div v-for="row in preview.candidates" :key="row.recordingId" class="r2r-row">
          <PtBadge :tone="row.action === 'update' ? 'warn' : 'ok'">{{ actionLabel(row.action) }}</PtBadge>
          <span class="mono r2r-row-title">{{ row.method }} {{ row.path }}</span>
          <span class="r2r-muted">← 录制 #{{ row.recordingId }} · {{ row.statusCode }} ·
            {{ row.responseChars }} 字符<span v-if="row.responseTruncated"> · 已截断</span></span>
          <span v-if="row.existingRuleId" class="r2r-muted">（已有 #{{ row.existingRuleId }} {{ row.existingRuleName }}）</span>
          <span class="r2r-masks">
            <PtBadge v-for="m in maskingsOf(row)" :key="m.kind" tone="danger">{{ m.label }}×{{ m.count }}</PtBadge>
          </span>
        </div>
      </div>
      <p v-else class="r2r-muted">没有可生成的规则（全部被跳过），调整策略或范围后重试。</p>

      <div v-if="preview.skipped.length" class="r2r-list r2r-skipped">
        <div v-for="row in preview.skipped" :key="`${row.recordingId}-${row.reasonCode}`" class="r2r-row">
          <PtBadge tone="neutral">跳过</PtBadge>
          <span class="r2r-muted">录制 #{{ row.recordingId }}</span>
          <span>{{ reasonTitle(row.reasonCode) }}</span>
          <span class="r2r-muted">{{ row.reason }}</span>
        </div>
      </div>

      <ul v-if="preview.warnings.length" class="r2r-warnings">
        <li v-for="(warning, index) in preview.warnings" :key="index">{{ warning }}</li>
      </ul>

      <p v-if="commitError" class="r2r-error">{{ commitError }}</p>
    </div>

    <!-- step 2：结果 -->
    <div v-else class="r2r-result">
      <p class="r2r-result-line">{{ result?.message || '批量转换完成' }}</p>
      <p v-if="result?.idempotentReplay" class="r2r-replay-tip">
        幂等命中（键 {{ result.idempotencyKey }}）：同一提交不会重复生成规则，下面回放的是上次的结果。
      </p>
      <p class="r2r-muted">{{ conversionSummary(result) }}</p>
      <div class="r2r-list">
        <div v-for="row in result?.results || []" :key="row.ruleId" class="r2r-row">
          <PtBadge :tone="row.action === 'updated' ? 'warn' : 'ok'">
            {{ row.action === 'updated' ? '已覆盖' : '已新建' }}
          </PtBadge>
          <span class="mono r2r-row-title">{{ row.method }} {{ row.path }}</span>
          <span class="r2r-muted">规则 #{{ row.ruleId }}「{{ row.name }}」· {{ row.enabled ? '启用中' : '默认停用' }}</span>
        </div>
      </div>
      <p v-if="!(result?.results || []).length" class="r2r-muted">本次没有写入：{{ result?.message }}</p>
    </div>

    <template #footer>
      <template v-if="step === 0">
        <el-button size="small" @click="visible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="previewLoading" class="r2r-preview-btn"
          @click="runPreview">生成预检</el-button>
      </template>
      <template v-else-if="step === 1">
        <el-button size="small" @click="step = 0">返回调整</el-button>
        <el-button size="small" type="primary" :disabled="!writeCount" :loading="commitLoading"
          class="r2r-commit-btn" @click="runCommit">确认生成 {{ writeCount }} 条</el-button>
      </template>
      <template v-else>
        <el-button size="small" @click="visible = false">留在本页</el-button>
        <el-button size="small" type="primary" class="r2r-jump-btn"
          :disabled="!(result?.results || []).length" @click="finish(true)">去规则页检查</el-button>
      </template>
    </template>
  </el-dialog>
</template>

<style scoped>
.r2r-steps {
  display: flex;
  gap: 18px;
  margin-bottom: 14px;
  font-size: 12px;
  color: var(--pt-faint);
}

.r2r-steps .on {
  color: var(--pt-text);
  font-weight: 600;
}

.r2r-block {
  margin-bottom: 14px;
}

.r2r-block-title {
  margin-bottom: 6px;
  font-size: 12.5px;
  font-weight: 600;
}

.r2r-mode,
.r2r-strategy {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.r2r-strategy :deep(.el-radio__label) {
  display: flex;
  flex-direction: column;
  gap: 2px;
  white-space: normal;
  line-height: 1.5;
}

.r2r-selector {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
  margin-top: 8px;
}

.r2r-path {
  width: 220px;
}

.r2r-method,
.r2r-hours {
  width: 120px;
}

.r2r-limit {
  width: 110px;
}

.r2r-replay-tip {
  margin: 2px 0 4px;
  font-size: 12px;
  color: var(--pt-warning);
}

.r2r-muted {
  font-size: 11.5px;
  color: var(--pt-muted);
}

.r2r-error {
  margin: 8px 0 0;
  font-size: 12px;
  color: var(--pt-danger);
}

.r2r-stats {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
  margin-bottom: 10px;
}

.r2r-list {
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

.r2r-skipped {
  background: transparent;
}

.r2r-row {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
  font-size: 12px;
}

.r2r-row-title {
  font-weight: 600;
  overflow-wrap: anywhere;
}

.r2r-masks {
  display: inline-flex;
  gap: 4px;
}

.r2r-warnings {
  margin: 0 0 8px 18px;
  padding: 0;
  font-size: 11.5px;
  color: var(--pt-warning);
}

.r2r-result-line {
  margin: 0 0 4px;
  font-size: 13px;
  font-weight: 600;
}
</style>
