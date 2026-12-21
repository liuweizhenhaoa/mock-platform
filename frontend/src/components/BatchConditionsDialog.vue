<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElMessage } from '../element'
import { updateBatchConditions } from '../api/httpRules'
import {
  CONDITION_OPERATORS,
  CONDITION_SOURCES,
  conditionRowsPayload,
  makeConditionRow,
  validateConditionRows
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

const OPERATOR_LABELS = {
  equals: '等于',
  notEquals: '不等于',
  contains: '包含',
  regex: '正则',
  exists: '存在',
  notExists: '不存在'
}
const SOURCE_LABELS = { HEADER: 'Header', QUERY: 'Query', BODY: 'Body' }

const rows = ref([makeConditionRow({ source: 'HEADER' })])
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
const validation = computed(() => validateConditionRows(rows.value))
const errorsByIndex = computed(() => {
  const map = {}
  validation.value.errors.forEach((item) => {
    if (map[item.index] == null) map[item.index] = item.message
  })
  return map
})
const shadowed = computed(() => dryRun.value?.shadowed || [])
const shadowSummary = computed(() => shadowed.value.map((item) => {
  const other = item.shadowedBy || {}
  return `${other.method || item.method || ''} ${other.path || item.path || ''}`.trim()
}).join('、'))
const affectedCount = computed(() =>
  dryRun.value?.affected ?? ruleIds.value.length)
const canDryRun = computed(() =>
  !props.isProduction && props.projectId != null
  && ruleIds.value.length > 0 && validation.value.ok)
const canCommit = computed(() =>
  canDryRun.value && !dryRunLoading.value && Boolean(dryRun.value) && !submitting.value)
const rulePreviewText = computed(() => {
  const selected = props.rules || []
  if (!selected.length) return ''
  const names = selected.slice(0, 3).map((rule) =>
    `#${rule.id} ${rule.method} ${rule.path}`)
  return `${names.join('、')}${selected.length > 3 ? ` 等 ${selected.length} 条` : ''}`
})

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

watch(
  rows,
  () => {
    if (submitting.value) return
    idempotencyKey.value = ''
    submitError.value = ''
    if (props.modelValue) scheduleDryRun()
  },
  { deep: true }
)

onBeforeUnmount(() => {
  if (dryRunTimer) clearTimeout(dryRunTimer)
})

function reset() {
  rows.value = [makeConditionRow({ source: 'HEADER' })]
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
    const { data } = await updateBatchConditions(props.projectId, {
      ruleIds: ruleIds.value,
      conditions: conditionRowsPayload(rows.value),
      dryRun: true
    })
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

function addCondition(source) {
  if (props.isProduction) return
  if (!CONDITION_SOURCES.includes(source)) return
  rows.value.push(makeConditionRow({ source }))
}

function removeRow(index) {
  if (props.isProduction) return
  rows.value.splice(index, 1)
}

function conditionFieldPlaceholder(row) {
  if (row.source === 'HEADER') return '例如 X-Mock-Case'
  if (row.source === 'QUERY') return '例如 tenantId'
  return 'JSONPath，例如 $.orderNo'
}

function onSourceChange(row) {
  row.field = ''
  row.value = ''
  row.operator = 'equals'
}

function newKey() {
  if (globalThis.crypto?.randomUUID) return globalThis.crypto.randomUUID()
  return `conditions-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`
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
  if (!validation.value.ok) {
    ElMessage.warning(validation.value.message)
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
    const { data } = await updateBatchConditions(props.projectId, {
      ruleIds: ruleIds.value,
      conditions: conditionRowsPayload(rows.value),
      dryRun: false,
      idempotencyKey: key
    })
    ElMessage.success(`已为 ${data?.affected ?? ruleIds.value.length} 条规则添加条件`)
    emit('updated', data)
    visible.value = false
  } catch (error) {
    submitError.value = error?.response?.data?.message || error?.message || '批量加条件失败'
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
    data-testid="batch-conditions-dialog"
    title="批量加条件"
    width="660px"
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
        将修改 {{ affectedCount }} 条规则的匹配条件，保存后立即生效。原条件会保留并与新条件同时生效（AND）。
      </p>

      <div class="section-head">
        <span class="section-title">统一条件</span>
        <el-dropdown trigger="click" :disabled="isProduction || !ruleIds.length" @command="addCondition">
          <el-button size="small" data-testid="batch-conditions-add" :disabled="isProduction || !ruleIds.length">添加条件</el-button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="HEADER">Header</el-dropdown-item>
              <el-dropdown-item command="QUERY">Query</el-dropdown-item>
              <el-dropdown-item command="BODY">Body</el-dropdown-item>
              <el-dropdown-item command="IP" divided disabled title="后续增强，当前不可选">
                来源 IP（需后端支持）
              </el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </div>

      <div class="condition-list">
        <div
          v-for="(row, index) in rows"
          :key="index"
          class="condition-row"
          data-testid="batch-conditions-row"
          :class="{ 'has-error': errorsByIndex[index] }"
        >
          <div class="condition-fields">
            <el-select
              v-model="row.source"
              size="small"
              class="cond-source"
              :disabled="isProduction || submitting"
              @change="onSourceChange(row)"
            >
              <el-option
                v-for="source in CONDITION_SOURCES"
                :key="source"
                :label="SOURCE_LABELS[source]"
                :value="source"
              />
            </el-select>
            <el-input
              v-model="row.field"
              size="small"
              class="mono cond-field"
              :placeholder="conditionFieldPlaceholder(row)"
              :disabled="isProduction || submitting"
            />
            <el-select
              v-model="row.operator"
              size="small"
              class="cond-operator"
              :disabled="isProduction || submitting"
            >
              <el-option
                v-for="op in CONDITION_OPERATORS"
                :key="op"
                :label="OPERATOR_LABELS[op] || op"
                :value="op"
              />
            </el-select>
            <el-input
              v-model="row.value"
              size="small"
              class="mono cond-value"
              :placeholder="row.operator === 'exists' || row.operator === 'notExists' ? '无需填写' : '条件值'"
              :disabled="isProduction || submitting || row.operator === 'exists' || row.operator === 'notExists'"
            />
            <el-button
              link
              type="danger"
              size="small"
              :disabled="isProduction || submitting"
              @click="removeRow(index)"
            >
              删除
            </el-button>
          </div>
          <p v-if="errorsByIndex[index]" class="inline-error">{{ errorsByIndex[index] }}</p>
        </div>
      </div>

      <div v-if="dryRunError" class="dry-run-error">
        <span>预检失败：{{ dryRunError }}</span>
        <el-button link type="primary" size="small" @click="runDryRun">重试预检</el-button>
      </div>

      <div v-else-if="dryRunLoading" class="dry-run-loading">
        正在预检影响范围与遮蔽情况…
      </div>

      <template v-else-if="dryRun">
        <div class="dry-run-card">
          <PtIcon name="check" :size="14" />
          <span>将影响 {{ dryRun.affected ?? ruleIds.length }} 条规则；原条件保留，新条件以 AND 方式追加。</span>
        </div>
        <el-alert
          v-if="shadowed.length"
          class="shadow-alert"
          type="warning"
          show-icon
          :closable="false"
          :title="`其中 ${shadowed.length} 条规则可能被更精确规则遮蔽：${shadowSummary}`"
          description="优先级更高或路径更精确的规则会先命中；被遮蔽规则仍可响应不满足对方条件的请求。"
        />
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
          <template v-else-if="!validation.ok">{{ validation.message }}</template>
          <template v-else-if="isProduction">生产环境禁止写入</template>
          <template v-else>保存后立即生效</template>
        </span>
        <div class="footer-actions">
          <el-button :disabled="submitting" @click="close">取消</el-button>
          <el-button
            type="primary"
            data-testid="batch-conditions-commit"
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
  gap: 10px;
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

.section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.section-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--pt-text);
}

.condition-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.condition-row {
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-sm, 8px);
  padding: 8px;
}

.condition-row.has-error {
  border-color: var(--pt-p0-line);
  background: var(--pt-p0-soft);
}

.condition-fields {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.cond-source {
  width: 92px;
}

.cond-field {
  flex: 1 1 140px;
  min-width: 110px;
}

.cond-operator {
  width: 96px;
}

.cond-value {
  flex: 1 1 130px;
  min-width: 100px;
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

.shadow-alert,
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
</style>
