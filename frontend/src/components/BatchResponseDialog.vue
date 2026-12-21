<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElMessage } from '../element'
import { updateBatchResponse } from '../api/httpRules'
import {
  DEFAULT_STATUS_CODE,
  DEFAULT_UNIFORM_BODY,
  formatJsonBody,
  validateResponseBodyJson
} from '../utils/batchMock'
import PtIcon from './ui/PtIcon.vue'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  projectId: { type: Number, default: null },
  rules: { type: Array, default: () => [] },
  isProduction: { type: Boolean, default: false }
})
const emit = defineEmits(['update:modelValue', 'updated'])

const visible = computed({
  get: () => props.modelValue,
  set: (value) => emit('update:modelValue', value)
})

const statusCode = ref(DEFAULT_STATUS_CODE)
const responseBody = ref(DEFAULT_UNIFORM_BODY)
const dryRun = ref(null)
const dryRunLoading = ref(false)
const dryRunError = ref('')
const submitting = ref(false)
const submitError = ref('')
const idempotencyKey = ref('')
let dryRunTimer = null
let dryRunSeq = 0

const ruleIds = computed(() =>
  (props.rules || []).map((rule) => rule.id).filter((id) => id != null))
const rulePreviewText = computed(() => {
  const selected = props.rules || []
  if (!selected.length) return ''
  const names = selected.slice(0, 3).map((rule) =>
    `#${rule.id} ${rule.method} ${rule.path}`)
  return `${names.join('、')}${selected.length > 3 ? ` 等 ${selected.length} 条` : ''}`
})
const jsonError = computed(() => validateResponseBodyJson(responseBody.value))
const statusError = computed(() => {
  const value = Number(statusCode.value)
  if (!Number.isInteger(value) || value < 100 || value > 599) return '状态码需为 100-599 的整数'
  return ''
})
const affectedCount = computed(() =>
  dryRun.value?.affected ?? ruleIds.value.length)
const mixedResponses = computed(() => dryRun.value?.mixedResponses === true)
const canDryRun = computed(() =>
  !props.isProduction && props.projectId != null
  && ruleIds.value.length > 0 && !jsonError.value && !statusError.value)
const canCommit = computed(() =>
  canDryRun.value && !dryRunLoading.value && Boolean(dryRun.value) && !submitting.value)

const responseChangedSignature = computed(() =>
  `${statusCode.value}|${responseBody.value}`)

watch(
  () => props.modelValue,
  (open) => {
    if (open) reset()
  }
)

watch(
  () => [props.rules, props.projectId, props.isProduction],
  () => {
    if (props.modelValue) scheduleDryRun()
  },
  { deep: true }
)

watch(responseChangedSignature, () => {
  if (submitting.value) return
  idempotencyKey.value = ''
  submitError.value = ''
  if (props.modelValue) scheduleDryRun()
})

onBeforeUnmount(() => {
  if (dryRunTimer) clearTimeout(dryRunTimer)
})

function reset() {
  statusCode.value = DEFAULT_STATUS_CODE
  responseBody.value = DEFAULT_UNIFORM_BODY
  dryRun.value = null
  dryRunError.value = ''
  dryRunLoading.value = false
  submitting.value = false
  submitError.value = ''
  idempotencyKey.value = ''
  scheduleDryRun()
}

function scheduleDryRun() {
  if (dryRunTimer) clearTimeout(dryRunTimer)
  dryRunTimer = setTimeout(() => {
    runDryRun()
  }, 220)
}

function payload(dryRunFlag, extra = {}) {
  return {
    ruleIds: ruleIds.value,
    statusCode: Number(statusCode.value),
    contentType: 'application/json',
    responseBody: responseBody.value,
    dryRun: dryRunFlag,
    ...extra
  }
}

async function runDryRun() {
  dryRunSeq += 1
  const current = dryRunSeq
  if (!canDryRun.value) {
    dryRun.value = null
    dryRunError.value = ''
    dryRunLoading.value = false
    return
  }
  dryRunLoading.value = true
  dryRunError.value = ''
  try {
    const { data } = await updateBatchResponse(props.projectId, payload(true))
    if (current !== dryRunSeq) return
    dryRun.value = data || {}
  } catch (error) {
    if (current !== dryRunSeq) return
    dryRun.value = null
    dryRunError.value = error?.response?.data?.message || error?.message || '预检失败'
  } finally {
    if (current === dryRunSeq) dryRunLoading.value = false
  }
}

function formatJson() {
  const formatted = formatJsonBody(responseBody.value)
  if (formatted.ok) responseBody.value = formatted.text
  else ElMessage.warning(formatted.error)
}

function insertExample() {
  responseBody.value = JSON.stringify(JSON.parse(DEFAULT_UNIFORM_BODY), null, 2)
}

function newKey() {
  if (globalThis.crypto?.randomUUID) return globalThis.crypto.randomUUID()
  return `response-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`
}

async function confirmCommit() {
  if (submitting.value) return
  if (props.isProduction) {
    ElMessage.warning('生产环境禁止批量修改规则')
    return
  }
  if (!props.projectId || !ruleIds.value.length) {
    ElMessage.warning('请先选择至少 1 条规则')
    return
  }
  if (statusError.value) {
    ElMessage.warning(statusError.value)
    return
  }
  if (jsonError.value) {
    ElMessage.warning(jsonError.value)
    return
  }
  if (!dryRun.value) {
    ElMessage.warning(dryRunError.value || '请等待预检完成')
    return
  }
  const key = idempotencyKey.value || newKey()
  idempotencyKey.value = key
  submitting.value = true
  submitError.value = ''
  try {
    const { data } = await updateBatchResponse(props.projectId, payload(false, { idempotencyKey: key }))
    ElMessage.success(`已统一修改 ${data?.affected ?? ruleIds.value.length} 条规则的响应`)
    emit('updated', data)
    visible.value = false
  } catch (error) {
    submitError.value = error?.response?.data?.message || error?.message || '批量改响应失败'
  } finally {
    submitting.value = false
  }
}

function close() {
  if (submitting.value) return
  visible.value = false
}
</script>

<template>
  <el-dialog
    v-model="visible"
    data-testid="batch-response-dialog"
    title="批量改响应"
    width="620px"
    append-to-body
    :close-on-click-modal="false"
    :close-on-press-escape="!submitting"
    :show-close="!submitting"
  >
    <div class="dialog-body">
      <el-alert
        v-if="isProduction"
        type="error"
        show-icon
        :closable="false"
        title="生产环境禁止 Mock：不会修改任何规则"
      />
      <el-alert
        v-else-if="!ruleIds.length"
        type="warning"
        show-icon
        :closable="false"
        title="请先选择至少 1 条规则"
      />

      <div class="rules-summary">
        <span class="summary-kicker">将修改 {{ ruleIds.length }} 条规则</span>
        <span v-if="rulePreviewText" class="rule-list mono">{{ rulePreviewText }}</span>
      </div>

      <p class="lead">
        将覆盖 {{ affectedCount }} 条规则的响应状态码与响应体，保存后立即生效。匹配条件保持不变。
      </p>

      <div class="two-col">
        <div class="field-block">
          <label class="field-label">状态码</label>
          <el-input-number
            v-model="statusCode"
            :min="100"
            :max="599"
            :step="1"
            step-strictly
            controls-position="right"
            :disabled="isProduction || submitting"
          />
          <p v-if="statusError" class="inline-error">{{ statusError }}</p>
        </div>
        <div class="field-block">
          <label class="field-label">Content-Type</label>
          <el-input model-value="application/json" disabled class="mono" />
          <p class="hint-text">固定为 application/json，响应体需为合法 JSON。</p>
        </div>
      </div>

      <div class="field-block">
        <div class="field-label-row">
          <label class="field-label">响应体（JSON）</label>
          <div class="field-tools">
            <el-button link size="small" :disabled="isProduction || submitting" @click="formatJson">格式化</el-button>
            <el-button link size="small" :disabled="isProduction || submitting" @click="insertExample">插入示例</el-button>
          </div>
        </div>
        <el-input
          v-model="responseBody"
          data-testid="batch-response-body"
          type="textarea"
          :rows="7"
          resize="vertical"
          class="mono"
          :disabled="isProduction || submitting"
        />
        <p v-if="jsonError" class="inline-error">{{ jsonError }}</p>
      </div>

      <div v-if="dryRunError" class="dry-run-error">
        <span>预检失败：{{ dryRunError }}</span>
        <el-button link type="primary" size="small" @click="runDryRun">重试预检</el-button>
      </div>

      <div v-else-if="dryRunLoading" class="dry-run-loading">
        正在预检影响范围与所选响应差异…
      </div>

      <template v-else-if="dryRun">
        <el-alert
          v-if="mixedResponses"
          type="warning"
          show-icon
          :closable="false"
          :title="`所选 ${affectedCount} 条规则当前的状态码或响应体不一致`"
          description="继续保存会把这些规则的响应统一覆盖为上面这套状态码与响应体，匹配条件保持不变。"
        />
        <div v-else class="dry-run-card">
          <PtIcon name="check" :size="14" />
          <span>
            所选 {{ affectedCount }} 条规则当前响应一致；保存后将统一覆盖为状态码 {{ statusCode }} 与上方 JSON 响应体。
          </span>
        </div>
      </template>

      <el-alert
        v-if="submitError"
        class="submit-error"
        type="error"
        show-icon
        :closable="false"
        title="修改失败，未修改任何规则"
        :description="`${submitError}。服务端已原子回滚，请检查后重试。`"
      />
    </div>

    <template #footer>
      <div class="dialog-footer">
        <span class="footer-hint">
          <template v-if="!ruleIds.length">至少选择 1 条规则后可修改</template>
          <template v-else-if="statusError">{{ statusError }}</template>
          <template v-else-if="jsonError">{{ jsonError }}</template>
          <template v-else-if="isProduction">生产环境禁止写入</template>
          <template v-else>匹配条件保持不变</template>
        </span>
        <div class="footer-actions">
          <el-button :disabled="submitting" @click="close">取消</el-button>
          <el-button
            type="primary"
            data-testid="batch-response-commit"
            :loading="submitting"
            :disabled="!canCommit"
            @click="confirmCommit"
          >
            {{ submitting ? '提交中…' : (submitError ? '重试修改' : `确认修改 ${ruleIds.length} 条`) }}
          </el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.dialog-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.rules-summary {
  display: flex;
  flex-direction: column;
  gap: 3px;
  padding: 8px 10px;
  border-radius: var(--pt-r-sm, 8px);
  border: 1px solid var(--pt-line-soft);
  background: var(--pt-panel-2);
  font-size: 12px;
}

.summary-kicker {
  font-weight: 600;
  color: var(--pt-text);
}

.rule-list {
  color: var(--pt-muted);
  word-break: break-all;
}

.lead {
  margin: 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--pt-muted);
}

.two-col {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px;
}

.field-block {
  min-width: 0;
}

.field-label-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.field-label {
  display: block;
  font-size: 12px;
  color: var(--pt-muted);
  margin-bottom: 6px;
}

.field-tools {
  display: flex;
  gap: 8px;
  margin-bottom: 6px;
}

.hint-text {
  margin: 6px 0 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--pt-muted);
}

.inline-error {
  margin: 6px 0 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--pt-danger);
}

.dry-run-loading,
.dry-run-error {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  color: var(--pt-muted);
}

.dry-run-error {
  color: var(--pt-danger);
}

.dry-run-card {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  padding: 8px 10px;
  border-radius: var(--pt-r-sm, 8px);
  border: 1px solid var(--pt-ok-line);
  background: var(--pt-ok-soft);
  color: var(--pt-ok-text);
  font-size: 12px;
  line-height: 1.6;
}

.submit-error {
  margin: 0;
}

.dialog-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.footer-hint {
  font-size: 12px;
  color: var(--pt-muted);
  text-align: left;
}

.footer-actions {
  display: flex;
  gap: 8px;
  margin-left: auto;
}

@media (max-width: 640px) {
  .two-col {
    grid-template-columns: 1fr;
  }
}
</style>
