<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import axios from 'axios'
import { ElMessage, ElMessageBox, ElNotification } from '../element'
import { useProjectStore } from '../store/project'
import { listEnvironments } from '../api/projects'
import { getLog, listLogs } from '../api/logs'
import { concreteMockPath, mockBaseUrl } from '../utils/endpoint'
import { buildAccessSnippets } from '../utils/mockAccess'
import { actorLabel } from '../utils/actor'
import { formatDateTime, formatTime } from '../utils/time'
import { confirmAction, promptAction } from '../utils/confirm'
import {
  cloneHttpRule,
  createHttpRule,
  deleteHttpRule,
  exportOpenApiDocument,
  exportPostmanCollection,
  getHttpRuleSequenceState,
  listHttpRules,
  resetHttpRuleSequence,
  setHttpRuleOwner,
  updateHttpRule
} from '../api/httpRules'
import { restoreRecycleItem } from '../api/collaboration'
import { createRuleTemplate, deleteRuleTemplate, listRuleTemplates } from '../api/templates'
import { EXPIRY_OPTIONS, EXPIRY_OPTIONS_WITH_KEEP, expiryPayload, formatExpiry } from '../utils/expiry'
import { registerDraftGuard } from '../utils/draftGuard'
import { normalizeRuleOwner } from '../utils/ruleOwnership'
import { parseCurl } from '../utils/curl'
import {
  MATCH_BODY_OPERATORS,
  matchBodyPayload,
  matchBodyRowError,
  matchBodyRowsFromValue,
  matchBodyTextFromRows,
  prettyMatchBody,
  validateMatchBody
} from '../utils/matchBody'
import {
  isTemplateRule,
  matchOrderPreview,
  shadowPreview
} from '../utils/rulePrecedence'
import {
  MAX_FAULT_HOLD_MS,
  MIN_FAULT_HOLD_MS,
  RESPONSE_PRESETS,
  describeFault,
  faultHoldMs,
  faultInjectionError,
  ipSpecError,
  responsePresetOf,
  responsePresetPatch,
  sequenceStepsError,
  stepFaultChoice,
  stepFaultPatch
} from '../utils/ruleFields'
import { envSwitchTarget } from '../utils/envRoute'
import {
  FAULT_SAMPLE_PATH,
  buildCurlCommand,
  buildFaultSampleRequest,
  faultBatchEnableConfirmText,
  faultEnableConfirmText,
  faultFromLog,
  faultSampleHint,
  faultSaveConfirmText,
  isFaultActive
} from '../utils/faultLog'
import {
  httpRuleFilterQuery,
  mergeHttpRuleFilterQuery,
  parseRuleId,
  readHttpRuleFilters,
  ruleBelongsToEnvironment,
  sameRuleQuery,
  withRuleIdQuery
} from '../utils/ruleQuery'
import { extractBatchNo } from '../utils/deepLink'
import { useJsonFormat } from '../composables/useJsonFormat'
import RuleTemplateManager from '../components/RuleTemplateManager.vue'
import RuleVersionPanel from '../components/RuleVersionPanel.vue'
import OpenApiImportDialog from '../components/OpenApiImportDialog.vue'
import HttpRuleDiagnosticsDialog from '../components/HttpRuleDiagnosticsDialog.vue'
import RuleImpactDialog from '../components/RuleImpactDialog.vue'
import ExpiryReminderDialog from '../components/ExpiryReminderDialog.vue'
import DuplicateRulesDialog from '../components/DuplicateRulesDialog.vue'
import ContractDriftDialog from '../components/ContractDriftDialog.vue'
import OpenApiCoverageDialog from '../components/OpenApiCoverageDialog.vue'
import OpenApiContractDialog from '../components/OpenApiContractDialog.vue'
import PlatformJumpLinks from '../components/PlatformJumpLinks.vue'
import HttpLogDetailPanel from '../components/HttpLogDetailPanel.vue'
import PageHeader from '../components/ui/PageHeader.vue'
import PtBadge from '../components/ui/PtBadge.vue'
import PtIcon from '../components/ui/PtIcon.vue'
import EditableTitle from '../components/ui/EditableTitle.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import ProductionMockAlert from '../components/ui/ProductionMockAlert.vue'
import EndpointCasesWorkbench from '../components/EndpointCasesWorkbench.vue'
import HitTrendDialog from '../components/HitTrendDialog.vue'
import BatchMockWizard from '../components/BatchMockWizard.vue'
import BatchConditionsDialog from '../components/BatchConditionsDialog.vue'
import BatchResponseDialog from '../components/BatchResponseDialog.vue'
import BatchUndoDialog from '../components/BatchUndoDialog.vue'
import {
  exactExceptionPrefix,
  exactExceptionPreview,
  isWildcardRulePath,
  singleRulePathError
} from '../utils/batchMock'

const store = useProjectStore()
const route = useRoute()
const router = useRouter()

const rules = ref([])
const environments = ref([])
const loading = ref(false)
const rulesError = ref('')
const recentLogsError = ref('')
const saving = ref(false)
const editorMode = ref('')
const createStep = ref(1)
const createSuccess = ref(null)
const viewMode = ref(false)
const pathTouched = ref(false)
const selectedRuleId = ref(null)
const editingId = ref(null)
const initialRuleFilters = readHttpRuleFilters(route.query)
const searchKeyword = ref(initialRuleFilters.searchKeyword)
const statusFilter = ref(initialRuleFilters.statusFilter)
const methodFilter = ref(initialRuleFilters.methodFilter)
const selectedRules = ref([])
const baseline = ref('')
const testing = ref(false)
const testResult = ref(null)
const testBody = ref('')
const expiryMode = ref('24h')
const conflicts = ref([])
const conflictVisible = ref(false)
const pendingSave = ref(null)
let handledFromLogId = null
const templates = ref([])
const templateId = ref(null)
const templateSaving = ref(false)
const templateManagerVisible = ref(false)
const cloneVisible = ref(false)
const cloneLoading = ref(false)
const cloneSource = ref(null)
const cloneForm = reactive({ name: '', path: '' })
const curlVisible = ref(false)
const curlText = ref('')
const curlError = ref('')
const openApiImportVisible = ref(false)
const batchMockVisible = ref(false)
const batchMockPrefillPrefix = ref('')
const batchConditionsVisible = ref(false)
const batchResponseVisible = ref(false)
// 最近一次已应用的批量改动（可回滚批次）：后端返回 undoBatchId 时才展示回滚入口。
const lastBatchUndo = ref(null)
const batchUndoVisible = ref(false)
const exactExceptionRule = ref(null)
const exporting = ref(false)
const diagnosticsVisible = ref(false)
const impactVisible = ref(false)
const impactRule = ref(null)
const expiryVisible = ref(false)
const duplicatesVisible = ref(false)
const contractDriftVisible = ref(false)
const coverageVisible = ref(false)
const contractVisible = ref(false)

const titleRef = ref(null)
const pathInputRef = ref(null)
const versionVisible = ref(false)
const contextLog = ref(null)
const savedBanner = ref(null)
const saveFailure = ref('')
const testRequest = ref(null)
const testLog = ref(null)
const advancedOpen = ref([])
const moreOpen = ref([])
const matchOpen = ref([])
const responseMoreOpen = ref([])
const errors = reactive({
  name: '',
  path: '',
  owner: '',
  environmentId: '',
  bodyMatchValue: '',
  matchBody: '',
  matchConditions: '',
  sourceIps: '',
  targetHost: '',
  responseBody: '',
  sequence: '',
  fault: ''
})
const sequenceState = ref(null)
const sequenceStateLoading = ref(false)

const form = reactive({
  name: '',
  path: '',
  owner: '',
  method: 'GET',
  bodyMatchType: 'NONE',
  bodyMatchValue: '',
  matchBodyText: '',
  sourceIps: '',
  targetHost: '',
  statusCode: 200,
  contentType: 'application/json',
  responseBody: '{\n  "ok": true\n}',
  responseSequence: null,
  delayMs: 0,
  faultInjection: null,
  priority: 0,
  enabled: true,
  environmentId: null
})
const headerRows = ref([])
const queryRows = ref([])
const responseHeaderRows = ref([])
const conditionRows = ref([])
const matchBodyRows = ref([])
const matchBodyAdvancedOpen = ref([])
const showConditionErrors = ref(false)

const conditionSources = [
  { value: 'HEADER', label: 'Header' },
  { value: 'QUERY', label: 'Query' },
  { value: 'BODY', label: 'Body' },
  { value: 'GRAPHQL_OPERATION', label: 'GraphQL 操作' }
]
const conditionOperators = [
  { value: 'equals', label: '等值' },
  { value: 'notEquals', label: '不等值' },
  { value: 'contains', label: '包含' },
  { value: 'regex', label: '正则' },
  { value: 'exists', label: '存在' },
  { value: 'notExists', label: '不存在' }
]
const conditionValueRequired = (operator) => !['exists', 'notExists'].includes(operator)

const jsonFormat = useJsonFormat()
const TOKEN_CHIPS = Object.freeze([
  '{{random.uuid}}',
  '{{random.int:1:100}}',
  '{{now}}',
  '{{seq}}',
  '{{request.method}}',
  '{{request.path}}',
  '{{request.header.X-Demo}}',
  '{{request.body}}'
])

/** 把占位符插入响应体光标位置（无光标时追加到末尾）。 */
async function insertToken(token) {
  const current = form.responseBody || ''
  const host = document.querySelector('[data-field="response-body"]')
  const area = host?.matches('textarea') ? host : host?.querySelector('textarea')
  let start = current.length
  let end = current.length
  if (area) {
    start = area.selectionStart ?? current.length
    end = area.selectionEnd ?? start
  }
  form.responseBody = current.slice(0, start) + token + current.slice(end)
  errors.responseBody = ''
  if (area) {
    await nextTick()
    area.focus()
    area.selectionStart = start + token.length
    area.selectionEnd = start + token.length
  }
}

const responseBodyJson = jsonFormat.bind(
  () => form.responseBody,
  (text) => { form.responseBody = text },
  '响应体'
)
const bodyMatchValueJson = jsonFormat.bind(
  () => form.bodyMatchValue,
  (text) => { form.bodyMatchValue = text },
  'Body 条件',
  () => form.bodyMatchType === 'JSON'
)
const testBodyJson = jsonFormat.bind(
  () => testBody.value,
  (text) => { testBody.value = text },
  '测试请求体'
)

const sequenceSteps = computed(() => form.responseSequence?.steps || [])
const sequenceEnabled = computed(() => sequenceSteps.value.length > 0)
const sequenceModeLabel = computed(() => {
  const mode = form.responseSequence?.mode
  if (mode === 'loop') return '循环'
  if (mode === 'random') return '加权随机'
  return '固定最后一步'
})
const sequenceError = computed(() => sequenceStepsError(form.responseSequence, form.contentType))
const sequenceRuntimeLabel = computed(() => {
  const state = sequenceState.value
  if (!state?.configured) return '尚未产生调用计数'
  if (state.mode === 'random' || form.responseSequence?.mode === 'random') {
    return `已调用 ${state.calls} 次 · 按权重随机抽取`
  }
  return `已调用 ${state.calls} 次 · 下一步第 ${state.nextStep} / ${state.steps} 步`
})
const sequenceWeightTotal = computed(() =>
  sequenceSteps.value.reduce((sum, step) => sum + sequenceStepWeight(step), 0))

function sequenceStepWeight(step) {
  const weight = Number(step?.weight)
  return Number.isFinite(weight) && weight >= 1 ? weight : 1
}

function sequenceWeightPercent(step) {
  const total = sequenceWeightTotal.value
  return total ? Math.round((sequenceStepWeight(step) / total) * 100) : 0
}

/**
 * 「正常 / 慢 N 秒 / 超时 / 断连」四个预设只是两个真实字段的可读视图：延迟仍写 `delayMs`，超时/断连写
 * `faultInjection`。当前选中项由表单反推，所以从列表、模板或导入打开一条规则时不需要额外同步。
 */
const responsePreset = computed(() => responsePresetOf(form.delayMs, form.faultInjection))
const faultText = computed(() => describeFault(form.faultInjection))
const faultError = computed(() => faultInjectionError(form.faultInjection))
const slowSeconds = computed({
  // 反推秒数时保留到 0.01s，这样从「更多设置」里填过 1200ms 这类非整秒延迟的规则不会被四舍五入改掉。
  get: () => Math.round((Number(form.delayMs) || 0) / 10) / 100,
  set: (value) => {
    const seconds = Number.isFinite(Number(value)) ? Number(value) : 0
    form.delayMs = Math.round(Math.max(0, Math.min(60, seconds)) * 1000)
  }
})
const timeoutHoldMs = computed({
  get: () => faultHoldMs(form.faultInjection),
  set: (value) => {
    const hold = Number.isFinite(Number(value)) ? Number(value) : 0
    form.faultInjection = {
      mode: 'timeout',
      holdMs: Math.max(MIN_FAULT_HOLD_MS, Math.min(MAX_FAULT_HOLD_MS, Math.round(hold)))
    }
  }
})

const faultPresetLabel = computed(() => {
  if (responsePreset.value === 'slow') return `慢 ${slowSeconds.value || 0} 秒`
  if (responsePreset.value === 'timeout') return `超时（挂起 ${timeoutHoldMs.value} ms）`
  if (responsePreset.value === 'reset') return '立即断连'
  return '正常返回'
})

function applyResponsePreset(preset) {
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止配置故障注入')
    return
  }
  // 选「慢 N 秒」时若还没设过延迟，给一个 3 秒的起点，否则点完又跳回「正常」。
  const patch = responsePresetPatch(preset, {
    seconds: slowSeconds.value || 3,
    holdMs: timeoutHoldMs.value
  })
  form.delayMs = patch.delayMs
  form.faultInjection = patch.faultInjection
  errors.fault = ''
}

function currentResponseAsStep() {
  let headers = null
  try {
    headers = buildResponseHeaders()
  } catch (error) {
    headers = null
  }
  return {
    statusCode: form.statusCode,
    contentType: form.contentType || 'application/json',
    responseBody: form.responseBody || '',
    responseHeaders: headers,
    delayMs: form.delayMs || 0,
    weight: 1
  }
}

function enableSequence() {
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止配置响应序列')
    return
  }
  form.responseSequence = {
    mode: 'last',
    steps: [currentResponseAsStep()]
  }
  sequenceState.value = null
  if (!responseMoreOpen.value.includes('sequence')) {
    responseMoreOpen.value = [...responseMoreOpen.value, 'sequence']
  }
}

function disableSequence() {
  form.responseSequence = null
  sequenceState.value = null
}

function addSequenceStep() {
  const source = sequenceSteps.value.at(-1) || currentResponseAsStep()
  form.responseSequence.steps.push({
    statusCode: source.statusCode ?? form.statusCode,
    contentType: source.contentType || form.contentType,
    responseBody: source.responseBody ?? form.responseBody,
    responseHeaders: source.responseHeaders ? { ...source.responseHeaders } : null,
    delayMs: source.delayMs ?? form.delayMs,
    weight: source.weight ?? 1,
    faultInjection: source.faultInjection ? { ...source.faultInjection } : null
  })
}

/** 单步故障：一次选择写回一个明确形态（跟随 = 删字段，其余 = 显式对象）。 */
function setStepFault(index, choice) {
  const step = form.responseSequence?.steps?.[index]
  if (!step) return
  step.faultInjection = stepFaultPatch(choice, { holdMs: faultHoldMs(step.faultInjection) })
}

function setStepFaultHold(index, value) {
  const step = form.responseSequence?.steps?.[index]
  if (!step) return
  step.faultInjection = stepFaultPatch('timeout', { holdMs: value })
}

function stepFaultTag(step) {
  const choice = stepFaultChoice(step)
  if (choice === 'none') return '故障 · 正常返回'
  if (choice === 'timeout') return `故障 · 超时 ${faultHoldMs(step.faultInjection)} ms`
  if (choice === 'reset') return '故障 · 断连'
  return ''
}

function removeSequenceStep(index) {
  const steps = form.responseSequence?.steps || []
  if (steps.length <= 1) {
    disableSequence()
    ElMessage.info('已移除最后的步骤，响应序列已关闭')
    return
  }
  steps.splice(index, 1)
}

function moveSequenceStep(index, delta) {
  const steps = form.responseSequence?.steps || []
  const target = index + delta
  if (target < 0 || target >= steps.length) return
  const [step] = steps.splice(index, 1)
  steps.splice(target, 0, step)
}

async function loadSequenceState(ruleId = editingId.value) {
  if (!ruleId || !form.responseSequence) {
    sequenceState.value = null
    return
  }
  sequenceStateLoading.value = true
  try {
    const { data } = await getHttpRuleSequenceState(ruleId)
    sequenceState.value = data
  } catch (error) {
    sequenceState.value = null
  } finally {
    sequenceStateLoading.value = false
  }
}

async function resetSequenceCounter() {
  if (!editingId.value || !form.responseSequence) return
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止操作响应序列')
    return
  }
  try {
    const { data } = await resetHttpRuleSequence(editingId.value)
    sequenceState.value = data
    ElMessage.success(form.responseSequence?.mode === 'random'
      ? '调用计数已清零，下一次请求重新按权重抽取'
      : '调用计数已清零，下一次请求从第 1 步开始')
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '重置调用计数失败')
  }
}

watch(
  () => form.responseSequence,
  () => { errors.sequence = '' },
  { deep: true }
)

watch(
  () => form.responseSequence?.mode,
  (mode) => {
    if (mode !== 'random') return
    for (const step of sequenceSteps.value) {
      if (step.weight == null) step.weight = 1
    }
  }
)

const project = computed(() => store.currentProject)
const currentEnvironment = computed(() => store.currentEnvironment)
const isProduction = computed(() => store.isProduction)
// The import writes into the active environment, so it needs EDIT there, not just project access.
const openApiImportDisabledReason = computed(() => {
  if (!project.value) return '请先选择项目'
  if (!currentEnvironment.value) return '请先选择环境'
  if (isProduction.value) return '生产环境禁止导入规则'
  const level = currentEnvironment.value.access
  if (level && !['MANAGE', 'EDIT'].includes(level)) return '当前环境没有编辑权限，无法导入'
  return ''
})
const canImportOpenApi = computed(() => openApiImportDisabledReason.value === '')
const batchMockDisabledReason = computed(() => {
  if (!project.value) return '请先选择项目'
  if (!currentEnvironment.value) return '请先选择环境'
  if (isProduction.value) return '生产环境禁止 Mock'
  const level = currentEnvironment.value.access
  if (level && !['MANAGE', 'EDIT'].includes(level)) return '当前环境没有编辑权限，无法批量 Mock'
  return ''
})
const canOpenBatchMock = computed(() => batchMockDisabledReason.value === '')
const exactExceptionPreviewText = computed(() => {
  if (!exactExceptionRule.value) return ''
  const current = form.path.trim() || exactExceptionPrefix(exactExceptionRule.value.path)
  return exactExceptionPreview(exactExceptionRule.value.path, current)
})
const pathInlineError = computed(() => {
  if (errors.path) return errors.path
  const raw = form.path.trim()
  if (!raw) return pathTouched.value ? '路径必填，例如 /pay' : ''
  const rootIssue = singleRulePathError(raw)
  return pathTouched.value && rootIssue ? rootIssue : ''
})
const statusLineTone = computed(() =>
  currentEnvironment.value && !currentEnvironment.value.isDefault ? 'is-warn' : ''
)
const entryBase = computed(() => mockBaseUrl(project.value?.code))
const httpTemplates = computed(() => templates.value.filter((item) => item.resourceType === 'HTTP'))
const currentRule = computed(() => rules.value.find((rule) => rule.id === editingId.value) || null)
const matchConditionCount = computed(() =>
  headerRows.value.filter((row) => row.name).length
  + queryRows.value.filter((row) => row.name).length
  + (form.bodyMatchType !== 'NONE' ? 1 : 0)
  + (form.matchBodyText.trim() ? 1 : 0)
  + conditionRows.value.filter((row) => row.field).length
  + (form.targetHost ? 1 : 0)
  + (form.sourceIps ? 1 : 0)
)
const previewQuery = computed(() => queryRows.value
  .filter((row) => row.name)
  .map((row) => `${encodeURIComponent(row.name)}=${encodeURIComponent(row.value ?? '')}`)
  .join('&'))
const previewUrl = computed(() => {
  if (!entryBase.value) return ''
  const path = concreteMockPath(form.path)
  return `${entryBase.value}${path === '/' ? '' : path}${previewQuery.value ? `?${previewQuery.value}` : ''}`
})
const previewMethod = computed(() => (form.method === 'ANY' ? 'GET' : form.method || 'GET'))
const previewBody = computed(() => {
  const text = form.responseBody || ''
  if ((form.contentType || '').includes('json') && !responseJsonError.value) {
    return prettyJson(text) || '（空响应体）'
  }
  return text || '（空响应体）'
})
const previewBytes = computed(() => new TextEncoder().encode(form.responseBody || '').length)
/** Matches the backend guard: larger bodies are rejected with HTTP 413 before any write. */
const RESPONSE_BODY_LIMIT_BYTES = 10 * 1024 * 1024
const responseBodyOverLimit = computed(() => previewBytes.value > RESPONSE_BODY_LIMIT_BYTES)
const previewHeaders = computed(() => {
  const rows = responseHeaderRows.value
    .filter((row) => row.name)
    .map((row) => `${row.name}: ${row.value || ''}`)
  if (form.contentType && !rows.some((line) => line.toLowerCase().startsWith('content-type:'))) {
    rows.unshift(`Content-Type: ${form.contentType}`)
  }
  if (form.delayMs > 0) rows.push(`（平台延迟 ${form.delayMs} ms 后返回）`)
  if (responsePreset.value === 'timeout') {
    rows.push(`（挂起 ${timeoutHoldMs.value} ms 后中断连接，X-Mock-Fault: timeout）`)
  } else if (responsePreset.value === 'reset') {
    rows.push('（立即中断连接，X-Mock-Fault: reset，响应体不会发出）')
  }
  return rows
})
const previewCurl = computed(() => buildCurlForForm())
const previewCollapsed = ref(false)
const listDrawerOpen = ref(false)
/**
 * 「按接口」shows the Case workbench, 「按规则」keeps the original rule list. The choice is a habit, not
 * data, so it is remembered per browser. A deep link that names a rule overrides it for that visit
 * only — the stored preference stays whatever the person picked.
 */
const RULES_VIEW_KEY = 'mock.httpRules.view'
const rulesView = ref(readStoredRulesView())

function readStoredRulesView() {
  try {
    return localStorage.getItem(RULES_VIEW_KEY) === 'rule' ? 'rule' : 'endpoint'
  } catch (error) {
    return 'endpoint'
  }
}

function setRulesView(view) {
  rulesView.value = view
  try {
    localStorage.setItem(RULES_VIEW_KEY, view)
  } catch (error) {
    /* storage unavailable */
  }
}
const selectionDismissed = ref(false)
const recentLogs = ref([])
const recentLoading = ref(false)
// Default to this rule: opening a rule should explain that rule, not the whole environment.
const recentOnlyRule = ref(true)
let recentLogsSeq = 0
const recentLogDetail = ref(null)
const recentLogDetailLoading = ref(false)
const recentLogDetailError = ref('')
let recentLogDetailSeq = 0
const activeRecentLogId = computed(() => parseRecentLogId(route.query.logId))
const testHeaderRows = ref([])
const cloneFromTemplate = ref(false)
const testBatchNo = computed(() => extractBatchNo({
  tradeBatch: testLog.value?.tradeBatch,
  headers: testRequest.value?.headers,
  responseHeaders: testResult.value?.headers,
  body: testLog.value?.requestBody || testRequest.value?.body || testLog.value?.responseSummary || testResult.value?.body
}))

const testMatched = computed(() => Boolean(testLog.value?.matched))
const testDiagnostics = computed(() => {
  if (!testLog.value?.diagnostics) return null
  try {
    return JSON.parse(testLog.value.diagnostics)
  } catch (error) {
    return null
  }
})
const testMissReasons = computed(() => {
  const candidates = testDiagnostics.value?.candidates || []
  const reasons = []
  for (const candidate of candidates) {
    for (const condition of candidate.failedConditions || []) {
      if (condition.message) reasons.push(condition.message)
    }
  }
  return [...new Set(reasons)].slice(0, 3)
})
const showSavedBanner = computed(() => Boolean(savedBanner.value) && !dirty.value)
const environmentRuleCount = computed(() => rules.value.filter((rule) =>
  !store.currentEnvironmentId || rule.environmentId === store.currentEnvironmentId).length)
const filteredRules = computed(() => {
  const environmentId = store.currentEnvironmentId
  const keyword = searchKeyword.value.trim().toLowerCase().replace(/^#/, '')
  return rules.value.filter((rule) => {
    if (environmentId && rule.environmentId !== environmentId) return false
    if (methodFilter.value !== 'all' && rule.method !== methodFilter.value) return false
    const template = isTemplateRule(rule)
    if (statusFilter.value === 'template' && !template) return false
    if (statusFilter.value === 'expired' && !isExpired(rule)) return false
    if (statusFilter.value === 'enabled' && (template || !rule.enabled || isExpired(rule))) return false
    if (statusFilter.value === 'disabled' && (template || rule.enabled || isExpired(rule))) return false
    if (!keyword) return true
    // "#147" and "147" both find the rule by ID, in addition to name/path/method.
    return `${rule.id} ${rule.name || ''} ${rule.path || ''} ${rule.method || ''}`
      .toLowerCase().includes(keyword)
  })
})
const groupedRules = computed(() => {
  const groups = [
    { key: 'enabled', label: '生效中', hint: '', rules: [] },
    { key: 'disabled', label: '已停用', hint: '', rules: [] },
    { key: 'templates', label: '模板', hint: '模板不参与命中；从模板生成生效规则后才会响应流量', rules: [] },
    { key: 'expired', label: '已过期', hint: '', rules: [] }
  ]
  for (const rule of filteredRules.value) {
    const group = isExpired(rule)
      ? groups[3]
      : isTemplateRule(rule)
        ? groups[2]
        : rule.enabled ? groups[0] : groups[1]
    group.rules.push(rule)
  }
  return groups.filter((group) => group.rules.length)
})

const HTTP_RULE_FILTER_DEBOUNCE_MS = 300
let ruleFilterTimer = null
let lastRouteFilterKey = ''

function collectRuleFilters() {
  return {
    searchKeyword: searchKeyword.value,
    statusFilter: statusFilter.value,
    methodFilter: methodFilter.value
  }
}

function ruleFiltersSignature(filters) {
  return JSON.stringify(httpRuleFilterQuery(filters))
}

function routeRuleFilterSignature() {
  return ruleFiltersSignature(readHttpRuleFilters(route.query))
}

function querySignature(query) {
  const keys = Object.keys(query || {}).sort()
  return JSON.stringify(keys.map((key) => [key, query[key]]))
}

function clearRuleFilterTimer() {
  if (ruleFilterTimer) {
    clearTimeout(ruleFilterTimer)
    ruleFilterTimer = null
  }
}

lastRouteFilterKey = routeRuleFilterSignature()

// Address bar is the source of truth: refresh, shared links and back/forward restore the filters.
watch(
  routeRuleFilterSignature,
  (nextKey) => {
    if (nextKey === lastRouteFilterKey) return
    lastRouteFilterKey = nextKey
    const parsed = readHttpRuleFilters(route.query)
    searchKeyword.value = parsed.searchKeyword
    statusFilter.value = parsed.statusFilter
    methodFilter.value = parsed.methodFilter
  }
)

watch(
  () => ruleFiltersSignature(collectRuleFilters()),
  (key) => {
    if (key === lastRouteFilterKey) return
    clearRuleFilterTimer()
    ruleFilterTimer = setTimeout(() => {
      ruleFilterTimer = null
      if (ruleFiltersSignature(collectRuleFilters()) === lastRouteFilterKey) return
      applyFiltersNow()
    }, HTTP_RULE_FILTER_DEBOUNCE_MS)
  }
)

onBeforeUnmount(clearRuleFilterTimer)

async function applyFiltersNow() {
  clearRuleFilterTimer()
  const filters = collectRuleFilters()
  const nextQuery = mergeHttpRuleFilterQuery(route.query, filters)
  const nextKey = ruleFiltersSignature(filters)
  if (querySignature(route.query) === querySignature(nextQuery)) {
    lastRouteFilterKey = nextKey
    return
  }
  await router.push({ path: route.path, query: nextQuery, hash: route.hash })
}

async function clearRuleFilters() {
  searchKeyword.value = ''
  statusFilter.value = 'all'
  methodFilter.value = 'all'
  await applyFiltersNow()
}

async function copyRuleFilterLink() {
  const query = mergeHttpRuleFilterQuery(route.query, collectRuleFilters())
  const href = router.resolve({ path: route.path, query, hash: route.hash }).href
  const url = `${window.location.origin}${href}`
  try {
    await navigator.clipboard.writeText(url)
    ElMessage.success('筛选链接已复制，刷新或分享可恢复当前条件')
  } catch (error) {
    ElMessage.info(url)
  }
}

const hasActiveRuleFilters = computed(
  () => Object.keys(httpRuleFilterQuery(collectRuleFilters())).length > 0
)
const formCandidate = computed(() => ({
  id: editingId.value,
  name: form.name,
  method: form.method,
  path: form.path,
  targetHost: form.targetHost,
  priority: form.priority,
  environmentId: form.environmentId
}))
const previewShadows = computed(() =>
  form.path ? shadowPreview(formCandidate.value, rules.value) : []
)
const matchOrder = computed(() =>
  form.path ? matchOrderPreview(formCandidate.value, rules.value) : []
)
const emptyEnvironmentSuggestion = computed(() => {
  const currentId = store.currentEnvironmentId
  if (!currentId) return null
  if (rules.value.some((rule) => rule.environmentId === currentId)) return null
  const candidates = environments.value
    .filter((environment) => environment.id !== currentId && !environment.production)
    .map((environment) => ({
      environment,
      count: rules.value.filter((rule) => rule.environmentId === environment.id).length
    }))
    .filter((item) => item.count > 0)
  if (!candidates.length) return null
  return candidates.find((item) => item.environment.code === 'dev') || candidates[0]
})
function switchToSuggestedEnvironment() {
  const suggestion = emptyEnvironmentSuggestion.value
  if (!suggestion || !project.value) return
  store.selectEnvironment(suggestion.environment.id)
  // The store only remembers the choice; rewrite the shareable URL so a refresh does not fall
  // back to the environment encoded in the address bar.
  const target = envSwitchTarget(route, project.value.code, suggestion.environment.code)
  if (target) router.replace(target)
  ElMessage.success(`已切到 ${suggestion.environment.name}（${suggestion.environment.code}）`)
}

/**
 * 空态「一键造超时/断连样例」：只往当前项目当前环境新增 1 条明确标注可删的样例规则，
 * 绝不触碰已有规则（含 DEMO 种子）。建好后出现提示条，提供试跑 curl 与一键删除；
 * 规则一旦被删（哪怕从列表删），提示条自动消失。
 */
const faultSampleNotice = ref(null)
const faultSampleBusy = ref(false)
const faultSampleAlive = computed(() => {
  const notice = faultSampleNotice.value
  if (!notice?.id) return null
  return rules.value.find((rule) => rule.id === notice.id) ? notice : null
})
const faultSampleUrl = computed(() => {
  if (!project.value?.code) return ''
  return `${mockBaseUrl(project.value.code)}${FAULT_SAMPLE_PATH}`
})

async function createFaultSample() {
  if (!project.value || isProduction.value || faultSampleBusy.value) return
  let mode = 'reset'
  const scope = `当前项目「${project.value.name}」的「${envCode(store.currentEnvironmentId) || '当前'}」环境`
  try {
    await ElMessageBox.confirm(
      `将向${scope}新建 1 条启用中的样例规则 <code class="mono">${FAULT_SAMPLE_PATH}</code>，`
        + '只新增、不改动任何已有规则。命中它的请求将收不到响应体，用来体验故障注入。选一种效果：',
      '一键造一条超时 / 断连样例',
      {
        type: 'warning',
        confirmButtonText: '断连（立即中断）',
        cancelButtonText: '超时（挂起后中断）',
        distinguishCancelAndClose: true,
        dangerouslyUseHTMLString: true
      }
    )
  } catch (action) {
    if (action === 'close') return
    mode = 'timeout'
  }
  faultSampleBusy.value = true
  try {
    const response = await createHttpRule(store.currentId, buildFaultSampleRequest({
      environmentId: store.currentEnvironmentId,
      mode
    }))
    await loadRules()
    faultSampleNotice.value = { id: response.data?.id || null, mode, url: faultSampleUrl.value }
    ElMessage.success(faultSampleHint(response.data?.faultInjection || { mode }, FAULT_SAMPLE_PATH))
  } catch (error) {
    ElMessage.error(error?.response?.data?.message || '样例创建失败，请重试或手动新建规则')
  } finally {
    faultSampleBusy.value = false
  }
}

async function copyFaultSampleCurl() {
  if (!faultSampleUrl.value) return
  const command = buildCurlCommand({
    method: 'GET',
    url: faultSampleUrl.value,
    headersText: `X-Mock-Env: ${envCode(store.currentEnvironmentId) || 'dev'}`
  })
  try {
    await navigator.clipboard.writeText(command)
    ElMessage.success('curl 已复制，终端里跑一下就能看到收不到响应体')
  } catch (error) {
    ElMessage.warning('复制失败，请手动复制样例地址')
  }
}

async function removeFaultSample() {
  const notice = faultSampleAlive.value || faultSampleNotice.value
  if (notice?.id) {
    if (!(await confirmAction('删除这条故障样例规则？删除后该路径恢复未命中（404）。', '删除故障样例', { type: 'warning' }))) return
    try {
      await deleteHttpRule(notice.id)
    } catch (error) {
      ElMessage.error(error?.response?.data?.message || '删除失败，请到规则列表重试')
      return
    }
  }
  faultSampleNotice.value = null
  await loadRules()
  ElMessage.success('故障样例已删除，环境已恢复干净')
}
const allSelected = computed(
  () => filteredRules.value.length > 0
    && filteredRules.value.every((rule) => selectedRules.value.some((item) => item.id === rule.id))
)
const partiallySelected = computed(
  () => selectedRules.value.length > 0 && !allSelected.value
)
const editorTitle = computed(() =>
  editorMode.value === 'create' ? '新建 HTTP 规则' : (currentRule.value?.name || '规则详情')
)
const hasMatchConditions = computed(
  () => headerRows.value.some((row) => row.name)
    || queryRows.value.some((row) => row.name)
    || form.bodyMatchType !== 'NONE'
    || Boolean(form.matchBodyText.trim())
    || conditionRows.value.some((row) => row.field)
)
const editorSubtitle = computed(() => {
  if (!editorMode.value) return ''
  const parts = []
  if (currentEnvironment.value) parts.push(`${currentEnvironment.value.name} (${currentEnvironment.value.code})`)
  if (entryBase.value) parts.push(`入口 ${entryBase.value}/**`)
  if (form.targetHost) parts.push(`出站目标 ${form.targetHost}`)
  return parts.join(' · ')
})

const isCreateMode = computed(() => editorMode.value === 'create')
const isCreateSuccess = computed(() => Boolean(createSuccess.value))
const isRuleView = computed(() =>
  editorMode.value === 'edit' && viewMode.value && !createSuccess.value)
const isConclusionView = computed(() =>
  editorMode.value === 'edit' && (viewMode.value || Boolean(createSuccess.value)))
const ruleStateBadge = computed(() => {
  if (createSuccess.value) return { tone: 'ok', label: '已生效' }
  const rule = currentRule.value
  if (!rule) return { tone: 'neutral', label: '草稿' }
  if (isExpired(rule)) return { tone: 'danger', label: '已过期' }
  if (!rule.enabled) return { tone: 'neutral', label: '已停用' }
  return { tone: 'ok', label: '生效中' }
})
const lastHitLabel = computed(() => {
  if (recentLoading.value) return '读取中…'
  const log = recentLogs.value[0]
  if (!log) return '暂无调用'
  return `${formatClock(log.createdAt)} ${log.matched ? '命中' : '未命中'}`
})
const viewConditionChips = computed(() => {
  const chips = []
  for (const row of headerRows.value) {
    if (row.name) chips.push(`Header ${row.name}: ${row.value || '*'}`)
  }
  for (const row of queryRows.value) {
    if (row.name) chips.push(`Query ${row.name}=${row.value || '*'}`)
  }
  if (form.bodyMatchType !== 'NONE') chips.push(`Body ${form.bodyMatchType}`)
  if (form.matchBodyText.trim()) {
    try {
      const parsed = JSON.parse(form.matchBodyText)
      chips.push(`Body 字段 ${Array.isArray(parsed) ? parsed.length : 1} 条`)
    } catch (error) {
      chips.push('Body 字段条件')
    }
  }
  for (const row of conditionRows.value) {
    if (row.field) chips.push(`${row.source} ${row.field} ${row.operator}`)
  }
  if (form.targetHost) chips.push(`出站 ${form.targetHost}`)
  if (form.sourceIps) chips.push(`来源 ${form.sourceIps}`)
  return chips
})
const submitBlockedReason = computed(() => {
  if (!form.path.trim()) return '缺少路径：先填写 /pay 这类入口路径，才能保存并试跑。'
  const rootPathIssue = singleRulePathError(form.path)
  if (rootPathIssue) return `路径不合法：${rootPathIssue}`
  if (!form.environmentId) return '先选择规则所属环境，再保存并试跑。'
  if (responseJsonError.value) return '响应体 JSON 有误，先回到第 2 步修正。'
  if (responseBodyOverLimit.value) return '响应体超过 10MB，先精简后再保存。'
  if (sequenceError.value) return '响应序列配置有误，先回到第 2 步修正。'
  return ''
})
const canSubmit = computed(() => !submitBlockedReason.value)

const returnTo = computed(() => {
  const value = route.query.returnTo
  return typeof value === 'string' && value.startsWith('/') ? value : ''
})

const placeholderCurl = computed(() => {
  if (!entryBase.value) return ''
  const env = store.currentEnvironmentCode || 'dev'
  return `curl -X GET '${entryBase.value}/api/example' \\\n  -H 'X-Mock-Env: ${env}'`
})

watch(
  () => [store.currentId, store.currentEnvironmentId],
  async ([id, environmentId]) => {
    rules.value = []
    editorMode.value = ''
    createStep.value = 1
    createSuccess.value = null
    viewMode.value = false
    editingId.value = null
    selectedRuleId.value = null
    selectedRules.value = []
    selectionDismissed.value = false
    testResult.value = null
    if (!id) return
    if (!environments.value.length || environments.value.some((env) => env.id === environmentId) === false) {
      const { data } = await listEnvironments(id)
      environments.value = data
    }
    await loadRules()
    await loadRecentLogs()
    // Any link that points at one rule (or at a create/curl/import flow) belongs to the rule editor.
    const query = route.query
    if (query.id || query.editRuleId || query.new || query.curl || query.import || query.fromLogId) {
      rulesView.value = 'rule'
    }
    const fromLogId = Number(route.query.fromLogId)
    if (fromLogId) {
      await openFromLog(fromLogId)
      return
    }
    if (route.query.import === '1') {
      openOpenApiImport()
      return
    }
    if (route.query.curl === '1') {
      await startFromCurl()
      return
    }
    if (route.query.new === '1') {
      await openCreateFromQuery()
      return
    }
    const editRuleId = Number(route.query.editRuleId)
    if (editRuleId) {
      const rule = rules.value.find((item) => item.id === editRuleId)
      if (rule) openEdit(rule, { editing: true })
    }
    let missingRuleId = false
    if (!editorMode.value) {
      const rawId = route.query.id
      const requestedRuleId = parseRuleId(rawId)
      if (requestedRuleId) {
        const rule = ruleForCurrentEnvironment(requestedRuleId)
        if (rule) {
          openEdit(rule)
        } else {
          missingRuleId = true
          ElMessage.warning(`规则 #${requestedRuleId} 不存在或不在当前环境`)
        }
      } else if (rawId !== undefined && rawId !== null && String(rawId).trim() !== '') {
        missingRuleId = true
        ElMessage.warning('规则不存在')
      }
    }
    if (missingRuleId) {
      await syncRuleIdToUrl(null)
    }
  },
  { immediate: true }
)

watch(
  () => route.query.id,
  async (value) => {
    if (value === undefined || value === null || value === '') return
    const id = parseRuleId(value)
    if (!id) {
      ElMessage.warning('规则不存在')
      await syncRuleIdToUrl(null)
      return
    }
    if (editorMode.value === 'edit' && editingId.value === id) return
    if (!(await confirmDiscard())) {
      const currentId = editingId.value || selectedRuleId.value
      if (currentId) await syncRuleIdToUrl(currentId)
      else await syncRuleIdToUrl(null)
      return
    }
    const rule = ruleForCurrentEnvironment(id)
    if (!rule) {
      ElMessage.warning(`规则 #${id} 不存在或不在当前环境`)
      await syncRuleIdToUrl(null)
      return
    }
    openEdit(rule, { syncUrl: false })
  }
)

watch(
  () => route.query.fromLogId,
  (value) => {
    const id = Number(value)
    if (id) openFromLog(id)
    else handledFromLogId = null
  }
)

watch(
  () => route.query.editRuleId,
  async (value) => {
    const id = Number(value)
    if (!id) return
    if (!(await confirmDiscard())) return
    const rule = rules.value.find((item) => item.id === id)
    if (rule) openEdit(rule, { editing: true })
  }
)

watch(
  () => route.query.new,
  async (value) => {
    if (value === '1') await openCreateFromQuery()
  }
)

const dirty = computed(
  () => Boolean(editorMode.value) && JSON.stringify(snapshot()) !== baseline.value
)

function snapshot() {
  return {
    form: { ...form },
    expiryMode: expiryMode.value,
    headerRows: headerRows.value,
    queryRows: queryRows.value,
    responseHeaderRows: responseHeaderRows.value
  }
}

function markClean() {
  baseline.value = JSON.stringify(snapshot())
}

async function confirmDiscard() {
  if (!dirty.value) return true
  try {
    await ElMessageBox.confirm(
      '当前规则有未保存的修改，切换后将丢失这些内容。',
      '未保存的修改',
      {
        type: 'warning',
        confirmButtonText: '放弃修改',
        cancelButtonText: '继续编辑'
      }
    )
    return true
  } catch (error) {
    return false
  }
}

onBeforeRouteLeave(async () => confirmDiscard())

async function clearQueryKeys(keys) {
  const query = { ...route.query }
  for (const key of keys) delete query[key]
  if (!sameRuleQuery(query, route.query)) {
    await router.replace({ query, hash: route.hash })
  }
}

function syncRuleIdToUrl(ruleId, options = {}) {
  const next = withRuleIdQuery(route.query, ruleId, options)
  if (sameRuleQuery(route.query, next)) return Promise.resolve()
  return router.replace({ query: next, hash: route.hash }).catch(() => {})
}

function ruleForCurrentEnvironment(id) {
  const rule = rules.value.find((item) => item.id === id)
  if (!rule) return null
  return ruleBelongsToEnvironment(rule, store.currentEnvironmentId) ? rule : null
}

async function openCreateFromQuery() {
  if (!(await openCreate())) {
    await clearQueryKeys(['new', 'method', 'path', 'fromLogId', 'templateId'])
    return
  }
  const templateIdFromQuery = Number(route.query.templateId)
  if (templateIdFromQuery) {
    if (!templates.value.length) await loadTemplates()
    applyTemplate(templateIdFromQuery)
  } else {
    const method = String(route.query.method || 'GET').toUpperCase()
    const path = typeof route.query.path === 'string' ? route.query.path : ''
    if (method) form.method = method
    if (path) form.path = path
    if (method || path) form.name = ''
  }
  markClean()
  await clearQueryKeys(['new', 'method', 'path', 'fromLogId', 'templateId'])
}

function envName(id) {
  return environments.value.find((environment) => environment.id === id)?.name || '-'
}

function envCode(id) {
  return environments.value.find((environment) => environment.id === id)?.code || ''
}

async function loadRules() {
  if (!store.currentId) return
  loading.value = true
  rulesError.value = ''
  try {
    const { data } = await listHttpRules(store.currentId)
    rules.value = data
  } catch (error) {
    rules.value = []
    rulesError.value = error?.response?.data?.message || error?.message || '规则加载失败'
  } finally {
    loading.value = false
  }
}

async function loadRecentLogs() {
  if (!store.currentId) {
    recentLogs.value = []
    return
  }
  const seq = ++recentLogsSeq
  recentLoading.value = true
  recentLogsError.value = ''
  try {
    const ruleId = recentOnlyRule.value && editingId.value ? editingId.value : undefined
    const { data } = await listLogs(store.currentId, {
      type: 'HTTP',
      environment: store.currentEnvironmentCode,
      ...(ruleId ? { ruleId } : {}),
      page: 0,
      size: 20
    })
    if (seq !== recentLogsSeq) return
    let content = data.content || []
    const wantedId = activeRecentLogId.value
    if (ruleId && wantedId && !content.some((item) => String(item.id) === String(wantedId))) {
      const { data: allData } = await listLogs(store.currentId, {
        type: 'HTTP',
        environment: store.currentEnvironmentCode,
        page: 0,
        size: 20
      })
      if (seq !== recentLogsSeq) return
      const allContent = allData.content || []
      if (allContent.some((item) => String(item.id) === String(wantedId))) {
        content = allContent
        recentOnlyRule.value = false
      }
    }
    recentLogs.value = content
  } catch (error) {
    if (seq === recentLogsSeq) {
      recentLogs.value = []
      recentLogsError.value = error?.response?.data?.message || error?.message || '调用记录加载失败'
    }
  } finally {
    if (seq === recentLogsSeq) recentLoading.value = false
  }
}

function parseRecentLogId(value) {
  const text = Array.isArray(value) ? value[0] : value
  const raw = String(text || '').trim()
  if (!/^\d+$/.test(raw)) return null
  const id = Number(raw)
  return Number.isSafeInteger(id) && id > 0 ? id : null
}

function logStatusCode(log) {
  const fault = faultFromLog(log)
  if (fault) return fault.label
  const match = String(log?.responseSummary || '').trim().match(/^(\d{3})\b/)
  return match ? match[1] : ''
}

function logStatusClass(log) {
  if (faultFromLog(log)) return 'is-error'
  const code = Number(logStatusCode(log))
  if (!code) return ''
  if (code >= 500) return 'is-error'
  if (code >= 400) return 'is-warn'
  return 'is-ok'
}

function openRecentLog(log) {
  if (!log?.id) return
  if (String(route.query.logId || '') === String(log.id)) {
    if (!recentLogDetail.value && !recentLogDetailLoading.value) loadRecentLogDetail(log.id)
    return
  }
  router.push({
    query: { ...route.query, logId: String(log.id) },
    hash: route.hash
  }).catch(() => {})
}

function closeRecentLog() {
  if (route.query.logId === undefined) return
  const query = { ...route.query }
  delete query.logId
  recentLogDetailSeq += 1
  recentLogDetail.value = null
  recentLogDetailError.value = ''
  recentLogDetailLoading.value = false
  router.replace({ query, hash: route.hash }).catch(() => {})
}

async function loadRecentLogDetail(id) {
  if (!id || !store.currentId) return
  const seq = ++recentLogDetailSeq
  recentLogDetailLoading.value = true
  recentLogDetailError.value = ''
  const summary = recentLogs.value.find((item) => String(item.id) === String(id)) || null
  recentLogDetail.value = summary
  try {
    const { data } = await getLog(store.currentId, id)
    if (seq !== recentLogDetailSeq) return
    if (data) recentLogDetail.value = data
  } catch (error) {
    if (seq !== recentLogDetailSeq) return
    if (!summary) {
      recentLogDetail.value = null
      recentLogDetailError.value = error?.response?.data?.message || error?.message || '调用记录详情加载失败'
    } else {
      recentLogDetailError.value = '完整详情加载失败，当前显示列表摘要'
    }
  } finally {
    if (seq === recentLogDetailSeq) recentLogDetailLoading.value = false
  }
}

function retryRecentLogDetail() {
  if (activeRecentLogId.value) loadRecentLogDetail(activeRecentLogId.value)
}

watch(
  [activeRecentLogId, () => store.currentId],
  async ([id, projectId]) => {
    if (!id || !projectId) {
      recentLogDetailSeq += 1
      recentLogDetail.value = null
      recentLogDetailError.value = ''
      recentLogDetailLoading.value = false
      return
    }
    await loadRecentLogDetail(id)
  },
  { immediate: true }
)

function onRecentLogKeydown(event) {
  if (!activeRecentLogId.value) return
  if (event.defaultPrevented || event.metaKey || event.ctrlKey || event.altKey) return
  const target = event.target
  if (target instanceof Element
    && target.closest('.el-overlay, .el-dialog, .el-message-box, .el-drawer, .el-popper')) {
    return
  }
  const tag = String(target?.tagName || '').toLowerCase()
  if (target?.isContentEditable || ['input', 'textarea', 'select'].includes(tag)) return
  if (event.key === 'Escape') {
    event.preventDefault()
    closeRecentLog()
    return
  }
  if (event.key !== 'ArrowDown' && event.key !== 'ArrowUp') return
  if (!recentLogs.value.length) return
  const currentIndex = recentLogs.value.findIndex(
    (item) => String(item.id) === String(activeRecentLogId.value)
  )
  const delta = event.key === 'ArrowDown' ? 1 : -1
  let nextIndex = currentIndex < 0
    ? (delta > 0 ? 0 : recentLogs.value.length - 1)
    : currentIndex + delta
  nextIndex = Math.min(recentLogs.value.length - 1, Math.max(0, nextIndex))
  const next = recentLogs.value[nextIndex]
  if (next && String(next.id) !== String(activeRecentLogId.value)) {
    event.preventDefault()
    openRecentLog(next)
  }
}

function onEditorEscape(event) {
  if (event.key !== 'Escape' || event.defaultPrevented) return
  if (!editorMode.value || activeRecentLogId.value) return
  if (document.querySelector('.el-message-box, .el-overlay-dialog, .el-drawer')) return
  event.preventDefault()
  dismissEditor()
}

onMounted(() => window.addEventListener('keydown', onRecentLogKeydown))
onBeforeUnmount(() => window.removeEventListener('keydown', onRecentLogKeydown))

watch(
  activeRecentLogId,
  async (id) => {
    if (!id) return
    await nextTick()
    const panel = document.querySelector('.log-detail-panel')
    if (!panel) return
    const rect = panel.getBoundingClientRect()
    if (rect.top < 72) window.scrollBy({ top: rect.top - 80 })
  },
  { flush: 'post' }
)

watch(
  () => editingId.value,
  () => {
    if (recentOnlyRule.value) loadRecentLogs()
  }
)

function lastRuleStorageKey() {
  if (!store.currentId || !store.currentEnvironmentId) return ''
  return `mock.http.lastRule.${store.currentId}.${store.currentEnvironmentId}`
}

function rememberRule(rule) {
  if (!rule?.id) return
  const key = lastRuleStorageKey()
  if (!key) return
  try {
    localStorage.setItem(key, String(rule.id))
  } catch (error) {
    /* storage unavailable */
  }
}

function scopedRules() {
  return rules.value.filter((rule) => !store.currentEnvironmentId || rule.environmentId === store.currentEnvironmentId)
}

function autoSelectRule() {
  if (editorMode.value || selectionDismissed.value || !rules.value.length) return
  const scoped = scopedRules()
  const pool = scoped.length ? scoped : rules.value
  let remembered = null
  try {
    remembered = Number(localStorage.getItem(lastRuleStorageKey()))
  } catch (error) {
    remembered = null
  }
  const rememberedRule = remembered ? pool.find((rule) => rule.id === remembered) : null
  if (rememberedRule) {
    openEdit(rememberedRule)
    return
  }
  const latestTime = (rule) => new Date(rule.updatedAt || rule.createdAt || 0).getTime()
  const preferred = pool
    .filter((rule) => rule.enabled && !isExpired(rule))
    .sort((a, b) => latestTime(b) - latestTime(a))[0]
  const fallback = pool.slice().sort((a, b) => latestTime(b) - latestTime(a))[0]
  const target = preferred || fallback
  if (target) openEdit(target)
}

async function dismissEditor() {
  if (!(await confirmDiscard())) return
  selectionDismissed.value = true
  editorMode.value = ''
  createStep.value = 1
  createSuccess.value = null
  viewMode.value = false
  editingId.value = null
  selectedRuleId.value = null
  savedBanner.value = null
  testResult.value = null
  testRequest.value = null
  testLog.value = null
  contextLog.value = null
  clearErrors()
  await syncRuleIdToUrl(null, { dropEditRuleId: true })
}

function rowsFromJson(json) {
  if (!json) return []
  try {
    const parsed = typeof json === 'string' ? JSON.parse(json) : json
    if (!parsed || Array.isArray(parsed) || typeof parsed !== 'object') return []
    return Object.entries(parsed).map(([name, value]) => ({ name, value: value ?? '' }))
  } catch (error) {
    return []
  }
}

/** Load stored matchBody JSON into the editable field/operator/value rows. */
function setMatchBody(value) {
  form.matchBodyText = prettyMatchBody(value)
  matchBodyRows.value = matchBodyRowsFromValue(form.matchBodyText)
  // Legacy rules already use this field: show it instead of hiding configured conditions.
  if (matchBodyRows.value.length) matchBodyAdvancedOpen.value = ['matchBody']
}

function syncMatchBodyText() {
  form.matchBodyText = matchBodyTextFromRows(matchBodyRows.value)
  errors.matchBody = ''
}

/** Advanced JSON text and the field table stay in sync; invalid text stays editable for fixing. */
function onMatchBodyTextInput() {
  errors.matchBody = ''
  if (validateMatchBody(form.matchBodyText)) return
  matchBodyRows.value = matchBodyRowsFromValue(form.matchBodyText)
}

function addMatchBodyRow() {
  matchBodyRows.value.push({
    key: `mb-new-${Date.now()}-${matchBodyRows.value.length}`,
    path: '',
    operator: 'equals',
    valueText: '',
    valueType: 'auto'
  })
  syncMatchBodyText()
}

function removeMatchBodyRow(index) {
  matchBodyRows.value.splice(index, 1)
  syncMatchBodyText()
}

function changeMatchBodyOperator(row) {
  if (row.operator === 'exists') {
    row.valueType = 'boolean'
    row.omitValue = false
    if (row.valueText !== 'true' && row.valueText !== 'false') row.valueText = 'true'
  } else if (row.valueType === 'boolean') {
    row.valueType = 'auto'
    row.omitValue = false
    if (row.valueText === 'true' || row.valueText === 'false') row.valueText = ''
  }
  syncMatchBodyText()
}

function matchBodyRowProblem(row) {
  return matchBodyRowError(row)
}

function jsonFromRows(rows, label) {
  const result = {}
  for (const row of rows) {
    const name = (row.name || '').trim()
    if (!name) {
      if ((row.value || '').trim()) throw new Error(`${label}名称不能为空`)
      continue
    }
    result[name] = row.value ?? ''
  }
  return result
}

function responseHeaderRowsOf(rule) {
  const headers = rule.responseHeaders || {}
  const rows = []
  for (const [name, values] of Object.entries(headers)) {
    const list = Array.isArray(values) ? values : [values]
    for (const value of list) rows.push({ name, value: value ?? '' })
  }
  return rows
}

function addRow(rows) {
  rows.push({ name: '', value: '' })
}

function removeRow(rows, index) {
  rows.splice(index, 1)
}

function addConditionRow() {
  conditionRows.value.push({ source: 'HEADER', field: '', operator: 'equals', value: '' })
}

function removeConditionRow(index) {
  conditionRows.value.splice(index, 1)
}

/** Editor rows <- stored conditions. Values stay text; the backend compares scalars by text. */
function conditionRowsFromJson(json) {
  const list = Array.isArray(json) ? json : []
  return list
    .filter((item) => item && typeof item === 'object')
    .map((item) => {
      const operator = conditionOperators.some((option) => option.value === item.operator)
        ? item.operator : 'equals'
      const raw = item.value
      const text = raw == null ? ''
        : (typeof raw === 'object' ? JSON.stringify(raw) : String(raw))
      return {
        source: conditionSources.some((option) => option.value === item.source)
          ? item.source : 'HEADER',
        field: item.field || '',
        operator,
        value: text
      }
    })
}

function conditionRowsPayload() {
  if (!conditionRows.value.length) return null
  return conditionRows.value.map((row) => ({
    source: row.source || 'HEADER',
    field: row.source === 'GRAPHQL_OPERATION' ? null : (row.field || '').trim(),
    operator: row.operator || 'equals',
    value: conditionValueRequired(row.operator || 'equals') ? (row.value ?? '') : null
  }))
}

const CONDITION_PATH_ATOM = String.raw`(?:[A-Za-z0-9_$-]+|\[\d+\]|\['[^']+'\]|\["[^"]+"\])`

/** Client mirror of the backend JSONPath subset so users see problems before saving. */
function conditionPathError(raw) {
  const text = (raw || '').trim()
  if (!text) return '请填写字段名'
  if (/\s/.test(text)) return '字段路径不能包含空白字符'
  if (text.includes('..')) return "字段路径不支持递归取值（'..'）"
  if (text.includes('*')) return '字段路径不支持通配符'
  const pattern = new RegExp(
    `^\\$?\\.?${CONDITION_PATH_ATOM}(?:\\.${CONDITION_PATH_ATOM}|\\[\\d+\\]|\\['[^']+'\\]|\\["[^"]+"\\])*$`
  )
  if (!pattern.test(text)) {
    return "字段路径不合法，示例：$.order.amount、items[0].sku、$['a.b']"
  }
  return ''
}

function conditionRowError(row) {
  if (!row) return '条件不能为空'
  if (row.source === 'GRAPHQL_OPERATION') {
    // 操作名来自请求本身（operationName 字段或 query 文本），无需填字段名。
    return conditionOperatorError(row)
  }
  const field = (row.field || '').trim()
  if (!field) return '请填写字段名'
  if (row.source === 'BODY') {
    const pathError = conditionPathError(field)
    if (pathError) return pathError
  } else if (/\s/.test(field)) {
    return '字段名不能包含空白字符'
  }
  return conditionOperatorError(row)
}

function conditionOperatorError(row) {
  const operator = row.operator || 'equals'
  if (operator === 'regex') {
    const value = row.value ?? ''
    if (!String(value).trim()) return '正则条件需要填写表达式'
    if (String(value).length > 512) return '正则表达式最多 512 个字符'
    try {
      new RegExp(String(value))
    } catch (error) {
      return `正则表达式不合法：${error.message}`
    }
  }
  return ''
}

/** First invalid condition, prefixed with its row number for the inline error. */
function matchConditionsError() {
  for (let index = 0; index < conditionRows.value.length; index++) {
    const message = conditionRowError(conditionRows.value[index])
    if (message) return `条件 ${index + 1}：${message}`
  }
  return ''
}

function buildResponseHeaders() {
  const headers = {}
  for (const row of responseHeaderRows.value) {
    const name = (row.name || '').trim()
    if (!name) {
      if ((row.value || '').trim()) throw new Error('响应头名称不能为空')
      continue
    }
    if (!headers[name]) headers[name] = []
    headers[name].push(row.value ?? '')
  }
  return headers
}

function bodyMatchError() {
  if (form.bodyMatchType !== 'JSON' || !form.bodyMatchValue.trim()) return ''
  try {
    JSON.parse(form.bodyMatchValue)
    return ''
  } catch (error) {
    return `Body 匹配 JSON 非法：${error.message}`
  }
}

const responseJsonError = computed(() => {
  const text = (form.responseBody || '').trim()
  if (!text || !(form.contentType || '').includes('json')) return ''
  try {
    JSON.parse(text)
    return ''
  } catch (error) {
    return `响应体 JSON 非法：${error.message}`
  }
})

const testBodyError = computed(() => {
  const text = (testBody.value || '').trim()
  if (!text || (!text.startsWith('{') && !text.startsWith('['))) return ''
  try {
    JSON.parse(text)
    return ''
  } catch (error) {
    return `测试请求体 JSON 非法：${error.message}`
  }
})

async function openCreate(skipGuard = false, options = {}) {
  // The editor only renders in the rule view, so opening it from the Case workbench has to move there.
  rulesView.value = 'rule'
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止创建 Mock 规则')
    return false
  }
  if (!skipGuard && !(await confirmDiscard())) return false
  selectionDismissed.value = false
  exactExceptionRule.value = null
  saveFailure.value = ''
  editorMode.value = 'create'
  createStep.value = 1
  createSuccess.value = null
  viewMode.value = false
  pathTouched.value = false
  editingId.value = null
  selectedRuleId.value = null
  await syncRuleIdToUrl(null, { dropEditRuleId: true })
  Object.assign(form, {
    name: '',
    path: options.prefillPath || '',
    owner: '',
    method: 'GET',
    bodyMatchType: 'NONE',
    bodyMatchValue: '',
    matchBodyText: '',
    sourceIps: '',
    targetHost: '',
    statusCode: 200,
    contentType: 'application/json',
    responseBody: '{\n  "ok": true\n}',
    responseSequence: null,
    delayMs: 0,
    faultInjection: null,
    priority: 0,
    enabled: true,
    environmentId: store.currentEnvironmentId ?? environments.value[0]?.id ?? null
  })
  headerRows.value = []
  queryRows.value = []
  responseHeaderRows.value = []
  conditionRows.value = []
  matchBodyRows.value = []
  matchBodyAdvancedOpen.value = []
  showConditionErrors.value = false
  expiryMode.value = 'permanent'
  testBody.value = ''
  testResult.value = null
  testRequest.value = null
  testLog.value = null
  testHeaderRows.value = []
  templateId.value = null
  contextLog.value = null
  savedBanner.value = null
  previewCollapsed.value = false
  recentOnlyRule.value = false
  advancedOpen.value = []
  moreOpen.value = []
  matchOpen.value = []
  responseMoreOpen.value = []
  sequenceState.value = null
  listDrawerOpen.value = false
  clearErrors()
  if (options.exactExceptionRule) {
    exactExceptionRule.value = options.exactExceptionRule
  }
  markClean()
  await nextTick()
  pathInputRef.value?.focus()
  return true
}

/**
 * The response rail is a shortcut, not the "next" button: allow opening step 2
 * even before the path is filled so the preview always feels editable. Saving
 * still blocks on a missing path.
 */
function openResponseStep() {
  createStep.value = 2
  previewCollapsed.value = false
  nextTick(() => {
    document.querySelector('.editor-head')?.scrollIntoView({ block: 'start', behavior: 'auto' })
  })
}

function goCreateStep(step) {
  if (step > 1 && !form.path.trim()) {
    pathTouched.value = true
    errors.path = '先填写路径，例如 /pay，再进入下一步'
    nextTick(() => pathInputRef.value?.focus())
    return
  }
  createStep.value = step
  previewCollapsed.value = false
  nextTick(() => {
    document.querySelector('.editor-head')?.scrollIntoView({ block: 'start', behavior: 'auto' })
  })
}

function onPathBlur() {
  pathTouched.value = true
  const issue = singleRulePathError(form.path)
  if (issue) errors.path = issue
}

function applyMinimalExample() {
  form.method = 'POST'
  form.path = '/pay'
  form.name = '支付回调'
  form.statusCode = 200
  form.contentType = 'application/json'
  form.responseBody = '{\n  "ok": true,\n  "paid": true\n}'
  form.delayMs = 0
  form.faultInjection = null
  form.priority = 0
  form.enabled = true
  errors.path = ''
  pathTouched.value = false
  createStep.value = 1
  previewCollapsed.value = false
  nextTick(() => pathInputRef.value?.focus())
  ElMessage.success('已带入最小示例：POST /pay → 200 JSON')
}

async function startMinimalExample() {
  if (!(await openCreate())) return
  applyMinimalExample()
}

async function startEdit() {
  createSuccess.value = null
  viewMode.value = false
  previewCollapsed.value = false
  await nextTick()
  pathInputRef.value?.focus()
}

function backToView() {
  if (dirty.value) return
  viewMode.value = true
  previewCollapsed.value = false
}

function continueEditing() {
  createSuccess.value = null
  viewMode.value = false
  previewCollapsed.value = false
}

async function toggleCurrentRuleEnabled() {
  const rule = currentRule.value
  if (!rule || !(await confirmDiscard())) return
  if (isProduction.value && !rule.enabled) {
    ElMessage.warning('生产环境禁止启用 Mock 规则')
    return
  }
  // 列表开关直接启用带故障的规则，也要走和编辑器保存同一套轻确认：
  // 先说清「命中的请求收不到响应体」是预期效果，再动手。
  if (!rule.enabled && isFaultActive(rule.faultInjection)) {
    if (!(await confirmAction(
      faultEnableConfirmText(rule.faultInjection, rule.name || `#${rule.id}`),
      '本规则会制造超时 / 断连',
      { type: 'warning', confirmButtonText: '确认启用', cancelButtonText: '取消' }
    ))) return
  }
  try {
    await updateHttpRule(rule.id, { ...rule, enabled: !rule.enabled })
    await loadRules()
    const updated = rules.value.find((item) => item.id === rule.id)
    if (updated) form.enabled = updated.enabled
    ElMessage.success(updated?.enabled ? '规则已启用' : '规则已停用')
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '切换启用状态失败')
  }
}

async function openFromLog(logId) {
  if (!logId || handledFromLogId === logId || !store.currentId) return
  handledFromLogId = logId
  const clearQuery = () => {
    const query = { ...route.query }
    delete query.fromLogId
    router.replace({ query })
  }
  let log
  try {
    const { data } = await getLog(store.currentId, logId)
    log = data
  } catch (error) {
    ElMessage.warning('日志加载失败，无法从该请求预填规则')
    clearQuery()
    return
  }
  if (!log || log.type !== 'HTTP') {
    ElMessage.warning('只有 HTTP 调用可以存为 HTTP Mock 规则')
    clearQuery()
    return
  }
  if (!(await openCreate(true))) {
    clearQuery()
    return
  }
  contextLog.value = log
  testBody.value = log.requestBody || ''
  const method = (log.httpMethod || 'GET').toUpperCase()
  form.method = method
  form.path = log.requestPath || '/'
  form.name = ''
  form.environmentId = environments.value.find((env) => env.code === log.environment)?.id
    ?? form.environmentId
  const params = new URLSearchParams(log.requestQuery || '')
  queryRows.value = [...params.entries()]
    .filter(([name]) => name)
    .map(([name, value]) => ({ name, value }))
  if (method !== 'GET' && method !== 'HEAD' && log.requestBody) {
    try {
      JSON.parse(log.requestBody)
      form.bodyMatchType = 'JSON'
      form.bodyMatchValue = prettyJson(log.requestBody)
    } catch (error) {
      form.bodyMatchType = 'CONTAINS'
      form.bodyMatchValue = log.requestBody
    }
  }
  markClean()
  ElMessage.info(`已按日志 #${log.id} 预填，确认后可保存`)
  clearQuery()
}

async function loadTemplates() {
  if (!store.currentId) return
  try {
    const { data } = await listRuleTemplates(store.currentId)
    templates.value = data || []
  } catch (error) {
    templates.value = []
  }
}

watch(
  () => store.currentId,
  async (id) => {
    templates.value = []
    templateId.value = null
    if (id) await loadTemplates()
  },
  { immediate: true }
)

function applyTemplate(id) {
  if (!id) return
  const template = httpTemplates.value.find((item) => item.id === id)
  if (!template) return
  templateId.value = template.id
  let payload
  try {
    payload = JSON.parse(template.payload)
  } catch (error) {
    ElMessage.error('模板内容解析失败')
    return
  }
  Object.assign(form, {
    name: payload.name || template.name,
    path: payload.path || '/',
    method: payload.method || 'GET',
    bodyMatchType: payload.bodyMatchType || 'NONE',
    bodyMatchValue: payload.bodyMatchValue || '',
    sourceIps: payload.sourceIps || '',
    targetHost: payload.targetHost || '',
    statusCode: payload.statusCode ?? 200,
    contentType: payload.contentType || 'application/json',
    responseBody: payload.responseBody || '{\n  "ok": true\n}',
    responseSequence: payload.responseSequence || null,
    delayMs: payload.delayMs ?? 0,
    faultInjection: payload.faultInjection || null,
    priority: payload.priority ?? 0,
    enabled: true,
    environmentId: form.environmentId
  })
  headerRows.value = rowsFromJson(payload.matchHeaders)
  queryRows.value = rowsFromJson(payload.matchQuery)
  responseHeaderRows.value = rowsFromJson(payload.responseHeaders)
  conditionRows.value = conditionRowsFromJson(payload.matchConditions)
  setMatchBody(payload.matchBody)
  expiryMode.value = 'permanent'
  // Applying a template is an edit: keep the draft dirty until the user saves it.
  ElMessage.success(`已应用模板「${template.name}」`)
}

function openDiagnostics() {
  if (!project.value || !currentEnvironment.value) {
    ElMessage.warning('请先选择项目与环境')
    return
  }
  diagnosticsVisible.value = true
}

function openCoverage() {
  if (!project.value || !currentEnvironment.value) {
    ElMessage.warning('请先选择项目与环境')
    return
  }
  coverageVisible.value = true
}

function openContract() {
  if (!project.value || !currentEnvironment.value) {
    ElMessage.warning('请先选择项目与环境')
    return
  }
  contractVisible.value = true
}

function openExpiryReminder() {
  if (!project.value || !currentEnvironment.value) {
    ElMessage.warning('请先选择项目与环境')
    return
  }
  expiryVisible.value = true
}

function openDuplicates() {
  if (!project.value || !currentEnvironment.value) {
    ElMessage.warning('请先选择项目与环境')
    return
  }
  duplicatesVisible.value = true
}

function onAnalyzeCommand(command) {
  if (command === 'diagnostics') openDiagnostics()
  else if (command === 'expiry') openExpiryReminder()
  else if (command === 'duplicates') openDuplicates()
  else if (command === 'contract-drift') contractDriftVisible.value = true
  else if (command === 'coverage') openCoverage()
  else if (command === 'contract') openContract()
}

function openDiagnosticRule(ruleId) {
  const rule = rules.value.find((item) => item.id === ruleId)
  if (!rule) return
  diagnosticsVisible.value = false
  contractVisible.value = false
  expiryVisible.value = false
  duplicatesVisible.value = false
  contractDriftVisible.value = false
  openEdit(rule, { editing: true })
}

function openOpenApiImport() {
  if (!canImportOpenApi.value) {
    ElMessage.warning(openApiImportDisabledReason.value || '当前环境不能导入规则')
    return
  }
  openApiImportVisible.value = true
}

function exportFileName(disposition, fallback) {
  if (!disposition) return fallback
  const utf8 = /filename\*=UTF-8''([^;]+)/i.exec(disposition)
  if (utf8) {
    try {
      return decodeURIComponent(utf8[1])
    } catch (error) {
      return fallback
    }
  }
  const plain = /filename="?([^";]+)"?/i.exec(disposition)
  return plain ? plain[1] : fallback
}

async function downloadExport(loader, fallbackName, label) {
  exporting.value = true
  try {
    const response = await loader()
    const filename = exportFileName(response.headers?.['content-disposition'], fallbackName)
    const url = URL.createObjectURL(response.data)
    const link = document.createElement('a')
    link.href = url
    link.download = filename
    document.body.appendChild(link)
    link.click()
    link.remove()
    URL.revokeObjectURL(url)

    const warningCount = Number(response.headers?.['x-mock-warnings-count'] || 0)
    const encoded = response.headers?.['x-mock-export-warnings']
    const warnings = encoded ? decodeURIComponent(encoded).split('\n').filter(Boolean) : []
    if (warningCount > 0) {
      ElNotification({
        type: 'warning',
        title: `${label}已导出，有 ${warningCount} 处兼容性说明`,
        message: warnings.slice(0, 3).join('；') + (warnings.length > 3 ? ' 等' : ''),
        duration: 9000
      })
    } else {
      ElMessage.success(`已导出 ${filename}`)
    }
  } catch (error) {
    ElMessage.error(`${label}导出失败，请确认当前环境可读`)
  } finally {
    exporting.value = false
  }
}

function exportOpenApi() {
  if (!project.value || !currentEnvironment.value) {
    ElMessage.warning('请先选择项目与环境')
    return
  }
  const env = currentEnvironment.value.code
  return downloadExport(
    () => exportOpenApiDocument(project.value.id, env),
    `${project.value.code}-${env}-openapi.json`,
    'OpenAPI'
  )
}

function exportPostman() {
  if (!project.value || !currentEnvironment.value) {
    ElMessage.warning('请先选择项目与环境')
    return
  }
  const env = currentEnvironment.value.code
  return downloadExport(
    () => exportPostmanCollection(project.value.id, env),
    `${project.value.code}-${env}-postman.json`,
    'Postman 集合'
  )
}

function onExportCommand(command) {
  if (command === 'openapi') return exportOpenApi()
  if (command === 'postman') return exportPostman()
}

// The import wizard has finer expiry choices than the editor; map to the closest editor option.
function importedExpiryMode(rule) {
  if (!rule || rule.permanent !== false || !rule.expiresAt) return 'permanent'
  const expires = new Date(rule.expiresAt).getTime()
  if (Number.isNaN(expires)) return 'permanent'
  const hours = (expires - Date.now()) / 3600000
  if (hours <= 1.5) return '1h'
  if (hours <= 24) return '24h'
  if (hours <= 48) return '1d'
  return '7d'
}

async function openImportedRuleAsDraft(row) {
  openApiImportVisible.value = false
  if (!row?.rule || !(await openCreate(true))) return
  const rule = row.rule
  Object.assign(form, {
    name: genericRuleName(rule.name, rule) ? '' : rule.name,
    path: rule.path || '/',
    method: rule.method || 'GET',
    bodyMatchType: rule.bodyMatchType || 'NONE',
    bodyMatchValue: rule.bodyMatchValue || '',
    sourceIps: rule.sourceIps || '',
    targetHost: rule.targetHost || '',
    statusCode: rule.statusCode ?? 200,
    contentType: rule.contentType || 'application/json',
    responseBody: rule.responseBody || '',
    responseSequence: rule.responseSequence || null,
    delayMs: rule.delayMs ?? 0,
    faultInjection: rule.faultInjection || null,
    priority: rule.priority ?? 0,
    enabled: true,
    environmentId: rule.environmentId ?? form.environmentId
  })
  headerRows.value = rowsFromJson(rule.matchHeaders)
  queryRows.value = rowsFromJson(rule.matchQuery)
  responseHeaderRows.value = rowsFromJson(rule.responseHeaders)
  conditionRows.value = conditionRowsFromJson(rule.matchConditions)
  setMatchBody(rule.matchBody)
  expiryMode.value = importedExpiryMode(rule)
  clearErrors()
  markClean()
  ElMessage.info(`已把 ${rule.method} ${rule.path} 带入编辑器，确认后保存`)
}

async function saveAsTemplate() {
  let payload
  try {
    payload = buildPayload()
  } catch (error) {
    ElMessage.error(error.message)
    return
  }
  const value = await promptAction('保存当前规则为项目模板，环境与有效期不会写入模板。', '存为模板', {
    inputValue: form.name || '常用规则',
    inputPattern: /\S+/,
    inputErrorMessage: '请填写模板名称',
    confirmButtonText: '保存模板'
  })
  if (value === null) return
  templateSaving.value = true
  try {
    const templatePayload = {
      name: payload.name,
      path: payload.path,
      method: payload.method,
      bodyMatchType: payload.bodyMatchType,
      bodyMatchValue: payload.bodyMatchValue,
      matchBody: payload.matchBody,
      matchConditions: payload.matchConditions,
      sourceIps: payload.sourceIps,
      targetHost: payload.targetHost,
      statusCode: payload.statusCode,
      contentType: payload.contentType,
      responseBody: payload.responseBody,
      responseSequence: payload.responseSequence,
      delayMs: payload.delayMs,
      faultInjection: payload.faultInjection || null,
      priority: payload.priority,
      matchHeaders: payload.matchHeaders,
      matchQuery: payload.matchQuery,
      responseHeaders: payload.responseHeaders
    }
    const { data } = await createRuleTemplate(store.currentId, {
      name: value.trim(),
      resourceType: 'HTTP',
      payload: JSON.stringify(templatePayload)
    })
    await loadTemplates()
    templateId.value = data?.id ?? null
    ElMessage.success('模板已保存，可在新建规则时复用')
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '保存模板失败')
  } finally {
    templateSaving.value = false
  }
}

async function removeTemplate(template) {
  if (!(await confirmAction(`删除模板「${template.name}」？规则不会受影响。`, '删除模板', { type: 'warning' }))) return
  try {
    await deleteRuleTemplate(store.currentId, template.id)
    await loadTemplates()
    if (templateId.value === template.id) templateId.value = null
    ElMessage.success('模板已删除')
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '删除模板失败')
  }
}

function openEdit(rule, options = {}) {
  rulesView.value = 'rule'
  exactExceptionRule.value = null
  editorMode.value = 'edit'
  saveFailure.value = ''
  showConditionErrors.value = false
  createSuccess.value = null
  createStep.value = 1
  viewMode.value = options.editing !== true
  pathTouched.value = false
  previewCollapsed.value = false
  editingId.value = rule.id
  selectedRuleId.value = rule.id
  rememberRule(rule)
  if (options.syncUrl !== false) {
    syncRuleIdToUrl(rule.id, { dropEditRuleId: options.editing !== true })
  }
  Object.assign(form, {
    name: rule.name,
    path: rule.path,
    owner: rule.owner || '',
    method: rule.method,
    bodyMatchType: rule.bodyMatchType || 'NONE',
    bodyMatchValue: rule.bodyMatchValue || '',
    sourceIps: rule.sourceIps || '',
    targetHost: rule.targetHost || '',
    statusCode: rule.statusCode,
    contentType: rule.contentType,
    responseBody: rule.responseBody || '',
    responseSequence: rule.responseSequence || null,
    delayMs: rule.delayMs,
    priority: rule.priority,
    enabled: rule.enabled,
    environmentId: rule.environmentId
  })
  headerRows.value = rowsFromJson(rule.matchHeaders)
  queryRows.value = rowsFromJson(rule.matchQuery)
  responseHeaderRows.value = responseHeaderRowsOf(rule)
  conditionRows.value = conditionRowsFromJson(rule.matchConditions)
  matchBodyAdvancedOpen.value = []
  setMatchBody(rule.matchBody)
  expiryMode.value = 'keep'
  testBody.value = rule.bodyMatchType === 'JSON' ? prettyJson(rule.bodyMatchValue) : (rule.bodyMatchValue || '')
  testHeaderRows.value = []
  testResult.value = null
  testRequest.value = null
  testLog.value = null
  contextLog.value = null
  savedBanner.value = null
  advancedOpen.value = (rule.targetHost || rule.sourceIps) ? ['advanced'] : []
  moreOpen.value = []
  matchOpen.value = hasMatchConditions.value ? ['match'] : []
  responseMoreOpen.value = responseHeaderRows.value.length ? ['response-headers'] : []
  if (rule.faultInjection || Number(rule.delayMs) > 0) {
    // 打开一条会制造故障的规则时必须先看见它，否则改完响应体保存就等于悄悄上线了一个断连规则。
    responseMoreOpen.value = [...responseMoreOpen.value, 'fault']
  }
  if (rule.responseSequence?.steps?.length) {
    responseMoreOpen.value = [...responseMoreOpen.value, 'sequence']
    sequenceState.value = null
    loadSequenceState(rule.id)
  } else {
    sequenceState.value = null
  }
  recentOnlyRule.value = true
  listDrawerOpen.value = false
  clearErrors()
  markClean()
}

/** The Case workbench asks to see one rule; jump to the rule view first or the click looks dead. */
async function openRuleFromCases(rule) {
  if (!rule) return
  rulesView.value = 'rule'
  await selectRule(rule)
}

async function selectRule(rule) {
  if (editorMode.value === 'edit' && editingId.value === rule.id) {
    listDrawerOpen.value = false
    return
  }
  if (!(await confirmDiscard())) return
  openEdit(rule)
}

function prettyJson(text) {
  if (!text) return ''
  try {
    return JSON.stringify(JSON.parse(text), null, 2)
  } catch (error) {
    return text
  }
}

function buildPayload() {
  let matchHeaders
  let matchQuery
  let responseHeaders
  try {
    matchHeaders = Object.keys(jsonFromRows(headerRows.value, 'Headers 匹配')).length
      ? jsonFromRows(headerRows.value, 'Headers 匹配') : null
    matchQuery = Object.keys(jsonFromRows(queryRows.value, 'Query 匹配')).length
      ? jsonFromRows(queryRows.value, 'Query 匹配') : null
    responseHeaders = buildResponseHeaders()
  } catch (error) {
    throw error
  }
  // owner 是治理字段，走独立的责任人接口，不混进规则保存体。
  const { matchBodyText, responseBody, owner, ...ruleForm } = form
  // Steps always carry their own body, so the top-level copy would duplicate up to 1MB per
  // save. Keep the field present (empty) for the API contract without resending the text.
  const hasSequence = Boolean(form.responseSequence?.steps?.length)
  return {
    ...ruleForm,
    responseBody: hasSequence ? '' : responseBody,
    ...expiryPayload(expiryMode.value),
    bodyMatchValue: form.bodyMatchType === 'NONE' ? null : form.bodyMatchValue,
    matchBody: matchBodyPayload(matchBodyText),
    matchConditions: conditionRowsPayload(),
    sourceIps: (form.sourceIps || '').trim() || null,
    targetHost: (form.targetHost || '').trim() || null,
    matchHeaders,
    matchQuery,
    responseHeaders
  }
}

function clearErrors() {
  errors.name = ''
  errors.path = ''
  errors.owner = ''
  errors.environmentId = ''
  errors.bodyMatchValue = ''
  errors.matchBody = ''
  errors.matchConditions = ''
  errors.sourceIps = ''
  errors.targetHost = ''
  errors.responseBody = ''
  errors.sequence = ''
  errors.fault = ''
}

/**
 * Mirrors the agent/platform targetHost contract: host, host:port, *.suffix or a bracketed IPv6
 * literal such as [::1] / [::1]:8080 (lowercase host, optional port 1-65535). Schemes, paths,
 * lists and unbracketed IPv6 are rejected up front so the user sees the reason before the request
 * reaches the backend.
 */
function targetHostError(value) {
  const raw = value || ''
  if (!raw.trim()) return ''
  if (/\s/.test(raw)) return '目标服务不能包含空白字符；多个目标请分别建规则'
  const text = raw.trim().toLowerCase()
  if (text.startsWith('[')) {
    const ipv6Match = text.match(/^\[([0-9a-f:.]+)](?::([0-9]{1,5}))?$/)
    if (!ipv6Match) return 'IPv6 目标服务需写成 [::1] 或 [::1]:8080（方括号内只放地址）'
    if (!ipv6Match[1].includes(':')) return '目标服务不是合法的 IPv6 地址'
    if (ipv6Match[2]) {
      const port = Number(ipv6Match[2])
      if (port < 1 || port > 65535) return '目标服务端口需在 1-65535 之间'
    }
    try {
      new URL(`http://${text}/`)
    } catch (error) {
      return '目标服务不是合法的 IPv6 地址'
    }
    return ''
  }
  const hostPart = text.replace(/:(\d{1,5})$/, '')
  const portMatch = text.match(/:(\d{1,5})$/)
  if (portMatch) {
    const port = Number(portMatch[1])
    if (port < 1 || port > 65535) return '目标服务端口需在 1-65535 之间'
  }
  if (hostPart.includes(':')) return 'IPv6 目标服务需加方括号，如 [::1] 或 [::1]:8080'
  const host = hostPart.startsWith('*.') ? hostPart.slice(2) : hostPart
  if (!host) return '目标服务不能为空'
  if (!/^[a-z0-9]([a-z0-9._-]*[a-z0-9])?$/.test(host)) {
    return '目标服务只支持主机名、IP 或 *.suffix，不要带 http://、路径或端口以外的字符'
  }
  return ''
}

function isExpired(rule) {
  return Boolean(rule?.expiresAt) && new Date(rule.expiresAt).getTime() < Date.now()
}

/** Bring the user to the field that blocked saving instead of leaving them on step 3. */
async function revealValidationError() {
  const requestError = errors.path || errors.environmentId || errors.bodyMatchValue
    || errors.matchBody || errors.matchConditions || errors.sourceIps || errors.targetHost
  const responseError = errors.responseBody || errors.sequence

  if (isCreateMode) createStep.value = requestError ? 1 : 2
  if (errors.matchBody || errors.matchConditions || errors.bodyMatchValue) {
    matchOpen.value = ['match']
  }
  if (errors.matchBody) matchBodyAdvancedOpen.value = ['matchBody']
  if (errors.sourceIps || errors.targetHost) advancedOpen.value = ['advanced']

  await nextTick()

  let target = null
  if (errors.path) {
    pathInputRef.value?.focus()
    pathInputRef.value?.$el?.scrollIntoView({ block: 'center', behavior: 'smooth' })
    return
  }
  if (errors.matchConditions) {
    target = document.querySelector('.condition-row.has-error')
  } else if (errors.matchBody) {
    target = document.querySelector('.match-body-raw, .match-body-row.has-error')
  } else if (errors.bodyMatchValue) {
    target = document.querySelector('[data-field="body-match-value"]')
  } else if (errors.sourceIps) {
    target = document.querySelector('[data-field="source-ips"]')
  } else if (errors.targetHost) {
    target = document.querySelector('[data-field="target-host"]')
  } else if (responseError) {
    target = document.querySelector('[data-field="response-body"]')
  }

  if (target) {
    target.scrollIntoView({ block: 'center', behavior: 'smooth' })
    const input = target.matches('input, textarea')
      ? target
      : target.querySelector('input, textarea, .el-input__inner')
    input?.focus({ preventScroll: true })
  }
}

async function validate() {
  clearErrors()
  if (!form.path.trim()) errors.path = '请填写规则路径'
  else {
    const pathIssue = singleRulePathError(form.path)
    if (pathIssue) errors.path = pathIssue
  }
  if (!form.environmentId) errors.environmentId = '请选择规则所属环境'
  if (form.bodyMatchType !== 'NONE' && !(form.bodyMatchValue || '').trim()) {
    errors.bodyMatchValue = '请填写 Body 匹配内容'
  } else {
    const bodyError = bodyMatchError()
    if (bodyError) errors.bodyMatchValue = bodyError
  }
  const conditionError = validateMatchBody(form.matchBodyText)
  if (conditionError) errors.matchBody = conditionError
  const operatorConditionError = matchConditionsError()
  if (operatorConditionError) errors.matchConditions = operatorConditionError
  showConditionErrors.value = Boolean(operatorConditionError)
  if (responseJsonError.value) errors.responseBody = responseJsonError.value
  else if (responseBodyOverLimit.value) {
    errors.responseBody = `响应体 ${(previewBytes.value / 1048576).toFixed(1)}MB 超过 10MB 上限，请精简后再保存`
  }
  if (sequenceError.value) errors.sequence = sequenceError.value
  if (faultError.value) errors.fault = faultError.value
  const sourceIpError = ipSpecError(form.sourceIps)
  if (sourceIpError) errors.sourceIps = sourceIpError
  const targetHostIssue = targetHostError(form.targetHost)
  if (targetHostIssue) errors.targetHost = targetHostIssue

  const basicError = errors.path || errors.environmentId
  const contentError = errors.bodyMatchValue || errors.matchBody || errors.matchConditions
    || errors.sourceIps || errors.targetHost || errors.responseBody || errors.sequence || errors.fault
  if (!basicError && !contentError) return true

  await revealValidationError()
  ElMessage.warning(basicError || contentError)
  return false
}

/**
 * Readable fallback name for rules saved without one. Never repeats the method:
 * the list already renders method + path on the second line, so "GET /pay"
 * would show up twice. Use the last meaningful path segment instead.
 */
function readableNameFromPath(path) {
  const segments = String(path || '/')
    .split('/')
    .filter((segment) => segment && segment !== '*' && segment !== '**')
  // Skip trailing placeholders such as {id}; the previous literal segment reads better.
  const literals = segments.filter((segment) => !/^\{.*\}$/.test(segment))
  const last = literals.length ? literals[literals.length - 1] : ''
  const cleaned = last.replace(/[{}:]/g, '').replace(/[-_]+/g, ' ').trim()
  const base = cleaned || '根路径'
  return `${base} 接口`.slice(0, 128)
}

function autoRuleName() {
  return readableNameFromPath(form.path.trim() || '/')
}

/**
 * Legacy or imported rules were sometimes named "GET /pay" which the list shows as
 * "#12 GET GET /pay" next to the method chip. Treat method/path echoes as unnamed.
 */
function genericRuleName(name, rule) {
  const trimmed = String(name || '').trim()
  if (!trimmed) return true
  const method = String(rule?.method || 'GET').toUpperCase()
  const path = String(rule?.path || '/')
  const lower = trimmed.toLowerCase()
  return [
    `${method} ${path}`,
    `${method}${path}`,
    path,
    path.replace(/^\//, '')
  ].some((candidate) => candidate && lower === candidate.toLowerCase())
}

function readableRuleName(rule) {
  if (!genericRuleName(rule?.name, rule)) return rule.name
  return readableNameFromPath(rule?.path)
}

async function save(runAfter = false, force = false, options = {}) {
  const fromGuard = options.fromGuard === true
  const wasCreate = editorMode.value === 'create'
  if (isProduction.value) {
    if (editorMode.value === 'create') {
      ElMessage.warning('生产环境禁止创建 Mock 规则')
      return false
    }
    if (form.enabled) {
      ElMessage.warning('生产环境禁止启用 Mock 规则，请先关闭“启用”再保存')
      return false
    }
  }
  if (!(await validate())) return false
  if (!form.name.trim()) form.name = autoRuleName()
  let payload
  try {
    payload = buildPayload()
  } catch (buildError) {
    ElMessage.error(buildError.message)
    return false
  }
  if (!force && previewShadows.value.length) {
    const list = previewShadows.value
      .map((rule) => `#${rule.id} ${rule.name}（优先级 ${rule.priority}）`)
      .join('、')
    try {
      await ElMessageBox.confirm(
        `保存后本规则的优先级 ${form.priority} 更高，当两者条件同时满足时会先命中本规则，遮蔽：${list}。`
          + '低优先级规则仍会响应不满足本规则条件、但满足它自己条件的请求。',
        '会遮蔽低优先级规则',
        { type: 'warning', confirmButtonText: '仍然保存', cancelButtonText: '返回调整' }
      )
    } catch (error) {
      return false
    }
  }
  // 故障注入在保存前做一次人话确认：命中的请求收不到响应体是「效果」而不是 bug，新手要先看到这句话。
  // 普通规则（无故障 / 仅延迟）绝不打扰；force 是冲突确认后的重试，用户刚做过决定，不再二次弹窗。
  if (!force && isFaultActive(payload.faultInjection)) {
    if (!(await confirmAction(
      faultSaveConfirmText(payload.faultInjection, payload.name),
      '本规则会制造超时 / 断连',
      { type: 'warning', confirmButtonText: '确认保存', cancelButtonText: '返回修改' }
    ))) {
      return false
    }
  }
  saving.value = true
  saveFailure.value = ''
  try {
    const response = editingId.value
      ? await updateHttpRule(editingId.value, payload, force)
      : await createHttpRule(store.currentId, payload, force)
    const savedId = response.data?.id || editingId.value
    const ownerValue = normalizeRuleOwner(form.owner)
    const persistedOwner = normalizeRuleOwner(response.data?.owner)
    if (ownerValue !== persistedOwner) {
      try {
        await setHttpRuleOwner(savedId, ownerValue)
      } catch (ownerError) {
        ElMessage.warning(`规则已保存，但责任人更新失败：${ownerError.response?.data?.message || ownerError.message}`)
      }
    }
    editingId.value = savedId
    editorMode.value = 'edit'
    selectedRuleId.value = savedId
    rememberRule({ id: savedId })
    await loadRules()
    await loadRecentLogs()
    markClean()
    if (form.responseSequence) await loadSequenceState(savedId)
    let envRouteChanged = false
    const savedRuleQuery = withRuleIdQuery(route.query, savedId, {
      dropEditRuleId: true,
      dropTransient: true
    })
    if (!fromGuard && form.environmentId && form.environmentId !== store.currentEnvironmentId) {
      const targetEnvironment = environmentFor(form.environmentId)
      store.selectEnvironment(form.environmentId)
      rememberRule({ id: savedId })
      if (targetEnvironment && route.meta.scoped && route.params.envCode !== targetEnvironment.code) {
        // Keep the address bar in sync with the environment the rule was actually saved into.
        envRouteChanged = true
        await router.replace({
          name: route.name,
          params: { ...route.params, envCode: targetEnvironment.code },
          query: savedRuleQuery,
          hash: route.hash
        })
      }
    }
    if (!envRouteChanged) {
      await syncRuleIdToUrl(savedId, { dropEditRuleId: true, dropTransient: true })
    }
    const savedRule = rules.value.find((rule) => rule.id === savedId)
    const snippets = buildRequestSnippets({
      method: form.method,
      path: form.path,
      queryRows: queryRows.value,
      headerRows: headerRows.value,
      body: form.bodyMatchType !== 'NONE' ? form.bodyMatchValue : testBody.value,
      contentType: form.contentType,
      envId: form.environmentId,
      targetHost: form.targetHost
    })
    savedBanner.value = {
      id: savedId,
      name: payload.name,
      environment: envCode(form.environmentId),
      environmentName: envName(form.environmentId),
      environmentIsDefault: environmentFor(form.environmentId)?.isDefault === true,
      url: snippets.url,
      snippets,
      expiresAt: savedRule?.expiresAt || response.data?.expiresAt || null,
      enabled: Boolean(form.enabled)
    }
    if (wasCreate) {
      createSuccess.value = savedBanner.value
      viewMode.value = false
    } else {
      createSuccess.value = null
      viewMode.value = true
    }
    previewCollapsed.value = false
    saveFailure.value = ''
    ElMessage.success(form.enabled ? '已保存并生效' : '已保存，规则处于停用状态')
    if (runAfter) {
      await runTest()
    }
    return true
  } catch (saveError) {
    if (saveError.response?.status === 409) {
      conflicts.value = saveError.response.data?.conflicts || []
      pendingSave.value = { runAfter }
      conflictVisible.value = true
      return false
    }
    if (saveError.response?.status === 413) {
      saveFailure.value = saveError.response.data?.message
        || '响应体超过 10MB 上限，服务端已拒绝保存'
      ElMessage.error(saveFailure.value)
      return false
    }
    saveFailure.value = saveError.response?.data?.message || '保存失败'
    ElMessage.error(saveFailure.value)
    return false
  } finally {
    saving.value = false
  }
}

const unregisterDraftGuard = registerDraftGuard({
  isDirty: () => dirty.value,
  save: () => save(false, false, { fromGuard: true }),
  discard: () => {
    baseline.value = JSON.stringify(snapshot())
  }
})
onBeforeUnmount(unregisterDraftGuard)

async function confirmForceSave() {
  const pending = pendingSave.value
  conflictVisible.value = false
  await save(Boolean(pending?.runAfter), true)
  pendingSave.value = null
}

function conditionSummary(conditions) {
  if (!conditions) return '条件未返回'
  const parts = []
  const headers = conditions.matchHeaders || {}
  for (const [name, value] of Object.entries(headers)) parts.push(`Header ${name}: ${value}`)
  const query = conditions.matchQuery || {}
  for (const [name, value] of Object.entries(query)) parts.push(`Query ${name}=${value}`)
  if (conditions.bodyMatchType && conditions.bodyMatchType !== 'NONE') {
    parts.push(`Body ${conditions.bodyMatchType}: ${conditions.bodyMatchValue || ''}`)
  }
  if (conditions.matchBody && (!Array.isArray(conditions.matchBody) || conditions.matchBody.length)) {
    parts.push(`Body 字段 ${Array.isArray(conditions.matchBody) ? conditions.matchBody.length + ' 条' : conditions.matchBody}`)
  }
  if (Array.isArray(conditions.matchConditions) && conditions.matchConditions.length) {
    parts.push(`条件匹配 ${conditions.matchConditions.length} 条`)
  }
  parts.push(`优先级 ${conditions.priority}`)
  return parts.join(' · ')
}

function differenceSummary(row) {
  const differences = row?.differences || []
  if (!differences.length) return '条件完全相同（无差异）'
  return differences.map((item) => `${item.field}: ${JSON.stringify(item.existingValue)} → ${JSON.stringify(item.candidateValue)}`).join('；')
}

function viewConflictRule(conflict) {
  const rule = rules.value.find((item) => item.id === conflict.ruleId)
  if (rule) {
    conflictVisible.value = false
    openEdit(rule, { editing: true })
  } else {
    ElMessage.info(`冲突规则 #${conflict.ruleId} 不在当前环境列表中`)
  }
}

function openVersionTab() {
  versionVisible.value = true
}

/** 影响范围（R30）：行菜单与编辑器「更多」共用，只传规则摘要，取数交给弹窗。 */
function openImpact(rule) {
  if (!rule?.id) return
  impactRule.value = rule
  impactVisible.value = true
}

async function onRolledBack() {
  await loadRules()
  if (editingId.value) {
    const rule = rules.value.find((item) => item.id === editingId.value)
    if (rule) openEdit(rule)
  }
}

function resetEditor() {
  if (editingId.value) {
    const rule = rules.value.find((item) => item.id === editingId.value)
    if (rule) openEdit(rule, { editing: true })
  } else {
    openCreate()
  }
}

async function remove(rule) {
  if (!(await confirmAction(`确定删除规则「${rule.name}」吗？删除后进入回收站保留 30 天。`, '删除规则', { type: 'warning' }))) return
  const { data } = await deleteHttpRule(rule.id)
  await loadRules()
  if (editingId.value === rule.id) {
    editorMode.value = ''
    createSuccess.value = null
    viewMode.value = false
    editingId.value = null
    selectedRuleId.value = null
    savedBanner.value = null
    contextLog.value = null
    await syncRuleIdToUrl(null, { dropEditRuleId: true })
  }
  selectedRules.value = selectedRules.value.filter((item) => item.id !== rule.id)
  const recycleItemId = data?.recycleItemId
  ElNotification({
    title: '已删除规则',
    message: `${rule.name} 已移入回收站，5 秒内可撤销`,
    type: 'success',
    duration: 5000,
    onClick: () => undoDelete(rule, recycleItemId)
  })
}

async function undoDelete(rule, recycleItemId) {
  if (!recycleItemId) {
    ElMessage.error('回收站记录缺失，请到回收站恢复')
    return
  }
  try {
    const { data } = await restoreRecycleItem(store.currentId, recycleItemId)
    await loadRules()
    if (data.restoredAsDisabled) {
      ElMessage.warning(`已恢复「${rule.name}」：${data.message}`)
    } else {
      ElMessage.success(`已恢复「${rule.name}」`)
    }
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '撤销失败，请到回收站恢复')
  }
}

function isRuleSelected(rule) {
  return selectedRules.value.some((item) => item.id === rule.id)
}

function toggleRuleSelection(rule) {
  if (isRuleSelected(rule)) {
    selectedRules.value = selectedRules.value.filter((item) => item.id !== rule.id)
  } else {
    selectedRules.value = [...selectedRules.value, rule]
  }
}

function toggleSelectAll() {
  selectedRules.value = allSelected.value ? [] : [...filteredRules.value]
}

function clearRuleSelection() {
  selectedRules.value = []
}

function openBatchWizard(prefillPrefix = '') {
  if (batchMockDisabledReason.value) {
    ElMessage.warning(batchMockDisabledReason.value)
    return
  }
  batchMockPrefillPrefix.value = typeof prefillPrefix === 'string' ? prefillPrefix : ''
  batchMockVisible.value = true
}

function suggestedBatchPrefix(path) {
  const raw = String(path || '').trim()
  if (!raw) return ''
  const stripped = raw.split('?')[0].split('#')[0]
    .replace(/\/\*+$/g, '')
    .replace(/\/+$/g, '')
  if (!stripped || stripped === '/') return ''
  return `${stripped.startsWith('/') ? stripped : `/${stripped}`}/`
}

function openBatchFromPath() {
  openBatchWizard(suggestedBatchPrefix(form.path))
}

function clearExactException() {
  exactExceptionRule.value = null
}

async function openExactException(rule) {
  if (!rule || !isWildcardRulePath(rule.path)) return
  const opened = await openCreate(false, {
    prefillPath: exactExceptionPrefix(rule.path),
    exactExceptionRule: rule
  })
  if (opened) {
    ElMessage.info(`已预填精确例外路径：${form.path}`)
  }
}

function openBatchConditions() {
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止批量修改规则')
    return
  }
  if (!selectedRules.value.length) {
    ElMessage.warning('请先选择至少 1 条规则')
    return
  }
  batchConditionsVisible.value = true
}

function openBatchResponse() {
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止批量修改规则')
    return
  }
  if (!selectedRules.value.length) {
    ElMessage.warning('请先选择至少 1 条规则')
    return
  }
  batchResponseVisible.value = true
}

async function refreshAfterBatchChange() {
  selectedRules.value = []
  await loadRules()
  await loadRecentLogs()
}

function onBatchUpdated(data) {
  if (data?.undoBatchId) {
    lastBatchUndo.value = { batchId: data.undoBatchId, affected: data.affected ?? 0 }
  }
  return refreshAfterBatchChange()
}

function openBatchUndo() {
  if (!lastBatchUndo.value) return
  batchUndoVisible.value = true
}

function onBatchRolledBack() {
  lastBatchUndo.value = null
  return refreshAfterBatchChange()
}

function switchEnvironmentForWizard(env) {
  if (!env || !project.value) return
  if (env.id === store.currentEnvironmentId) return
  store.selectEnvironment(env.id)
  const target = envSwitchTarget(route, project.value.code, env.code)
  if (target) router.replace(target)
}

async function onWizardCreated(event) {
  if (event?.environment) switchEnvironmentForWizard(event.environment)
  selectedRules.value = []
  await loadRules()
  await loadRecentLogs()
}

async function onWizardOpenRules(ids = []) {
  batchMockVisible.value = false
  await loadRules()
  if (!Array.isArray(ids) || !ids.length) return
  const wanted = new Set(ids.map((id) => Number(id)))
  const matched = rules.value.filter((rule) => wanted.has(Number(rule.id)))
  if (!matched.length) return
  if (matched[0].environmentId && matched[0].environmentId !== store.currentEnvironmentId) {
    switchEnvironmentForWizard(environmentFor(matched[0].environmentId))
  }
  searchKeyword.value = ''
  statusFilter.value = 'all'
  methodFilter.value = 'all'
  await applyFiltersNow()
  selectedRules.value = matched
}

async function onWizardOpenRule(ruleId) {
  batchMockVisible.value = false
  if (!ruleId) return
  let rule = rules.value.find((item) => item.id === Number(ruleId))
  if (!rule) {
    await loadRules()
    rule = rules.value.find((item) => item.id === Number(ruleId))
  }
  if (!rule) {
    ElMessage.warning('未找到已有规则，可能已被删除')
    return
  }
  if (!(await confirmDiscard())) return
  if (rule.environmentId && rule.environmentId !== store.currentEnvironmentId) {
    switchEnvironmentForWizard(environmentFor(rule.environmentId))
  }
  openEdit(rule, { editing: true })
}

async function batchSetEnabled(enabled) {
  if (!selectedRules.value.length) return
  if (!(await confirmAction(
    `确定${enabled ? '启用' : '停用'}选中的 ${selectedRules.value.length} 条规则吗？`,
    '批量操作',
    { type: 'warning' }
  ))) return
  // 批量启用里混着故障规则时，同屏再确认一次（与单条开关、编辑器保存共用一套文案逻辑）。
  if (enabled) {
    const faultRules = selectedRules.value.filter(
      (rule) => !rule.enabled && isFaultActive(rule.faultInjection)
    )
    if (faultRules.length) {
      if (!(await confirmAction(
        faultBatchEnableConfirmText(faultRules),
        '本批规则会制造超时 / 断连',
        { type: 'warning', confirmButtonText: '确认启用', cancelButtonText: '返回调整' }
      ))) return
    }
  }
  for (const rule of selectedRules.value) {
    if (rule.enabled === enabled) continue
    await updateHttpRule(rule.id, { ...rule, enabled })
  }
  await loadRules()
  ElMessage.success('批量操作完成')
}

async function batchDelete() {
  if (!selectedRules.value.length) return
  if (!(await confirmAction(
    `确定删除选中的 ${selectedRules.value.length} 条规则吗？批量删除不支持撤销。`,
    '批量删除',
    { type: 'warning' }
  ))) return
  for (const rule of selectedRules.value) {
    await deleteHttpRule(rule.id)
  }
  await loadRules()
  if (editingId.value && !rules.value.some((rule) => rule.id === editingId.value)) {
    editorMode.value = ''
    editingId.value = null
    selectedRuleId.value = null
    await syncRuleIdToUrl(null, { dropEditRuleId: true })
  }
  selectedRules.value = []
  ElMessage.success('已批量删除')
}

function environmentFor(envId) {
  return environments.value.find((environment) => environment.id === envId) || null
}

function buildRequestSnippets({ method, path, queryRows: queryConditionRows, headerRows: headerConditionRows, body, contentType, envId, targetHost }) {
  if (!project.value) return { url: '', curl: '', fetch: '' }
  const query = (queryConditionRows || [])
    .filter((row) => row.name)
    .map((row) => `${encodeURIComponent(row.name)}=${encodeURIComponent(row.value ?? '')}`)
    .join('&')
  const environment = environmentFor(envId)
  return buildAccessSnippets({
    projectCode: project.value.code,
    path,
    query,
    method,
    envCode: environment?.code || envCode(envId),
    isDefaultEnvironment: environment?.isDefault === true,
    headers: (headerConditionRows || [])
      .filter((row) => row.name)
      .map((row) => ({ name: row.name, value: row.value ?? '' })),
    body,
    contentType,
    note: targetHost ? `探针拦截出站目标 ${targetHost} 的请求，平台入口如下` : ''
  })
}

function ruleSnippetOptions(rule) {
  return {
    method: rule.method,
    path: rule.path,
    queryRows: rowsFromJson(rule.matchQuery),
    headerRows: rowsFromJson(rule.matchHeaders),
    body: rule.bodyMatchType !== 'NONE' ? rule.bodyMatchValue : '',
    contentType: rule.contentType,
    envId: rule.environmentId,
    targetHost: rule.targetHost
  }
}

function buildCurl(options) {
  return buildRequestSnippets(options).curl
}

function buildCurlForForm() {
  return buildCurl({
    method: form.method,
    path: form.path,
    queryRows: queryRows.value,
    headerRows: headerRows.value,
    body: form.bodyMatchType !== 'NONE' ? form.bodyMatchValue : testBody.value,
    contentType: form.contentType,
    envId: form.environmentId,
    targetHost: form.targetHost
  })
}

function envHeaderHint(envId) {
  const environment = environmentFor(envId)
  if (!environment) return ''
  return `请求必须带 X-Mock-Env: ${environment.code}（默认环境也不能省略）`
}

async function writeSnippet(text, successText) {
  if (!text) {
    ElMessage.warning('填写项目与路径后才能生成接入片段')
    return
  }
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(successText)
  } catch (error) {
    ElMessage.info(text)
  }
}

async function writeCurl(command, successText) {
  return writeSnippet(command, successText)
}

async function copyMockUrl(rule) {
  const { url } = buildRequestSnippets(ruleSnippetOptions(rule))
  const hint = envHeaderHint(rule.environmentId)
  return writeSnippet(url, `URL 已复制${hint ? `（${hint}）` : ''}`)
}

function copyCurl(rule) {
  return writeSnippet(
    buildRequestSnippets(ruleSnippetOptions(rule)).curl,
    'curl 已复制（含 X-Mock-Env 与匹配条件）'
  )
}

function copyFetch(rule) {
  return writeSnippet(
    buildRequestSnippets(ruleSnippetOptions(rule)).fetch,
    'fetch 已复制（可直接粘贴到浏览器控制台）'
  )
}

function copyRuleLink() {
  const ruleId = selectedRuleId.value || editingId.value
  if (!ruleId) return
  const query = withRuleIdQuery(route.query, ruleId, {
    dropEditRuleId: true,
    dropTransient: true
  })
  const resolved = router.resolve({ path: route.path, query, hash: route.hash })
  const origin = typeof window === 'undefined' ? '' : window.location.origin
  return writeSnippet(`${origin}${resolved.href}`, `规则 #${ruleId} 链接已复制`)
}

function copyPreviewCurl() {
  return writeCurl(previewCurl.value, 'curl 已复制，可直接在终端验证')
}

function copySavedSnippet(kind) {
  const snippet = savedBanner.value?.snippets?.[kind]
  const labels = {
    url: 'URL 已复制',
    curl: 'curl 已复制（含 X-Mock-Env）',
    fetch: 'fetch 已复制（可直接粘贴到浏览器控制台）'
  }
  return writeSnippet(snippet, labels[kind] || '接入片段已复制')
}

function goLogs() {
  router.push({
    path: route.meta.scoped
      ? `/p/${route.params.projectCode}/e/${route.params.envCode}/logs`
      : '/logs',
    query: { type: 'HTTP', returnTo: route.path }
  })
}

function fillTestFromLog() {
  if (contextLog.value?.requestBody) testBody.value = contextLog.value.requestBody
}

function formatMoment(value) {
  if (!value) return ''
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return String(value)
  return formatDateTime(date)
}

function formatClock(value) {
  if (!value) return ''
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return String(value)
  return formatTime(date)
}

function openDebug(rule) {
  router.push({
    path: route.meta.scoped
      ? `/p/${route.params.projectCode}/e/${route.params.envCode}/debug`
      : '/debug',
    query: {
      method: rule.method === 'ANY' ? 'GET' : rule.method,
      path: rule.path,
      environment: envCode(rule.environmentId),
      returnTo: returnTo.value || route.path
    }
  })
}

function openRuleLogs(rule) {
  if (!rule?.id) return
  router.push({
    path: route.meta.scoped
      ? `/p/${route.params.projectCode}/e/${route.params.envCode}/logs`
      : '/logs',
    query: {
      type: 'HTTP',
      ruleId: rule.id,
      returnTo: returnTo.value || route.path
    }
  })
}

/**
 * The Case workbench's 「看证据 / 看未命中请求」 and the trend dialog's drill chips: the logs page
 * already reads these filters from the address bar, so the evidence is one click away without
 * inventing a second log view. A wildcard card cannot link a literal pattern (the platform filters
 * by contains over the concrete URL), so it links the static prefix instead and says nothing rather
 * than showing an empty list.
 */
function openCaseEvidenceLogs(payload = {}) {
  const query = {
    type: 'HTTP',
    returnTo: returnTo.value || route.path
  }
  if (payload.ruleId) {
    query.ruleId = payload.ruleId
  }
  if (payload.fault) {
    query.fault = 'true'
  }
  if (payload.matched === false || payload.matched === 'false') {
    query.matched = 'false'
    const prefix = String(payload.path || '').replace(/[*{].*$/, '')
    if (prefix.length > 1) query.path = prefix
  }
  router.push({
    path: route.meta.scoped
      ? `/p/${route.params.projectCode}/e/${route.params.envCode}/logs`
      : '/logs',
    query
  })
}

/** 规则行 / Case 行的「时间趋势」：弹窗按同一批 ruleIds/paths 拉桶，下钻再走上面的日志路由约定。 */
const trendDialog = reactive({ visible: false, title: '', ruleIds: [], paths: [] })

function openRuleTrend(rule) {
  if (!rule) return
  trendDialog.title = `${rule.method || 'ANY'} ${rule.path || rule.name || `#${rule.id}`}`
  trendDialog.ruleIds = rule.id ? [rule.id] : []
  trendDialog.paths = []
  trendDialog.visible = true
}

/** Case 工作台卡片 / Case 行共用的趋势入口：弹窗只收标题与下钻条件，取数在组件内。 */
function openCasesTrend(payload = {}) {
  trendDialog.title = String(payload.title || '时间趋势')
  trendDialog.ruleIds = Array.isArray(payload.ruleIds) ? payload.ruleIds : []
  trendDialog.paths = Array.isArray(payload.paths) ? payload.paths : []
  trendDialog.visible = true
}

function onRowCommand(command, rule) {
  if (command === 'exact-exception') openExactException(rule)
  else if (command === 'copy-url') copyMockUrl(rule)
  else if (command === 'copy-curl') copyCurl(rule)
  else if (command === 'copy-fetch') copyFetch(rule)
  else if (command === 'logs') openRuleLogs(rule)
  else if (command === 'trend') openRuleTrend(rule)
  else if (command === 'debug') openDebug(rule)
  else if (command === 'history') openVersionTab()
  else if (command === 'impact') openImpact(rule)
  else if (command === 'clone') cloneRule(rule)
  else if (command === 'activate-template') activateTemplate(rule)
  else if (command === 'delete') remove(rule)
}

function openCurlPaste() {
  curlText.value = ''
  curlError.value = ''
  curlVisible.value = true
}

async function startFromCurl() {
  if (!(await openCreate(true))) return
  openCurlPaste()
}

function applyCurlPaste() {
  let parsed
  try {
    parsed = parseCurl(curlText.value)
  } catch (error) {
    curlError.value = error.message || 'curl 解析失败'
    return
  }
  form.method = parsed.method
  form.path = parsed.path
  headerRows.value = parsed.headers.map(([name, value]) => ({ name, value }))
  queryRows.value = parsed.query.map(([name, value]) => ({ name, value }))
  if (parsed.body) {
    try {
      JSON.parse(parsed.body)
      form.bodyMatchType = 'JSON'
      form.bodyMatchValue = prettyJson(parsed.body)
    } catch (error) {
      form.bodyMatchType = 'CONTAINS'
      form.bodyMatchValue = parsed.body
    }
  } else {
    form.bodyMatchType = 'NONE'
    form.bodyMatchValue = ''
  }
  if (genericRuleName(form.name, { method: parsed.method, path: parsed.path })) {
    form.name = ''
  }
  curlError.value = ''
  curlVisible.value = false
  ElMessage.success(`已从 curl 填充 ${parsed.method} ${parsed.path}`)
  if (parsed.notes.length) {
    ElMessage.info(parsed.notes.join('；'))
  }
}

function cloneRule(rule) {
  if (!rule?.id) return
  cloneFromTemplate.value = false
  cloneSource.value = rule
  cloneForm.name = `${rule.name || '规则'} 副本`.slice(0, 128)
  cloneForm.path = rule.path || '/'
  cloneVisible.value = true
}

function activateTemplate(rule) {
  if (!rule?.id) return
  cloneFromTemplate.value = true
  cloneSource.value = rule
  const baseName = String(rule.name || '规则').replace(/模板/g, '').trim() || '规则'
  cloneForm.name = `${baseName}（生效）`.slice(0, 128)
  cloneForm.path = rule.path || '/'
  cloneVisible.value = true
}

async function submitClone(enable = false) {
  const source = cloneSource.value
  if (!source?.id) return
  const name = cloneForm.name.trim()
  const path = cloneForm.path.trim()
  if (!name) {
    ElMessage.warning('请填写副本名称')
    return
  }
  if (!path) {
    ElMessage.warning('请填写副本路径')
    return
  }
  cloneLoading.value = true
  try {
    const { data } = await cloneHttpRule(source.id, {
      name,
      path,
      enabled: enable && !isProduction.value
    })
    cloneVisible.value = false
    await loadRules()
    const created = rules.value.find((item) => item.id === data.id)
    if (created) openEdit(created)
    if (data.enabled) {
      ElMessage.success(`已复制并启用「${data.name}」`)
    } else {
      ElMessage.success(enable && isProduction.value
        ? `生产环境副本已复制为停用规则「${data.name}」`
        : `已复制为停用规则「${data.name}」`)
    }
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '复制规则失败')
  } finally {
    cloneLoading.value = false
  }
}

async function batchClone() {
  if (!selectedRules.value.length) return
  if (!(await confirmAction(
    `将选中的 ${selectedRules.value.length} 条规则各复制一份（默认停用），继续？`,
    '批量复制',
    { type: 'info', confirmButtonText: '复制' }
  ))) return
  let copied = 0
  for (const rule of selectedRules.value) {
    try {
      await cloneHttpRule(rule.id)
      copied += 1
    } catch (error) {
      ElMessage.error(`复制「${rule.name}」失败：${error.response?.data?.message || error.message}`)
      break
    }
  }
  await loadRules()
  selectedRules.value = []
  if (copied) ElMessage.success(`已复制 ${copied} 条规则，副本默认停用`)
}

function onEditorCommand(command) {
  if (command === 'copy-rule-link') {
    copyRuleLink()
    return
  }
  if (!currentRule.value) return
  if (command === 'version') openVersionTab()
  else if (command === 'toggle-enabled') toggleCurrentRuleEnabled()
  else onRowCommand(command, currentRule.value)
}

async function runTest() {
  if (!project.value) return
  if (testBodyError.value) {
    ElMessage.error(testBodyError.value)
    return
  }
  const path = concreteMockPath(form.path)
  const query = queryRows.value
    .filter((row) => row.name)
    .map((row) => `${encodeURIComponent(row.name)}=${encodeURIComponent(row.value ?? '')}`)
    .join('&')
  const headers = {}
  for (const row of headerRows.value) {
    if (row.name) headers[row.name] = row.value ?? ''
  }
  // Temporary headers exist only for this run; they override (and may add to) the rule's match
  // headers, so a scenario such as X-Mock-Scenario can be exercised without editing the rule.
  for (const row of testHeaderRows.value) {
    if (row.name) headers[row.name] = row.value ?? ''
  }
  const environment = environments.value.find((env) => env.id === form.environmentId)
  if (environment?.code) headers['X-Mock-Env'] = environment.code
  if (testBody.value && !Object.keys(headers).some((key) => key.toLowerCase() === 'content-type')) {
    headers['Content-Type'] = form.contentType || 'application/json'
  }
  const requestUrl = `/mock/${project.value.code}${path}${query ? `?${query}` : ''}`
  testRequest.value = {
    method: form.method === 'ANY' ? 'GET' : form.method,
    url: requestUrl,
    headers,
    body: testBody.value || ''
  }
  testing.value = true
  testResult.value = null
  testLog.value = null
  const startedAt = performance.now()
  try {
    const result = await axios.request({
      url: requestUrl,
      method: form.method === 'ANY' ? 'GET' : form.method,
      headers,
      data: testBody.value || undefined,
      validateStatus: () => true,
      transformResponse: [(data) => data]
    })
    testResult.value = {
      status: result.status,
      durationMs: Math.round(performance.now() - startedAt),
      headers: result.headers,
      body: result.data,
      // Read from the response itself: works even if the log lookup is delayed or filtered out.
      ruleId: result.headers['x-mock-rule-id'] || '',
      delayMs: result.headers['x-mock-delay-ms'] || '',
      matchMode: result.headers['x-mock-match-mode'] || '',
      mockResult: result.headers['x-mock-result'] || '',
      traceId: result.headers['x-mock-trace-id'] || ''
    }
    if (testResult.value.traceId) {
      try {
        const { data } = await listLogs(store.currentId, { traceId: testResult.value.traceId, size: 5 })
        const rows = data?.content || []
        testLog.value = rows.find((row) => row.traceId === testResult.value.traceId) || rows[0] || null
      } catch (error) {
        testLog.value = null
      }
    }
  } catch (error) {
    testResult.value = { status: 0, durationMs: Math.round(performance.now() - startedAt), body: error.message, headers: {} }
  } finally {
    testing.value = false
    if (testResult.value && !viewMode.value && !createSuccess.value) previewCollapsed.value = true
    loadRecentLogs()
  }
}

function saveAndRunTest() {
  if (editorMode.value === 'create' || dirty.value) {
    return save(true)
  }
  return runTest()
}

function openSavedLogs() {
  if (testResult.value?.traceId) {
    openTestLogs()
    return
  }
  router.push({
    path: route.meta.scoped
      ? `/p/${route.params.projectCode}/e/${route.params.envCode}/logs`
      : '/logs',
    query: { returnTo: route.path }
  })
}

function openContextReturn() {
  if (returnTo.value) router.push(returnTo.value)
}

function dismissSaved() {
  savedBanner.value = null
}

const testPrettyBody = computed(() => {
  const body = testResult.value?.body
  if (!body) return ''
  try {
    return JSON.stringify(JSON.parse(body), null, 2)
  } catch (error) {
    return body
  }
})
const testHitRuleId = computed(() =>
  Number(testResult.value?.ruleId) || Number(testLog.value?.ruleId) || null
)
const testHitRuleName = computed(() =>
  testLog.value?.ruleName
  || rules.value.find((rule) => rule.id === testHitRuleId.value)?.name
  || ''
)
const testHitIsOtherRule = computed(() =>
  Boolean(testHitRuleId.value && editingId.value && testHitRuleId.value !== editingId.value)
)

function addTestHeader(name = '', value = '') {
  testHeaderRows.value.push({ name, value })
}

function addScenarioTestHeader() {
  addTestHeader('X-Mock-Scenario', 'pay-timeout')
}

function openTestLogs() {
  if (!testResult.value?.traceId) return
  router.push({
    path: route.meta.scoped
      ? `/p/${route.params.projectCode}/e/${route.params.envCode}/logs`
      : '/logs',
    query: { traceId: testResult.value.traceId, returnTo: route.path }
  })
}

function methodTag(method) {
  const map = { GET: 'success', POST: 'primary', PUT: 'warning', DELETE: 'danger', PATCH: 'info' }
  return map[method] || 'info'
}

function testStatusType(code) {
  if (code >= 200 && code < 300) return 'success'
  if (code >= 400) return 'danger'
  return 'warning'
}
</script>

<template>
  <div class="page" @keydown.esc="onEditorEscape">
    <PageHeader
      title="HTTP Mock"
      :subtitle="project
        ? `建规则、配返回、试跑都在本页完成 · 入口 ${entryBase}/** · 左侧仅显示当前环境`
        : '为 HTTP 请求配置 Mock 响应'"
    >
      <template #actions>
        <el-radio-group
          :model-value="rulesView"
          size="small"
          class="rules-view-switch"
          data-testid="rules-view-switch"
          title="「按接口」把同一 method + path 的规则收成 Case；「按规则」是原来的规则列表"
          @change="setRulesView"
        >
          <el-radio-button value="endpoint">按接口</el-radio-button>
          <el-radio-button value="rule">按规则</el-radio-button>
        </el-radio-group>
        <el-button v-if="returnTo" @click="router.push(returnTo)">返回来源</el-button>
        <el-button title="打开调用日志，并选中一条记录带入规则编辑器" @click="goLogs">从调用日志生成规则</el-button>
        <el-button
          :disabled="!canImportOpenApi"
          :title="openApiImportDisabledReason"
          @click="openOpenApiImport"
        >
          从文档导入
        </el-button>
        <el-dropdown @command="onAnalyzeCommand">
          <el-button :disabled="!project || !currentEnvironment">
            规则分析
          </el-button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="diagnostics">规则体检</el-dropdown-item>
              <el-dropdown-item command="expiry">到期提醒</el-dropdown-item>
              <el-dropdown-item command="duplicates" data-testid="analyze-duplicates">重复规则检测</el-dropdown-item>
              <el-dropdown-item command="contract-drift" data-testid="analyze-contract-drift">契约漂移检查</el-dropdown-item>
              <el-dropdown-item command="coverage">OpenAPI 覆盖率</el-dropdown-item>
              <el-dropdown-item command="contract">响应契约校验</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
        <el-dropdown @command="onExportCommand">
          <el-button :disabled="!project || !currentEnvironment" :loading="exporting">
            导出
          </el-button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="openapi">OpenAPI 3 文档</el-dropdown-item>
              <el-dropdown-item command="postman">Postman 集合</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
        <el-button :loading="loading" @click="loadRules">刷新</el-button>
        <el-button
          :disabled="!canOpenBatchMock"
          :title="batchMockDisabledReason || '一次生成一组 Mock 规则'"
          data-testid="batch-mock-entry"
          @click="openBatchWizard()"
        >
          批量 Mock
        </el-button>
        <el-button :type="editorMode ? 'default' : 'primary'" :disabled="!project || isProduction" @click="openCreate()">新建规则</el-button>
      </template>
    </PageHeader>

    <div v-if="project && currentEnvironment" class="env-status-line" :class="statusLineTone">
      <span class="env-status-kicker">{{ currentEnvironment.isDefault ? '默认环境' : '非默认环境' }}</span>
      <span>
        当前环境 <b>{{ currentEnvironment.name }}</b>
        <code class="mono">{{ currentEnvironment.code }}</code>
      </span>
      <span class="env-status-sep" aria-hidden="true">·</span>
      <span v-if="currentEnvironment.isDefault">
        仍须显式带 <code class="mono">X-Mock-Env: {{ currentEnvironment.code }}</code>，不会自动回退
      </span>
      <span v-else>
        请求必须显式带 <code class="mono">X-Mock-Env: {{ currentEnvironment.code }}</code>
      </span>
      <span class="env-status-sep" aria-hidden="true">·</span>
      <span>未命中返回 404，不透传真实后端</span>
    </div>

    <ProductionMockAlert :environment="currentEnvironment" />

    <el-alert
      v-if="emptyEnvironmentSuggestion"
      class="empty-environment-alert"
      type="warning"
      show-icon
      :closable="false"
      title="当前环境还没有任何规则"
    >
      <template #default>
        <span>
          请求不会自动落到其他环境，必须带 <code class="mono">X-Mock-Env</code>。
          项目的 <b>{{ emptyEnvironmentSuggestion.environment.name }}</b>
          <code class="mono">{{ emptyEnvironmentSuggestion.environment.code }}</code>
          有 {{ emptyEnvironmentSuggestion.count }} 条规则。
        </span>
        <el-button size="small" type="warning" plain class="empty-environment-switch" @click="switchToSuggestedEnvironment">
          切到 {{ emptyEnvironmentSuggestion.environment.code }}
        </el-button>
      </template>
    </el-alert>

    <el-alert
      v-if="faultSampleAlive"
      class="fault-sample-banner"
      type="warning"
      show-icon
      :closable="false"
      data-testid="fault-sample-banner"
      title="故障样例已就位：命中 /api/fault-sample 的请求将收不到响应体"
    >
      <template #default>
        <span>
          这是刚造的体验样例，只新增了这一条规则，其他规则不受影响；入口
          <code class="mono">{{ faultSampleUrl }}</code>（环境 {{ envCode(store.currentEnvironmentId) }}）。
        </span>
        <el-button size="small" plain class="fault-sample-action" @click="copyFaultSampleCurl">复制 curl</el-button>
        <el-button size="small" type="danger" plain class="fault-sample-action" @click="removeFaultSample">
          一键删除样例
        </el-button>
      </template>
    </el-alert>

    <HitTrendDialog
      v-model="trendDialog.visible"
      :project-id="store.currentId"
      :environment="currentEnvironment?.code || ''"
      :title="trendDialog.title"
      :rule-ids="trendDialog.ruleIds"
      :paths="trendDialog.paths"
      @open-logs="openCaseEvidenceLogs"
    />

    <EmptyState
      v-if="!project"
      title="还没有可用的项目"
      description="先创建项目与环境，再配置 HTTP Mock 规则。"
    >
      <template #actions>
        <el-button type="primary" @click="router.push('/projects')">前往项目与成员</el-button>
      </template>
    </EmptyState>

    <EndpointCasesWorkbench
      v-else-if="rulesView === 'endpoint'"
      :rules="rules"
      :project-id="store.currentId"
      :project-code="project?.code"
      :environment="currentEnvironment"
      :is-production="isProduction"
      :loading="loading"
      @changed="loadRules"
      @refresh="loadRules"
      @open-rule="openRuleFromCases"
      @open-impact="openImpact"
      @open-logs="openCaseEvidenceLogs"
      @open-trend="openCasesTrend"
      @edit-rule="(rule) => openEdit(rule, { editing: true })"
    />

    <div v-else class="rules-layout">
      <div v-if="listDrawerOpen" class="list-scrim" aria-hidden="true" @click="listDrawerOpen = false" />
      <aside class="rule-list-panel" :class="{ 'is-open': listDrawerOpen }">
        <div class="list-head">
          <div class="list-title">
            <b>规则列表</b>
            <span class="muted">{{ filteredRules.length }} / {{ rules.length }}</span>
          </div>
          <div class="list-head-actions">
            <el-button size="small" text class="list-close" @click="listDrawerOpen = false">关闭</el-button>
            <el-button size="small" :disabled="isProduction" @click="openCreate()">新建</el-button>
          </div>
        </div>

        <el-input
          v-model="searchKeyword"
          size="small"
          placeholder="搜索名称 / 路径 / 方法 / #ID"
          clearable
          class="list-search"
          @keyup.enter="applyFiltersNow"
          @clear="applyFiltersNow"
        />

        <div class="filter-row">
          <el-select v-model="statusFilter" size="small" class="filter-select" @change="applyFiltersNow">
            <el-option label="全部状态" value="all" />
            <el-option label="启用中" value="enabled" />
            <el-option label="已停用" value="disabled" />
            <el-option label="模板（不参与命中）" value="template" />
            <el-option label="已过期" value="expired" />
          </el-select>
          <el-select v-model="methodFilter" size="small" class="filter-select" @change="applyFiltersNow">
            <el-option label="全部方法" value="all" />
            <el-option
              v-for="m in ['GET', 'POST', 'PUT', 'DELETE', 'PATCH', 'HEAD', 'OPTIONS', 'ANY']"
              :key="m"
              :label="m"
              :value="m"
            />
          </el-select>
        </div>

        <div class="list-filter-foot">
          <span class="muted">{{ hasActiveRuleFilters ? '筛选已同步到地址栏' : '筛选条件会同步到地址栏' }}</span>
          <el-button link size="small" @click="copyRuleFilterLink">复制筛选链接</el-button>
        </div>

        <div class="list-batch">
          <el-checkbox
            :model-value="allSelected"
            :indeterminate="partiallySelected"
            :disabled="!filteredRules.length"
            @change="toggleSelectAll"
          >
            全选
          </el-checkbox>
          <template v-if="selectedRules.length">
            <span class="muted selected-count" data-testid="batch-selected-count">已选 {{ selectedRules.length }}</span>
            <el-button link size="small" :disabled="isProduction" @click="batchSetEnabled(true)">启用</el-button>
            <el-button link size="small" @click="batchSetEnabled(false)">停用</el-button>
            <el-button link size="small" @click="batchClone">复制</el-button>
            <el-button
              link
              size="small"
              :disabled="isProduction"
              :title="isProduction ? '生产环境禁止 Mock' : '为所选规则统一追加匹配条件'"
              data-testid="batch-open-conditions"
              @click="openBatchConditions"
            >
              加条件
            </el-button>
            <el-button
              link
              size="small"
              :disabled="isProduction"
              :title="isProduction ? '生产环境禁止 Mock' : '统一覆盖所选规则的响应'"
              data-testid="batch-open-response"
              @click="openBatchResponse"
            >
              改响应
            </el-button>
            <el-button link size="small" type="danger" @click="batchDelete">删除</el-button>
            <el-button link size="small" data-testid="batch-clear-selection" @click="clearRuleSelection">清空选择</el-button>
          </template>
          <span v-if="lastBatchUndo" class="undo-hint" data-testid="batch-undo-hint">
            <PtIcon name="refresh" :size="12" />
            刚完成的批量修改影响 {{ lastBatchUndo.affected }} 条，可回滚这批改动
            <el-button link size="small" data-testid="batch-open-undo" @click="openBatchUndo">预览回滚</el-button>
            <el-button link size="small" @click="lastBatchUndo = null">知道了</el-button>
          </span>
        </div>

        <div class="rule-list" v-loading="loading && rules.length > 0">
          <div v-if="loading && !rules.length" class="rule-list-skeleton" aria-busy="true" aria-label="正在加载规则">
            <div v-for="n in 6" :key="n" class="skeleton-row">
              <span class="skeleton-dot" />
              <span class="skeleton-line skeleton-method" />
              <span class="skeleton-line skeleton-path" />
              <span class="skeleton-line skeleton-name" />
            </div>
          </div>
          <ErrorState
            v-else-if="rulesError"
            title="规则加载失败"
            :message="rulesError"
            @retry="loadRules"
          />
          <template v-else-if="groupedRules.length">
            <div v-for="group in groupedRules" :key="group.key" class="rule-group">
              <div class="group-title">
                <span>{{ group.label }}</span>
                <span class="group-count">{{ group.rules.length }}</span>
                <span v-if="group.hint" class="group-hint">{{ group.hint }}</span>
              </div>
              <div
                v-for="rule in group.rules"
                :key="rule.id"
                class="rule-item"
                :data-rule-id="rule.id"
                :class="{ active: selectedRuleId === rule.id }"
                role="button"
                tabindex="0"
                :title="`#${rule.id} ${readableRuleName(rule)} · ${rule.method} ${rule.path}`"
                @click="selectRule(rule)"
                @keydown.enter="selectRule(rule)"
              >
                <el-checkbox
                  :model-value="isRuleSelected(rule)"
                  class="row-check"
                  @click.stop
                  @change="toggleRuleSelection(rule)"
                />
                <span
                  class="dot"
                  :class="isExpired(rule) ? 'dot-expired' : (rule.enabled ? 'dot-on' : 'dot-off')"
                  :title="isExpired(rule) ? '已过期' : (rule.enabled ? '启用中' : '已停用')"
                />
                <span
                  class="method-chip"
                  :class="`method-${(rule.method || 'GET').toLowerCase()}`"
                >{{ rule.method }}</span>
                <span class="path-text mono" :title="rule.path">{{ rule.path }}</span>
                <span class="name-text" :title="readableRuleName(rule)">{{ readableRuleName(rule) }}</span>
                <span
                  v-if="isWildcardRulePath(rule.path)"
                  class="rule-flag purple"
                  title="通配 · 覆盖该前缀下所有接口"
                >通配</span>
                <span v-if="rule.sourceIps" class="rule-flag" :title="`来源 IP：${rule.sourceIps}`">IP</span>
                <span v-if="rule.owner" class="rule-flag" :title="`责任人：${rule.owner}`">责 {{ rule.owner }}</span>
                <span v-if="rule.targetHost" class="rule-flag" :title="`出站目标：${rule.targetHost}`">出站</span>
                <span
                  v-if="rule.faultInjection"
                  class="rule-flag danger"
                  data-testid="rule-fault-flag"
                  :title="`故障注入：${describeFault(rule.faultInjection)}`"
                >{{ rule.faultInjection.mode === 'timeout' ? '超时' : '断连' }}</span>
                <span v-if="isExpired(rule)" class="rule-flag danger">过期</span>
                <span v-else-if="isTemplateRule(rule)" class="rule-flag warn" title="停用模板，不参与命中">模板</span>
                <span v-else-if="!rule.enabled" class="rule-flag">停用</span>
                <span v-else class="rule-flag is-on">启用</span>
                <el-dropdown
                  trigger="click"
                  class="row-more"
                  @command="(command) => onRowCommand(command, rule)"
                  @click.stop
                >
                  <button
                    type="button"
                    class="row-more-btn"
                    aria-label="规则操作"
                    title="规则操作"
                    @click.stop
                  >
                    <PtIcon name="more" :size="16" />
                  </button>
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item v-if="isWildcardRulePath(rule.path)" command="exact-exception">
                        <div class="row-menu-stack">
                          <span>加精确例外</span>
                          <small>为某个接口单独建精确规则</small>
                        </div>
                      </el-dropdown-item>
                      <el-dropdown-item command="impact" data-testid="row-menu-impact">
                        <div class="row-menu-stack">
                          <span>影响范围</span>
                          <small>谁在依赖这条规则、停用后谁接管</small>
                        </div>
                      </el-dropdown-item>
                      <el-dropdown-item command="trend">本规则时间趋势</el-dropdown-item>
                      <el-dropdown-item command="logs">查看本规则日志</el-dropdown-item>
                      <el-dropdown-item command="debug">去调试台</el-dropdown-item>
                      <el-dropdown-item v-if="isTemplateRule(rule)" command="activate-template">
                        从模板生成生效规则
                      </el-dropdown-item>
                      <el-dropdown-item command="clone" divided>复制规则</el-dropdown-item>
                      <el-dropdown-item command="delete">删除规则</el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
              </div>
            </div>
          </template>
          <EmptyState
            v-else
            :title="environmentRuleCount ? '没有匹配的规则' : '还没有 HTTP Mock 规则'"
            :description="environmentRuleCount
              ? '换个关键词或筛选条件，查看当前环境的其他规则。'
              : '用「批量 Mock」一次生成一组规则，或新建单条规则；未命中（含停用或到期）返回 404 NO_RULE。'"
          >
            <template #actions>
              <el-button
                v-if="!environmentRuleCount"
                type="primary"
                :disabled="!canOpenBatchMock"
                :title="batchMockDisabledReason || '按前缀或接口清单一次生成一组 Mock 规则'"
                data-testid="batch-mock-empty-entry"
                @click="openBatchWizard()"
              >
                批量 Mock（推荐）
              </el-button>
              <el-button v-if="!environmentRuleCount" :disabled="isProduction" @click="openCreate()">新建规则</el-button>
              <el-button
                v-if="!environmentRuleCount"
                :disabled="isProduction"
                :loading="faultSampleBusy"
                data-testid="fault-sample-empty-entry"
                title="只新增 1 条可随时删除的样例规则，不改动任何已有规则"
                @click="createFaultSample"
              >
                一键造超时/断连样例
              </el-button>
              <el-button v-if="!environmentRuleCount" :disabled="isProduction" @click="openOpenApiImport">导入文档</el-button>
              <el-button v-if="!environmentRuleCount" :disabled="isProduction" @click="startFromCurl">粘贴 curl</el-button>
              <el-button v-if="!environmentRuleCount" :loading="loading" @click="loadRules">刷新</el-button>
              <el-button v-if="environmentRuleCount" @click="clearRuleFilters">清空筛选</el-button>
            </template>
          </EmptyState>
        </div>
      </aside>

      <section class="rule-editor-panel">
        <div v-if="!editorMode" class="editor-placeholder" :class="{ 'has-log-detail': Boolean(activeRecentLogId) }">
          <div class="placeholder-main">
            <div class="blank-kicker">HTTP MOCK</div>
            <h2>三步完成一条 Mock</h2>
            <p class="blank-lede">请求、返回、试跑都在这一屏完成，不再来回切换标签页。</p>
            <ol class="blank-steps">
              <li>
                <span class="step-no">01</span>
                <div><b>定义请求</b><span>方法 + 路径，按需加 Header / Query / Body 条件</span></div>
              </li>
              <li>
                <span class="step-no">02</span>
                <div><b>配置返回</b><span>状态码、Content-Type、响应头与响应体，右侧实时预览</span></div>
              </li>
              <li>
                <span class="step-no">03</span>
                <div><b>试跑对照</b><span>真实请求走平台入口，直接看到命中规则、耗时与返回</span></div>
              </li>
            </ol>
            <div v-if="entryBase" class="blank-example mono">
              <span class="example-label">示例入口</span>
              <span>{{ entryBase }}/api/example</span>
              <span class="example-env">X-Mock-Env: {{ currentEnvironment?.code || 'dev' }}</span>
            </div>
            <div class="placeholder-actions">
              <el-button class="list-toggle" @click="listDrawerOpen = true">
                规则列表 · {{ filteredRules.length }}
              </el-button>
              <el-button :disabled="isProduction" @click="openCreate()">新建第一条规则</el-button>
            </div>
            <p class="placeholder-tip">停用或到期后，命中该路径的请求返回 404 NO_RULE，不会回落真实接口。</p>
          </div>
          <aside class="placeholder-rail" :class="{ 'has-log-detail': Boolean(activeRecentLogId) }">
            <div v-if="activeRecentLogId" class="log-workspace">
              <section class="placeholder-card log-workspace-list">
                <header class="rail-head">
                  <b>最近调用</b>
                  <button type="button" class="rail-link" @click="openSavedLogs">查看全部</button>
                </header>
                <p v-if="recentLoading" class="rail-empty">加载中…</p>
                <p v-else-if="recentLogsError" class="rail-empty">
                  调用记录加载失败：{{ recentLogsError }}
                  <button type="button" class="rail-link" @click="loadRecentLogs">重试</button>
                </p>
                <ul v-else-if="recentLogs.length" class="recent-list">
                  <li v-for="log in recentLogs" :key="log.id">
                    <button
                      type="button"
                      class="recent-item"
                      :class="{ 'is-active': String(activeRecentLogId) === String(log.id) }"
                      @click="openRecentLog(log)"
                    >
                      <span class="recent-time mono" :title="formatMoment(log.createdAt)">{{ formatClock(log.createdAt) }}</span>
                      <span class="recent-method mono">{{ log.httpMethod || 'GET' }}</span>
                      <span class="recent-path mono" :title="log.requestPath">{{ log.requestPath }}</span>
                      <span class="recent-status mono" :class="logStatusClass(log)">{{ logStatusCode(log) || '—' }}</span>
                      <span class="recent-flag" :class="log.matched ? 'is-hit' : 'is-miss'">{{ log.matched ? '命中' : '未命中' }}</span>
                    </button>
                  </li>
                </ul>
                <p v-else class="rail-empty">当前环境还没有调用记录。试跑一次或从外部请求后，这里会显示最近命中情况。</p>
              </section>
              <HttpLogDetailPanel
                :log="recentLogDetail"
                :loading="recentLogDetailLoading"
                :error="recentLogDetailError"
                :project-code="project?.code || ''"
                @close="closeRecentLog"
                @retry="retryRecentLogDetail"
              />
            </div>
            <template v-else>
              <section class="placeholder-card">
                <header class="rail-head">
                  <b>最近调用</b>
                  <button type="button" class="rail-link" @click="openSavedLogs">查看全部</button>
                </header>
                <p v-if="recentLoading" class="rail-empty">加载中…</p>
                <p v-else-if="recentLogsError" class="rail-empty">
                  调用记录加载失败：{{ recentLogsError }}
                  <button type="button" class="rail-link" @click="loadRecentLogs">重试</button>
                </p>
                <ul v-else-if="recentLogs.length" class="recent-list">
                  <li v-for="log in recentLogs" :key="log.id">
                    <button
                      type="button"
                      class="recent-item"
                      :class="{ 'is-active': String(activeRecentLogId) === String(log.id) }"
                      @click="openRecentLog(log)"
                    >
                      <span class="recent-time mono" :title="formatMoment(log.createdAt)">{{ formatClock(log.createdAt) }}</span>
                      <span class="recent-method mono">{{ log.httpMethod || 'GET' }}</span>
                      <span class="recent-path mono" :title="log.requestPath">{{ log.requestPath }}</span>
                      <span class="recent-status mono" :class="logStatusClass(log)">{{ logStatusCode(log) || '—' }}</span>
                      <span class="recent-flag" :class="log.matched ? 'is-hit' : 'is-miss'">{{ log.matched ? '命中' : '未命中' }}</span>
                    </button>
                  </li>
                </ul>
                <p v-else class="rail-empty">当前环境还没有调用记录。试跑一次或从外部请求后，这里会显示最近命中情况。</p>
              </section>
              <section v-if="placeholderCurl" class="placeholder-card">
                <header class="rail-head">
                  <b>示例请求</b>
                  <span class="muted rail-note">可直接复制</span>
                </header>
                <pre class="rail-curl mono">{{ placeholderCurl }}</pre>
                <el-button size="small" @click="writeCurl(placeholderCurl, '示例 curl 已复制')">复制 curl</el-button>
              </section>
            </template>
          </aside>
        </div>

        <template v-else>
          <header class="editor-head" :class="{ 'is-conclusion': isConclusionView }">
            <div v-if="isConclusionView" class="rule-conclusion">
              <div class="conclusion-line">
                <span class="method-chip" :class="`method-${(form.method || 'GET').toLowerCase()}`">{{ form.method }}</span>
                <code class="conclusion-path">{{ form.path || '/' }}</code>
                <PtBadge :tone="ruleStateBadge.tone">{{ ruleStateBadge.label }}</PtBadge>
              </div>
              <p class="conclusion-meta">
                <span>{{ envName(form.environmentId) }} <code class="mono">{{ envCode(form.environmentId) }}</code></span>
                <span class="conclusion-sep" aria-hidden="true">·</span>
                <span v-if="isRuleView">最近命中 {{ lastHitLabel }}</span>
                <span v-else>刚刚保存 · {{ createSuccess?.environmentName || createSuccess?.environment }}</span>
                <span class="conclusion-sep" aria-hidden="true">·</span>
                <span class="mono">#{{ createSuccess?.id || editingId }}</span>
              </p>
            </div>
            <div v-else-if="isCreateMode" class="editor-title">
              <div class="editor-title-line">
                <h2>{{ form.path ? `${form.method} ${form.path}` : '新建 HTTP 规则' }}</h2>
                <PtBadge tone="warn">草稿</PtBadge>
              </div>
              <p>{{ editorSubtitle }} · 名称可选，留空按路径自动生成</p>
            </div>
            <div v-else class="editor-title">
              <div class="editor-title-line">
                <EditableTitle
                  ref="titleRef"
                  v-model="form.name"
                  :fallback="editorTitle"
                  :invalid="Boolean(errors.name)"
                  placeholder="例如：用户详情 - 固定返回"
                  input-width="420px"
                  class="editor-name"
                />
                <span v-if="currentRule" class="rule-id mono" title="规则 ID">#{{ currentRule.id }}</span>
                <PtBadge :tone="ruleStateBadge.tone">{{ ruleStateBadge.label }}</PtBadge>
              </div>
              <p>{{ editorSubtitle }}</p>
            </div>
            <div class="editor-actions">
              <el-button size="small" class="list-toggle" @click="listDrawerOpen = true">
                规则列表 · {{ filteredRules.length }}
              </el-button>
              <template v-if="isRuleView">
                <el-button
                  type="primary"
                  size="small"
                  :loading="testing"
                  data-testid="rule-run"
                  @click="saveAndRunTest"
                >试跑</el-button>
                <el-button size="small" @click="copyRuleLink">复制规则链接</el-button>
                <el-button size="small" @click="startEdit">编辑规则</el-button>
                <el-button size="small" @click="dismissEditor">收起</el-button>
              </template>
              <template v-else>
                <el-button v-if="isCreateMode" size="small" @click="openCurlPaste">
                  粘贴 curl
                </el-button>
                <el-button
                  v-else
                  size="small"
                  :disabled="dirty"
                  :title="dirty ? '先保存或重置修改，再查看结论' : ''"
                  @click="backToView"
                >查看结论</el-button>
                <el-button size="small" @click="dismissEditor">收起</el-button>
              </template>
              <el-dropdown v-if="currentRule" trigger="click" @command="onEditorCommand">
                <el-button size="small">更多</el-button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item v-if="isRuleView" command="toggle-enabled">
                      {{ currentRule.enabled ? '停用规则' : '启用规则' }}
                    </el-dropdown-item>
                    <el-dropdown-item command="version">版本历史</el-dropdown-item>
                    <el-dropdown-item command="impact" data-testid="editor-menu-impact">影响范围</el-dropdown-item>
                    <el-dropdown-item command="copy-rule-link" divided>复制规则链接</el-dropdown-item>
                    <el-dropdown-item command="copy-url">复制地址</el-dropdown-item>
                    <el-dropdown-item command="copy-curl">复制 curl</el-dropdown-item>
                    <el-dropdown-item command="copy-fetch">复制 fetch</el-dropdown-item>
                    <el-dropdown-item command="debug">去调试台</el-dropdown-item>
                    <el-dropdown-item command="clone" divided>复制规则</el-dropdown-item>
                    <el-dropdown-item command="delete">删除规则</el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </div>
          </header>

          <nav v-if="isCreateMode && !isCreateSuccess" class="create-steps" aria-label="新建规则步骤">
            <button
              v-for="step in [
                { no: 1, title: '填路径', desc: '方法与路径' },
                { no: 2, title: '配返回', desc: '状态码与响应体' },
                { no: 3, title: '保存试跑', desc: '生效并验证' }
              ]"
              :key="step.no"
              type="button"
              class="create-step"
              :class="{
                'is-active': createStep === step.no,
                'is-done': createStep > step.no,
                'is-blocked': step.no > 1 && !form.path.trim()
              }"
              :aria-current="createStep === step.no ? 'step' : undefined"
              :disabled="step.no > 1 && !form.path.trim()"
              @click="goCreateStep(step.no)"
            >
              <span class="create-step-no">
                <PtIcon v-if="createStep > step.no" name="check" :size="13" />
                <template v-else>{{ step.no }}</template>
              </span>
              <span class="create-step-copy">
                <b>{{ step.title }}</b>
                <small>{{ step.desc }}</small>
              </span>
            </button>
          </nav>

          <el-alert
            v-if="currentRule && isTemplateRule(currentRule)"
            class="template-rule-alert"
            type="info"
            show-icon
            :closable="false"
            title="这是一条停用模板，不参与命中"
          >
            <template #default>
              模板只用来复用配置。需要它响应流量时，请使用「从模板生成生效规则」，生成后再按需调整条件与优先级。
              <el-button size="small" plain class="template-rule-action" @click="activateTemplate(currentRule)">
                从模板生成生效规则
              </el-button>
            </template>
          </el-alert>

          <div v-if="contextLog" class="context-banner">
            <div class="context-main">
              <span class="context-kicker">从调用日志预填</span>
              <span class="mono context-target">
                #{{ contextLog.id }} {{ contextLog.httpMethod }} {{ contextLog.requestPath }}
              </span>
              <span class="muted">
                {{ contextLog.environment || '默认环境' }}
                <template v-if="contextLog.createdAt"> · {{ formatMoment(contextLog.createdAt) }}</template>
              </span>
            </div>
            <div class="context-actions">
              <el-button v-if="returnTo" size="small" text type="primary" @click="openContextReturn">
                回到日志
              </el-button>
              <el-button size="small" text @click="contextLog = null">隐藏</el-button>
            </div>
          </div>

          <el-alert
            v-if="saveFailure"
            class="save-failure-alert"
            type="error"
            show-icon
            :closable="true"
            title="规则没有保存"
            :description="saveFailure"
            @close="saveFailure = ''"
          />

          <div v-if="showSavedBanner && !isCreateSuccess" class="saved-banner" :class="{ 'is-off': !savedBanner.enabled }">
            <div class="saved-main">
              <span class="saved-dot" aria-hidden="true" />
              <div class="saved-copy">
                <div class="saved-title">
                  规则{{ savedBanner.enabled ? '已生效' : '已保存（停用）' }}
                  <span class="muted">
                    {{ savedBanner.environmentName || savedBanner.environment }}
                    <template v-if="savedBanner.expiresAt"> · {{ formatExpiry(savedBanner.expiresAt) }} 到期</template>
                    <template v-else> · 永久有效</template>
                  </span>
                </div>
                <div class="saved-url mono">{{ savedBanner.url }}</div>
              </div>
            </div>
            <div class="saved-actions">
              <el-button size="small" data-testid="saved-copy-url" @click="copySavedSnippet('url')">复制 URL</el-button>
              <el-button size="small" data-testid="saved-copy-curl" @click="copySavedSnippet('curl')">复制 curl</el-button>
              <el-button size="small" data-testid="saved-copy-fetch" @click="copySavedSnippet('fetch')">复制 fetch</el-button>
              <el-button size="small" @click="openSavedLogs">查看日志</el-button>
              <el-button size="small" text @click="dismissSaved">收起</el-button>
            </div>
          </div>

          <div class="editor-body" :class="{ 'is-conclusion': isRuleView || isCreateSuccess, 'has-log-detail': Boolean(activeRecentLogId) }">
            <div v-if="isCreateSuccess" class="editor-form">
              <section class="create-success" data-testid="create-success">
                <header class="success-head">
                  <span class="success-mark" aria-hidden="true"><PtIcon name="check" :size="16" /></span>
                  <div class="success-copy">
                    <h3>规则已生效</h3>
                    <p>接下来发一次请求验证，或查看日志确认命中。</p>
                  </div>
                  <PtBadge tone="ok">{{ createSuccess.environmentName || createSuccess.environment }}</PtBadge>
                </header>
                <div class="success-route">
                  <span class="method-chip" :class="`method-${(form.method || 'GET').toLowerCase()}`">{{ form.method }}</span>
                  <code class="mono success-url">{{ createSuccess.url }}</code>
                  <el-button size="small" data-testid="success-copy-url" @click="copySavedSnippet('url')">复制 URL</el-button>
                  <el-button size="small" data-testid="success-copy-curl" @click="copySavedSnippet('curl')">复制 curl</el-button>
                </div>
                <div class="success-suggestions">
                  <button type="button" class="success-suggestion is-primary" :disabled="testing" @click="runTest">
                    <span class="suggestion-kicker">下一步</span>
                    <b>发一次请求</b>
                    <span>{{ testing ? '正在发送…' : '走平台入口验证命中与响应' }}</span>
                  </button>
                  <button type="button" class="success-suggestion" @click="openSavedLogs">
                    <span class="suggestion-kicker">核对</span>
                    <b>查看日志</b>
                    <span>定位 Trace、耗时与命中规则</span>
                  </button>
                </div>
                <div v-if="testResult" class="success-result">
                  <PtBadge :type="testStatusType(testResult.status)">{{ testResult.status }}</PtBadge>
                  <span class="muted">{{ testResult.durationMs }} ms</span>
                  <span v-if="testHitRuleId" class="match-state is-hit">命中 #{{ testHitRuleId }}</span>
                  <span v-else class="match-state is-miss">未命中规则</span>
                </div>
                <footer class="success-foot">
                  <el-button text @click="continueEditing">继续编辑这条规则</el-button>
                  <el-button text @click="openCreate()">再建一条</el-button>
                </footer>
              </section>
            </div>

            <div v-else-if="isRuleView" class="editor-form">
              <section class="view-summary">
                <header class="view-summary-head">
                  <div>
                    <span class="view-kicker">只读结论</span>
                    <h3>这条规则会怎样响应</h3>
                  </div>
                  <el-button size="small" @click="startEdit">编辑规则</el-button>
                </header>
                <div class="view-block">
                  <span class="view-label">匹配条件</span>
                  <div v-if="viewConditionChips.length" class="view-chips">
                    <span v-for="chip in viewConditionChips" :key="chip" class="view-chip mono">{{ chip }}</span>
                  </div>
                  <p v-else class="muted view-empty">没有额外条件，方法与路径一致即命中。</p>
                </div>
                <div class="view-grid">
                  <div class="view-block">
                    <span class="view-label">返回</span>
                    <p class="view-strong">{{ form.statusCode }} · {{ form.contentType || '未设置 Content-Type' }}</p>
                    <p class="muted">{{ previewBytes }} B<template v-if="form.delayMs > 0"> · 延迟 {{ form.delayMs }} ms</template><template v-if="faultText"> · {{ faultText }}</template></p>
                  </div>
                  <div class="view-block">
                    <span class="view-label">优先级 / 有效期</span>
                    <p class="view-strong">优先级 {{ form.priority }}</p>
                    <p class="muted">{{ currentRule?.expiresAt ? `${formatExpiry(currentRule.expiresAt)} 到期` : '永久有效' }}</p>
                  </div>
                </div>
                <pre class="view-body mono">{{ previewBody }}</pre>
                <p class="view-hint">需要改路径、条件或返回？点「编辑规则」进入编辑；试跑只验证当前已保存的配置。</p>
              </section>
            </div>

            <div v-else class="editor-form">
              <section v-if="!isCreateMode || createStep === 1" class="form-card">
                <header class="form-card-head">
                  <span class="step-no">01</span>
                  <div class="form-card-title">
                    <h3>请求</h3>
                    <p>命中这条规则需要满足的条件</p>
                  </div>
                  <span class="condition-count">{{ matchConditionCount }} 个条件</span>
                </header>

                <el-form label-position="top" @submit.prevent>
                  <div class="endpoint-grid">
                    <el-form-item label="方法">
                      <el-select v-model="form.method" class="method-select">
                        <el-option
                          v-for="m in ['GET', 'POST', 'PUT', 'DELETE', 'PATCH', 'HEAD', 'OPTIONS', 'ANY']"
                          :key="m"
                          :label="m"
                          :value="m"
                        />
                      </el-select>
                    </el-form-item>
                    <el-form-item label="路径" required :error="pathInlineError">
                      <el-input
                        ref="pathInputRef"
                        v-model="form.path"
                        class="mono path-input"
                        placeholder="例如 /pay，或 /api/users/**"
                        @input="errors.path = ''"
                        @blur="onPathBlur"
                      />
                      <div v-if="exactExceptionRule" class="exact-exception-banner">
                        <div class="exact-exception-line">
                          <span class="exact-exception-kicker">加精确例外</span>
                          <span class="mono exact-exception-preview">{{ exactExceptionPreviewText }}</span>
                        </div>
                        <p class="exact-exception-hint">
                          为某个接口单独建精确规则；保存后请求优先命中本规则，其余前缀请求仍命中原来的通配规则。
                        </p>
                        <el-button link size="small" @click="clearExactException">取消例外</el-button>
                      </div>
                      <div class="path-batch-link">
                        <el-button
                          link
                          type="primary"
                          size="small"
                          :disabled="isProduction"
                          @click="openBatchFromPath"
                        >
                          想一次覆盖整个前缀？用「批量 Mock」
                        </el-button>
                      </div>
                    </el-form-item>
                    <el-form-item label="环境" required :error="errors.environmentId">
                      <el-select
                        v-model="form.environmentId"
                        placeholder="选择环境"
                        @change="errors.environmentId = ''"
                      >
                        <el-option
                          v-for="env in environments"
                          :key="env.id"
                          :label="`${env.name} (${env.code})`"
                          :value="env.id"
                        />
                      </el-select>
                    </el-form-item>
                  </div>

                  <div class="endpoint-url mono">
                    <span class="url-method">{{ previewMethod }}</span>
                    <span class="url-text">{{ previewUrl || '填写路径后显示完整入口' }}</span>
                    <span class="url-hint">支持 * 单段、** 多段、{id} 占位</span>
                  </div>

                  <el-form-item v-if="isCreateMode" label="规则名称（可选）" class="rule-name-item">
                    <el-input
                      v-model="form.name"
                      placeholder="例如：订单查询；留空按路径自动命名"
                      maxlength="120"
                      data-testid="rule-name-input"
                    />
                    <div class="field-hint">只影响列表显示；留空会按路径自动生成「pay 接口」这样的名称。</div>
                  </el-form-item>

                  <el-form-item label="责任人（可选）" class="rule-owner-item">
                    <el-input
                      v-model="form.owner"
                      placeholder="工号 / 姓名 / 邮箱，例如 zhangwei 或 张三"
                      maxlength="64"
                      data-testid="rule-owner-input"
                      @input="errors.owner = ''"
                    />
                    <div class="field-hint">
                      用于到期提醒按责任人分组；留空时回退到环境责任人 / 项目负责人。改责任人不会写入规则版本。
                    </div>
                  </el-form-item>

                  <div v-if="isCreateMode && createStep === 1 && !form.path.trim()" class="example-card">
                    <div class="example-copy">
                      <span class="example-kicker">最小路径示例</span>
                      <code class="mono">POST /pay → 200 JSON</code>
                      <small>先填路径就能保存；返回体稍后在第 2 步调整。</small>
                    </div>
                    <el-button size="small" data-testid="use-minimal-example" @click="applyMinimalExample()">
                      带入示例
                    </el-button>
                  </div>

                  <el-collapse v-model="matchOpen" class="form-collapse">
                    <el-collapse-item name="match">
                      <template #title>
                        <span class="collapse-title">
                          匹配条件
                          <em>Header / Query / Body 全部满足才命中，可选</em>
                        </span>
                        <span class="collapse-meta">{{ matchConditionCount }} 个</span>
                      </template>

                      <div class="condition-block">
                        <div class="condition-head">
                          <b>Header 条件</b>
                          <span class="condition-note">全部满足才命中</span>
                          <el-button link type="primary" size="small" @click="addRow(headerRows)">
                            + 添加
                          </el-button>
                        </div>
                        <div v-if="!headerRows.length" class="condition-empty">未设置，Header 不限</div>
                        <div v-for="(row, index) in headerRows" :key="`h-${index}`" class="condition-row">
                          <el-input v-model="row.name" placeholder="Header 名" />
                          <span class="condition-eq">=</span>
                          <el-input v-model="row.value" placeholder="值；* 表示只需存在" />
                          <button type="button" class="icon-btn" aria-label="删除 Header 条件" @click="removeRow(headerRows, index)">
                            ×
                          </button>
                        </div>
                      </div>

                      <div class="condition-block">
                        <div class="condition-head">
                          <b>Query 条件</b>
                          <span class="condition-note">全部满足才命中</span>
                          <el-button link type="primary" size="small" @click="addRow(queryRows)">
                            + 添加
                          </el-button>
                        </div>
                        <div v-if="!queryRows.length" class="condition-empty">未设置，Query 不限</div>
                        <div v-for="(row, index) in queryRows" :key="`q-${index}`" class="condition-row">
                          <el-input v-model="row.name" placeholder="参数名" />
                          <span class="condition-eq">=</span>
                          <el-input v-model="row.value" placeholder="值；* 表示只需存在" />
                          <button type="button" class="icon-btn" aria-label="删除 Query 条件" @click="removeRow(queryRows, index)">
                            ×
                          </button>
                        </div>
                      </div>

                      <div class="condition-block">
                        <div class="condition-head">
                          <b>Body 条件</b>
                          <span class="condition-note">GET / HEAD 可留空</span>
                          <el-select v-model="form.bodyMatchType" size="small" class="condition-type">
                        <el-option label="不匹配" value="NONE" />
                        <el-option label="完全相等" value="EXACT" />
                        <el-option label="包含子串" value="CONTAINS" />
                        <el-option label="JSON 子集" value="JSON" />
                      </el-select>
                    </div>
                    <div v-if="form.bodyMatchType === 'JSON'" class="json-format-tools">
                      <el-button
                        size="small"
                        link
                        type="primary"
                        title="格式化为 2 空格缩进；失焦或粘贴时也会自动格式化"
                        @mousedown.prevent
                        @click="bodyMatchValueJson.format"
                      >格式化</el-button>
                    </div>
                    <el-input
                      v-if="form.bodyMatchType !== 'NONE'"
                      v-model="form.bodyMatchValue"
                      type="textarea"
                      :rows="4"
                      class="mono"
                      data-field="body-match-value"
                      placeholder='EXACT / CONTAINS 填文本；JSON 填子集对象，如 {"user":{"name":"alice"}}'
                      @input="errors.bodyMatchValue = ''"
                      @blur="bodyMatchValueJson.onBlur"
                      @paste="bodyMatchValueJson.onPaste"
                    />
                    <div v-if="errors.bodyMatchValue || bodyMatchError()" class="field-error">
                      {{ errors.bodyMatchValue || bodyMatchError() }}
                    </div>
                  </div>

                      <el-collapse v-model="matchBodyAdvancedOpen" class="form-collapse match-body-advanced">
                        <el-collapse-item name="matchBody">
                          <template #title>
                            <span class="collapse-title">
                              高级：JSON 字段条件（matchBody）
                              <em>旧版入口，按字段、比较方式、值逐项填写</em>
                            </span>
                            <span class="collapse-meta">
                              {{ matchBodyRows.length ? `${matchBodyRows.length} 条` : '未设置' }}
                            </span>
                          </template>
                          <div class="condition-block">
                            <div class="condition-head">
                              <b>字段条件</b>
                              <span class="condition-note">全部满足才命中</span>
                              <el-button link type="primary" size="small" @click="addMatchBodyRow">
                                + 添加字段
                              </el-button>
                            </div>
                            <div v-if="!matchBodyRows.length" class="condition-empty">
                              未设置。示例：order.amount 大于等于 1000；buyer.vip 等于 true；
                              优惠券字段存在。字段路径支持 order.amount 与 items[0].sku。
                            </div>
                            <div v-else class="match-body-table">
                              <div class="match-body-head" aria-hidden="true">
                                <span>字段名</span>
                                <span>比较方式</span>
                                <span>值</span>
                                <span />
                              </div>
                              <div
                                v-for="(row, index) in matchBodyRows"
                                :key="row.key"
                                class="match-body-row"
                                :class="{ 'has-error': Boolean(matchBodyRowProblem(row)) }"
                              >
                                <el-input
                                  v-model="row.path"
                                  size="small"
                                  class="mono"
                                  placeholder="如 amount 或 order.amount"
                                  @input="syncMatchBodyText"
                                />
                                <el-select
                                  v-model="row.operator"
                                  size="small"
                                  @change="changeMatchBodyOperator(row)"
                                >
                                  <el-option
                                    v-for="operator in MATCH_BODY_OPERATORS"
                                    :key="operator.value"
                                    :label="operator.label"
                                    :value="operator.value"
                                  />
                                </el-select>
                                <el-select
                                  v-if="row.operator === 'exists'"
                                  v-model="row.valueText"
                                  size="small"
                                  @change="row.omitValue = false; syncMatchBodyText()"
                                >
                                  <el-option label="存在" value="true" />
                                  <el-option label="不存在" value="false" />
                                </el-select>
                                <el-input
                                  v-else
                                  v-model="row.valueText"
                                  size="small"
                                  class="mono"
                                  :placeholder="row.operator === 'regex' ? '正则表达式' : '比较值'"
                                  @input="syncMatchBodyText"
                                />
                                <button
                                  type="button"
                                  class="icon-btn"
                                  aria-label="删除字段条件"
                                  @click="removeMatchBodyRow(index)"
                                >
                                  ×
                                </button>
                                <p v-if="matchBodyRowProblem(row)" class="field-error match-body-row-error">
                                  {{ matchBodyRowProblem(row) }}
                                </p>
                              </div>
                            </div>
                            <div class="field-hint">
                              表格与下方 JSON 双向同步；保存时写入后端 matchBody。路径支持嵌套
                              order.amount 与数组 items[0].sku，与 Header、Query、bodyMatchType
                              等条件同时满足才命中。
                            </div>
                            <div class="match-body-raw" data-field="match-body-json">
                              <label class="match-body-raw-label" for="match-body-json-input">
                                JSON 文本（可与上表互相修改）
                              </label>
                              <el-input
                                id="match-body-json-input"
                                v-model="form.matchBodyText"
                                type="textarea"
                                :rows="5"
                                class="mono"
                                placeholder='[{"path":"amount","operator":"gte","value":1000}]'
                                @input="onMatchBodyTextInput"
                              />
                            </div>
                            <div v-if="errors.matchBody || validateMatchBody(form.matchBodyText)" class="field-error">
                              {{ errors.matchBody || validateMatchBody(form.matchBodyText) }}
                            </div>
                          </div>
                        </el-collapse-item>
                      </el-collapse>

                      <div class="condition-block">
                        <div class="condition-head">
                          <b>条件匹配（逐项填）</b>
                          <span class="condition-note">来源 + 字段 + 算子 + 值，全部满足才命中</span>
                          <el-button link type="primary" size="small" @click="addConditionRow">
                            + 添加
                          </el-button>
                        </div>
                        <div v-if="!conditionRows.length" class="condition-empty">
                          未设置。示例：Header X-Channel 等值 blue；Query scene 正则 ^pay_；
                          Body $.order.amount 等值 1000
                        </div>
                        <div
                          v-for="(row, index) in conditionRows"
                          :key="`c-${index}`"
                          class="condition-row condition-row-ops"
                          :class="{ 'has-error': showConditionErrors && Boolean(conditionRowError(row)) }"
                          :data-condition-index="index"
                        >
                          <el-select v-model="row.source" size="small" @change="errors.matchConditions = ''">
                            <el-option
                              v-for="source in conditionSources"
                              :key="source.value"
                              :label="source.label"
                              :value="source.value"
                            />
                          </el-select>
                          <el-input
                            v-if="row.source !== 'GRAPHQL_OPERATION'"
                            v-model="row.field"
                            placeholder="字段名 / JSONPath"
                            @input="errors.matchConditions = ''"
                          />
                          <span v-else class="condition-field-skipped">操作名自动解析</span>
                          <el-select v-model="row.operator" size="small" @change="errors.matchConditions = ''">
                            <el-option
                              v-for="operator in conditionOperators"
                              :key="operator.value"
                              :label="operator.label"
                              :value="operator.value"
                            />
                          </el-select>
                          <el-input
                            v-model="row.value"
                            :disabled="!conditionValueRequired(row.operator)"
                            :placeholder="conditionValueRequired(row.operator) ? '比较值 / 正则' : '无需填写'"
                            @input="errors.matchConditions = ''"
                          />
                          <button
                            type="button"
                            class="icon-btn"
                            aria-label="删除条件"
                            @click="removeConditionRow(index)"
                          >
                            ×
                          </button>
                          <p
                            v-if="showConditionErrors && conditionRowError(row)"
                            class="field-error condition-row-error"
                          >
                            {{ conditionRowError(row) }}
                          </p>
                        </div>
                        <div class="field-hint">
                          Header / Query 字段名不区分大小写；Body 使用 JSONPath 子集：
                          $.order.amount、items[0].sku、$['a.b']；GraphQL 操作按请求里的
                          operationName / query 文本解析（匿名操作为空名，无需填字段名）。
                          条件之间按 AND 组合，不满足时直接返回 404，不会回落到其他规则。
                        </div>
                        <div v-if="errors.matchConditions || matchConditionsError()" class="field-error">
                          {{ errors.matchConditions || matchConditionsError() }}
                        </div>
                      </div>
                    </el-collapse-item>
                  </el-collapse>

                  <el-collapse v-model="advancedOpen" class="form-collapse">
                    <el-collapse-item name="advanced" title="高级匹配：出站目标 / 来源 IP">
                      <el-form-item label="目标服务（出站拦截）" :error="errors.targetHost || targetHostError(form.targetHost)">
                        <el-input
                          v-model="form.targetHost"
                          class="mono"
                          data-field="target-host"
                          placeholder="api.example.com、api.example.com:8443、*.example.com、[::1]:8080"
                          @input="errors.targetHost = ''"
                        />
                        <div class="field-hint">
                          探针只改写发往该主机的请求；留空表示只匹配平台入口。
                        </div>
                      </el-form-item>
                      <el-form-item label="来源 IP / CIDR" :error="errors.sourceIps || ipSpecError(form.sourceIps)">
                        <el-input
                          v-model="form.sourceIps"
                          class="mono"
                          data-field="source-ips"
                          placeholder="127.0.0.1、10.0.0.0/8、192.168.1.10,192.168.1.11"
                          @input="errors.sourceIps = ''"
                        />
                        <div class="field-hint">
                          按服务端 TCP 来源地址匹配，不信任 X-Forwarded-For；留空不限来源。
                        </div>
                      </el-form-item>
                    </el-collapse-item>
                  </el-collapse>
                </el-form>
              </section>

              <section v-if="!isCreateMode || createStep === 2" class="form-card">
                <header class="form-card-head">
                  <span class="step-no">02</span>
                  <div class="form-card-title">
                    <h3>返回</h3>
                    <p>命中后原样返回给调用方</p>
                  </div>
                  <span class="response-chip" :class="{ 'is-error': responseJsonError }">
                    {{ responseJsonError ? 'JSON 有误' : `${form.statusCode} · ${previewBytes} B` }}
                  </span>
                </header>

                <el-form label-position="top" @submit.prevent>
                  <div class="response-grid">
                    <el-form-item label="状态码">
                      <el-input-number v-model="form.statusCode" :min="100" :max="599" class="full" />
                    </el-form-item>
                    <el-form-item label="Content-Type">
                      <el-input v-model="form.contentType" class="mono" />
                    </el-form-item>
                  </div>
                  <el-form-item label="响应体" :error="errors.responseBody">
                    <div class="json-format-tools">
                      <el-button
                        size="small"
                        link
                        type="primary"
                        title="格式化为 2 空格缩进；失焦或粘贴时也会自动格式化"
                        @mousedown.prevent
                        @click="responseBodyJson.format"
                      >格式化</el-button>
                    </div>
                    <el-input
                      v-model="form.responseBody"
                      type="textarea"
                      :rows="12"
                      class="mono"
                      data-field="response-body"
                      placeholder='{"ok": true}'
                      @input="errors.responseBody = ''"
                      @blur="responseBodyJson.onBlur"
                      @paste="responseBodyJson.onPaste"
                    />
                    <div class="body-foot">
                      <span v-if="responseJsonError" class="field-error">{{ responseJsonError }}</span>
                      <span v-else class="muted">右侧实时预览最终返回，语法错误会就地提示。</span>
                      <span class="muted" :class="{ 'field-error': responseBodyOverLimit }">
                        {{ previewBytes }} B<span v-if="responseBodyOverLimit"> · 超过 10MB 上限</span>
                      </span>
                    </div>
                    <p class="muted token-hint" v-pre>
                      动态占位：{{random.uuid}} {{random.int:1:100}} {{now}} {{seq}} ·
                      请求上下文：{{request.method}} {{request.path}} {{request.pathvar.id}}
                      {{request.query.x}} {{request.header.X-Demo}} {{request.body}}
                    </p>
                    <div class="token-chips" data-testid="token-chips">
                      <span class="muted">点击插入：</span>
                      <button
                        v-for="chip in TOKEN_CHIPS"
                        :key="chip"
                        type="button"
                        class="token-chip mono"
                        :data-token="chip"
                        data-testid="token-chip"
                        title="插入到响应体光标位置"
                        @mousedown.prevent
                        @click="insertToken(chip)"
                      >{{ chip }}</button>
                    </div>
                  </el-form-item>

                  <el-collapse v-model="responseMoreOpen" class="form-collapse">
                    <el-collapse-item name="response-headers">
                      <template #title>
                        <span class="collapse-title">
                          额外响应头
                          <em>可选，可重复同名，自动带上 Content-Type</em>
                        </span>
                        <span class="collapse-meta">{{ responseHeaderRows.length }} 个</span>
                      </template>
                      <div class="condition-block">
                        <div class="condition-head">
                          <b>响应头</b>
                          <span class="condition-note">可选，可重复同名</span>
                          <el-button link type="primary" size="small" @click="addRow(responseHeaderRows)">
                            + 添加
                          </el-button>
                        </div>
                        <div v-if="!responseHeaderRows.length" class="condition-empty">
                          未设置额外响应头，将自动带上 Content-Type。
                        </div>
                        <div v-for="(row, index) in responseHeaderRows" :key="`rh-${index}`" class="condition-row">
                          <el-input v-model="row.name" placeholder="Header 名称，如 Set-Cookie" />
                          <span class="condition-eq">:</span>
                          <el-input v-model="row.value" placeholder="Header 值" />
                          <button type="button" class="icon-btn" aria-label="删除响应头" @click="removeRow(responseHeaderRows, index)">
                            ×
                          </button>
                        </div>
                      </div>
                    </el-collapse-item>
                    <el-collapse-item name="fault">
                      <template #title>
                        <span class="collapse-title">
                          故障注入
                          <em>模拟下游变慢 / 超时 / 断连，只影响命中本规则的请求</em>
                        </span>
                        <span class="collapse-meta">{{ faultPresetLabel }}</span>
                      </template>
                      <div class="fault-block">
                        <div class="fault-presets" role="group" aria-label="响应方式预设">
                          <button
                            v-for="preset in RESPONSE_PRESETS"
                            :key="preset.value"
                            type="button"
                            class="fault-preset"
                            :class="{ 'is-active': responsePreset === preset.value }"
                            :disabled="isProduction"
                            :aria-pressed="responsePreset === preset.value"
                            :data-testid="`fault-preset-${preset.value}`"
                            @click="applyResponsePreset(preset.value)"
                          >
                            <b>{{ preset.label }}</b>
                            <small>{{ preset.hint }}</small>
                          </button>
                        </div>
                        <div v-if="responsePreset === 'slow'" class="fault-detail">
                          <el-form-item label="慢多久（秒）">
                            <div class="unit-input">
                              <el-input-number
                                v-model="slowSeconds"
                                :min="0"
                                :max="60"
                                :step="0.5"
                                :precision="2"
                                controls-position="right"
                                class="full"
                                :disabled="isProduction"
                                data-testid="fault-slow-seconds"
                              />
                              <span class="unit-input-suffix">s</span>
                            </div>
                          </el-form-item>
                          <p class="field-hint">
                            命中后等待 {{ form.delayMs || 0 }} ms 再返回上面的响应体；状态码和内容都不变，
                            适合验证调用方的 loading 与重试。
                          </p>
                        </div>
                        <div v-else-if="responsePreset === 'timeout'" class="fault-detail">
                          <el-form-item label="挂起多久（ms）">
                            <div class="unit-input">
                              <el-input-number
                                v-model="timeoutHoldMs"
                                :min="MIN_FAULT_HOLD_MS"
                                :max="MAX_FAULT_HOLD_MS"
                                :step="1000"
                                controls-position="right"
                                class="full"
                                :disabled="isProduction"
                                data-testid="fault-timeout-hold"
                              />
                              <span class="unit-input-suffix">ms</span>
                            </div>
                          </el-form-item>
                          <p class="field-hint">
                            连接保持 {{ timeoutHoldMs }} ms 不出结果，然后由平台中断。大多数调用方自己的超时
                            （常见 3–10 秒）会先到期，于是看到「请求超时」；超过调用方超时才会看到断连。
                          </p>
                        </div>
                        <div v-else-if="responsePreset === 'reset'" class="fault-detail">
                          <p class="field-hint">
                            命中后立即中断连接：响应头会带上平台的证据头（X-Mock-Fault: reset），
                            响应体不会发出。curl 报「transfer closed」，浏览器 fetch 直接 reject，
                            Java / OkHttp 抛 IOException，等同于下游被拔线。
                          </p>
                        </div>
                        <p class="field-hint">
                          谁会中招：只有命中这条规则的请求（同样的方法、路径与条件；多 Case 时就是切到这个
                          Case 的那次请求）。未命中的请求、其他规则和其他环境完全不受影响。
                          故障发生在「规则命中之后、响应返回之前」，所以响应序列照常前进一步、日志照常记为命中，
                          并带上 X-Mock-Fault 与 X-Mock-Trace-Id。默认「正常」，不选就绝不会误伤。
                        </p>
                        <p v-if="responsePreset !== 'normal' && sequenceEnabled" class="field-hint">
                          与响应序列同时开启：每次命中仍消耗一步，被这一步选中的响应体不会送达调用方。
                          想「第 1 次正常、第 2 次断连」这类按步区分，直接在下方序列步骤里给单步设
                          「本步故障」：选「正常返回」可让某一步无视整条规则的故障，选「超时 / 断连」只覆盖当前步。
                        </p>
                        <p v-if="errors.fault" class="field-error">{{ errors.fault }}</p>
                        <p v-if="isProduction" class="field-hint">生产环境禁止故障注入，只能查看与清除。</p>
                      </div>
                    </el-collapse-item>
                    <el-collapse-item name="sequence">
                      <template #title>
                        <span class="collapse-title">
                          有状态响应序列
                          <em>按次序或权重返回不同响应；状态码 / 延迟 / 响应体 / 故障均可按步覆盖</em>
                        </span>
                        <span class="collapse-meta">
                          {{ sequenceEnabled ? `${sequenceSteps.length} 步 · ${sequenceModeLabel}` : '未启用' }}
                        </span>
                      </template>
                      <div class="sequence-block">
                        <p v-if="errors.sequence" class="field-error">{{ errors.sequence }}</p>
                        <div v-if="!sequenceEnabled" class="condition-empty sequence-empty">
                          <span>未启用时每条规则始终返回上方的固定响应。</span>
                          <el-button size="small" :disabled="isProduction" @click="enableSequence">
                            启用响应序列
                          </el-button>
                        </div>
                        <template v-else>
                          <div class="sequence-toolbar">
                            <div class="sequence-toolbar-row">
                              <span class="sequence-label">命中方式</span>
                              <el-radio-group v-model="form.responseSequence.mode" size="small" :disabled="isProduction">
                                <el-radio-button value="last">固定最后一步</el-radio-button>
                                <el-radio-button value="loop">循环</el-radio-button>
                                <el-radio-button value="random">加权随机</el-radio-button>
                              </el-radio-group>
                            </div>
                            <div class="sequence-toolbar-row">
                              <span class="muted">{{ sequenceRuntimeLabel }}</span>
                              <el-button
                                size="small"
                                :loading="sequenceStateLoading"
                                :disabled="!editingId"
                                @click="loadSequenceState()"
                              >刷新计数</el-button>
                              <el-button
                                size="small"
                                :disabled="!editingId || isProduction"
                                @click="resetSequenceCounter"
                              >重置计数</el-button>
                            </div>
                          </div>
                          <div class="sequence-steps">
                            <div v-for="(step, index) in sequenceSteps" :key="`seq-${index}`" class="sequence-step">
                              <div class="sequence-step-head">
                                <span class="sequence-step-no">第 {{ index + 1 }} 步</span>
                                <span v-if="stepFaultTag(step)" class="sequence-step-tag is-step-fault">
                                  {{ stepFaultTag(step) }}
                                </span>
                                <span v-if="form.responseSequence.mode === 'random'" class="sequence-step-tag">
                                  权重 {{ sequenceStepWeight(step) }} · 约 {{ sequenceWeightPercent(step) }}%
                                </span>
                                <span v-else-if="index === 0" class="sequence-step-tag">首次命中</span>
                                <span
                                  v-if="form.responseSequence.mode !== 'random' && index === sequenceSteps.length - 1"
                                  class="sequence-step-tag"
                                >
                                  {{ form.responseSequence.mode === 'loop' ? '循环节点' : '最终响应' }}
                                </span>
                                <div class="sequence-step-actions">
                                  <button
                                    type="button"
                                    class="icon-btn"
                                    aria-label="上移步骤"
                                    :disabled="index === 0 || isProduction"
                                    @click="moveSequenceStep(index, -1)"
                                  >↑</button>
                                  <button
                                    type="button"
                                    class="icon-btn"
                                    aria-label="下移步骤"
                                    :disabled="index === sequenceSteps.length - 1 || isProduction"
                                    @click="moveSequenceStep(index, 1)"
                                  >↓</button>
                                  <button
                                    type="button"
                                    class="icon-btn"
                                    aria-label="删除步骤"
                                    :disabled="isProduction"
                                    @click="removeSequenceStep(index)"
                                  >×</button>
                                </div>
                              </div>
                              <div class="sequence-step-grid">
                                <el-form-item label="状态码">
                                  <el-input-number
                                    v-model="step.statusCode"
                                    :min="100"
                                    :max="599"
                                    class="full"
                                    :disabled="isProduction"
                                  />
                                </el-form-item>
                                <el-form-item label="延迟">
                                  <el-input-number
                                    v-model="step.delayMs"
                                    :min="0"
                                    :max="60000"
                                    class="full"
                                    :disabled="isProduction"
                                  />
                                </el-form-item>
                                <el-form-item label="Content-Type">
                                  <el-input v-model="step.contentType" class="mono" :disabled="isProduction" />
                                </el-form-item>
                                <el-form-item label="本步故障">
                                  <el-select
                                    :model-value="stepFaultChoice(step)"
                                    class="full"
                                    :disabled="isProduction"
                                    @update:model-value="(value) => setStepFault(index, value)"
                                  >
                                    <el-option label="跟随整条规则" value="inherit" />
                                    <el-option label="正常返回" value="none" />
                                    <el-option label="挂起后中断（超时）" value="timeout" />
                                    <el-option label="立即断连" value="reset" />
                                  </el-select>
                                </el-form-item>
                                <el-form-item v-if="stepFaultChoice(step) === 'timeout'" label="挂起（ms）">
                                  <el-input-number
                                    :model-value="faultHoldMs(step.faultInjection)"
                                    :min="MIN_FAULT_HOLD_MS"
                                    :max="MAX_FAULT_HOLD_MS"
                                    :step="500"
                                    class="full"
                                    :disabled="isProduction"
                                    @update:model-value="(value) => setStepFaultHold(index, value)"
                                  />
                                </el-form-item>
                                <el-form-item v-if="form.responseSequence.mode === 'random'" label="权重">
                                  <el-input-number
                                    v-model="step.weight"
                                    :min="1"
                                    :max="1000"
                                    :step="1"
                                    step-strictly
                                    class="full"
                                    :disabled="isProduction"
                                  />
                                </el-form-item>
                              </div>
                              <el-form-item label="响应体">
                                <el-input
                                  v-model="step.responseBody"
                                  type="textarea"
                                  :rows="5"
                                  class="mono"
                                  placeholder="留空则返回空响应体；支持请求上下文动态占位"
                                  :disabled="isProduction"
                                />
                              </el-form-item>
                            </div>
                          </div>
                          <div class="sequence-footer">
                            <el-button size="small" :disabled="isProduction" @click="addSequenceStep">
                              + 添加步骤
                            </el-button>
                            <el-button link type="danger" @click="disableSequence">
                              关闭序列
                            </el-button>
                          </div>
                          <p class="field-hint">
                            状态码 / 延迟留空时沿用上方基础配置；响应体按步骤原样返回，留空即空响应体。
                            单步响应体最多 256KB、总计 1MB，最多 20 步。加权随机模式下按步骤权重（1-1000，
                            默认 1）随机抽取一步，权重越大越常返回，适合模拟 90% 成功 / 10% 失败等概率场景。
                            「本步故障」默认跟随整条规则的故障设置；选「正常返回」可让某一步在整条规则配了
                            超时 / 断连时仍完整应答，选「超时 / 断连」只覆盖当前这一步。
                            计数按「规则 + 环境」隔离，空闲 24 小时后自动过期；重启服务或多实例部署时计数不共享。
                            生产环境只能查看或清除序列，不能保存启用中的序列。
                          </p>
                        </template>
                      </div>
                    </el-collapse-item>
                  </el-collapse>
                </el-form>
              </section>

              <el-collapse v-if="!isCreateMode || createStep === 2" v-model="moreOpen" class="form-collapse more-settings">
                <el-collapse-item name="more" title="更多设置：延迟 / 优先级 / 有效期 / 模板">
                  <div class="more-grid">
                    <el-form-item label="延迟（单位 ms）">
                      <div class="unit-input">
                        <el-input-number
                          v-model="form.delayMs"
                          :min="0"
                          :max="60000"
                          :step="1"
                          step-strictly
                          controls-position="right"
                          class="full"
                        />
                        <span class="unit-input-suffix">ms</span>
                      </div>
                    </el-form-item>
                    <el-form-item>
                      <template #label>
                        <span class="label-with-help">
                          优先级
                          <el-tooltip
                            content="数值越大越先命中；数值相同时再比较条件具体程度（Body / Header / Query 更多者优先），最后按规则 ID 升序。"
                            placement="top"
                          >
                            <span class="label-help" aria-label="优先级说明">?</span>
                          </el-tooltip>
                        </span>
                      </template>
                      <el-input-number v-model="form.priority" :min="-9999" :max="9999" class="full" />
                    </el-form-item>
                    <el-form-item label="有效期">
                      <el-select v-model="expiryMode" class="full">
                        <el-option
                          v-for="option in (editorMode === 'edit' ? EXPIRY_OPTIONS_WITH_KEEP : EXPIRY_OPTIONS)"
                          :key="option.value"
                          :label="option.label"
                          :value="option.value"
                        />
                      </el-select>
                    </el-form-item>
                  </div>
                  <div v-if="matchOrder.length > 1" class="order-preview">
                    <div class="order-preview-head">
                      <b>命中顺序预览</b>
                      <span class="muted">同方法 / 路径 / 目标服务，按优先级从高到低</span>
                    </div>
                    <ol class="order-list">
                      <li v-for="item in matchOrder" :key="item.id" :class="{ 'is-candidate': item.isCandidate }">
                        <span class="order-no">{{ item.order }}</span>
                        <span class="mono">#{{ item.id }}</span>
                        <span class="order-name">{{ item.name }}</span>
                        <span class="order-priority">优先级 {{ item.priority }}</span>
                        <PtBadge v-if="item.isCandidate" tone="ok">当前</PtBadge>
                      </li>
                    </ol>
                  </div>
                  <div v-if="previewShadows.length" class="shadow-preview">
                    <b>保存后会遮蔽低优先级规则</b>
                    <span>
                      当条件同时满足时先命中本规则（优先级 {{ form.priority }}），
                      #{{ previewShadows.map((rule) => rule.id).join('、#') }} 将不会再收到这部分请求；
                      不满足本规则条件的请求仍由它们响应。
                    </span>
                  </div>
                  <div class="expiry-note muted">
                    <template v-if="expiryMode === 'keep'">保持现有有效期不变。</template>
                    <template v-else-if="editorMode === 'create' && expiryMode === 'permanent'">
                      新建默认永久有效；需要自动失效时选择具体时长。
                    </template>
                    <template v-else>保存后按所选时长计算到期时间。</template>
                    <template v-if="currentRule">
                      当前：{{ currentRule.expiresAt ? `${formatExpiry(currentRule.expiresAt)} 到期` : '永久有效' }}。
                    </template>
                    停用或到期后返回 404 NO_RULE，不会回落真实接口。
                  </div>
                  <div v-if="editorMode === 'create'" class="template-bar">
                    <el-select
                      v-model="templateId"
                      placeholder="从模板填充"
                      clearable
                      size="small"
                      class="template-select"
                      @change="applyTemplate"
                    >
                      <el-option
                        v-for="template in httpTemplates"
                        :key="template.id"
                        :label="template.name"
                        :value="template.id"
                      />
                    </el-select>
                    <el-button size="small" :loading="templateSaving" @click="saveAsTemplate">存为模板</el-button>
                    <el-button size="small" link type="primary" @click="templateManagerVisible = true">
                      管理模板（{{ httpTemplates.length }}）
                    </el-button>
                  </div>
                </el-collapse-item>
              </el-collapse>

              <section v-if="isCreateMode && createStep === 3" class="form-card review-card">
                <header class="form-card-head">
                  <span class="step-no">03</span>
                  <div class="form-card-title">
                    <h3>保存并试跑</h3>
                    <p>确认请求与返回，保存后立即生效并发送一次验证请求</p>
                  </div>
                  <PtBadge :type="testStatusType(form.statusCode)">{{ form.statusCode }}</PtBadge>
                </header>
                <div class="review-grid">
                  <div class="review-item">
                    <span class="review-label">请求</span>
                    <b class="mono">{{ form.method }} {{ form.path }}</b>
                    <small>{{ envName(form.environmentId) }} · {{ envCode(form.environmentId) }}</small>
                  </div>
                  <div class="review-item">
                    <span class="review-label">返回</span>
                    <b>{{ form.statusCode }} · {{ form.contentType || '未设置 Content-Type' }}</b>
                    <small>{{ previewBytes }} B · {{ matchConditionCount }} 个匹配条件</small>
                  </div>
                </div>
                <div class="review-conditions">
                  <span class="review-label">匹配条件</span>
                  <div v-if="viewConditionChips.length" class="view-chips">
                    <span v-for="chip in viewConditionChips" :key="chip" class="view-chip mono">{{ chip }}</span>
                  </div>
                  <span v-else class="muted">无额外条件，方法与路径一致即命中。</span>
                </div>
                <pre class="review-body mono">{{ previewBody }}</pre>
                <p class="review-hint">保存后进入「已生效」状态，可复制入口地址或 curl 直接调用。</p>
              </section>

              <nav v-if="isCreateMode" class="create-step-nav" aria-label="步骤导航">
                <span v-if="createStep < 3" class="step-hint muted">
                  {{ createStep === 1 ? '路径与方法确认后，再配置返回。' : '返回确认后，最后一步保存并试跑。' }}
                </span>
                <span v-else class="step-hint muted">主按钮只有一个：保存并试跑。</span>
                <div class="step-nav-actions">
                  <el-button v-if="createStep > 1" @click="goCreateStep(createStep - 1)">上一步</el-button>
                  <el-button
                    v-if="createStep < 3"
                    :disabled="createStep === 1 && !form.path.trim()"
                    @click="goCreateStep(createStep + 1)"
                  >
                    {{ createStep === 1 ? '下一步：配返回' : '下一步：保存试跑' }}
                  </el-button>
                </div>
              </nav>
            </div>

            <aside class="preview-rail" :class="{ 'has-log-detail': Boolean(activeRecentLogId) }">
              <div v-if="activeRecentLogId" class="log-workspace">
                <div class="recent-card log-workspace-list">
                  <header class="rail-head">
                    <div>
                      <span class="rail-kicker">最近调用</span>
                      <h3>{{ recentOnlyRule && editingId ? '本规则调用' : '环境最近调用' }}</h3>
                    </div>
                    <div class="rail-head-actions">
                      <el-checkbox
                        v-if="editorMode === 'edit' && editingId"
                        v-model="recentOnlyRule"
                        size="small"
                        @change="loadRecentLogs"
                      >
                        只看本规则
                      </el-checkbox>
                      <el-button size="small" text type="primary" @click="openSavedLogs">全部日志</el-button>
                    </div>
                  </header>
                  <div v-if="recentLoading" class="recent-empty">加载中…</div>
                  <div v-else-if="!recentLogs.length" class="recent-empty">
                    {{ recentOnlyRule ? '本规则还没有调用记录，关闭“只看本规则”可查看环境内其他请求。' : '当前环境还没有 HTTP 调用，试跑一次或从调试台发请求。' }}
                  </div>
                  <ul v-else class="recent-list">
                    <li v-for="log in recentLogs" :key="log.id">
                      <button
                        type="button"
                        class="recent-item"
                        :class="{ 'is-active': String(activeRecentLogId) === String(log.id) }"
                        @click="openRecentLog(log)"
                      >
                        <span class="recent-time mono" :title="formatMoment(log.createdAt)">{{ formatClock(log.createdAt) }}</span>
                        <span class="recent-method mono">{{ log.httpMethod || 'GET' }}</span>
                        <span class="recent-path mono" :title="log.requestPath">{{ log.requestPath }}</span>
                        <span class="recent-status mono" :class="logStatusClass(log)">{{ logStatusCode(log) || '—' }}</span>
                        <span class="recent-flag" :class="log.matched ? 'is-hit' : 'is-miss'">
                          {{ log.matched ? '命中' : '未命中' }}
                        </span>
                      </button>
                    </li>
                  </ul>
                </div>
                <HttpLogDetailPanel
                  :log="recentLogDetail"
                  :loading="recentLogDetailLoading"
                  :error="recentLogDetailError"
                  :project-code="project?.code || ''"
                  @close="closeRecentLog"
                  @retry="retryRecentLogDetail"
                />
              </div>
              <template v-else>
              <div class="preview-card">
                <header class="rail-head">
                  <div>
                    <span class="rail-kicker">最终返回</span>
                    <h3>调用方会收到什么</h3>
                  </div>
                  <div class="rail-head-side">
                    <PtBadge :type="testStatusType(form.statusCode)">{{ form.statusCode }}</PtBadge>
                    <el-button
                      v-if="isCreateMode && !isCreateSuccess && createStep === 1"
                      size="small"
                      text
                      type="primary"
                      data-testid="preview-edit-response"
                      @click="openResponseStep"
                    >去配返回</el-button>
                    <el-button size="small" text class="rail-toggle" @click="previewCollapsed = !previewCollapsed">
                      {{ previewCollapsed ? '展开' : '收起' }}
                    </el-button>
                  </div>
                </header>
                <div v-show="!previewCollapsed">
                  <div class="preview-line mono">
                    <span class="method-chip" :class="`method-${(previewMethod || 'GET').toLowerCase()}`">{{ previewMethod }}</span>
                    <span class="preview-url">{{ previewUrl || '填写路径后显示完整入口' }}</span>
                  </div>
                  <div v-if="responseJsonError" class="preview-error">{{ responseJsonError }}</div>
                  <pre
                    class="preview-body"
                    :class="{ 'has-error': responseJsonError, 'is-editable': isCreateMode && !isCreateSuccess && createStep === 1 }"
                    :title="isCreateMode && !isCreateSuccess && createStep === 1 ? '点这里进入第 2 步编辑返回' : ''"
                    data-testid="preview-body"
                    @click="isCreateMode && !isCreateSuccess && createStep === 1 && openResponseStep()"
                  >{{ previewBody }}</pre>
                  <div class="preview-meta">
                    <span>{{ form.contentType || '未设置 Content-Type' }}</span>
                    <span>{{ previewBytes }} B</span>
                    <span v-if="form.delayMs > 0">延迟 {{ form.delayMs }} ms</span>
                    <span v-if="faultText" class="fault-chip">{{ faultText }}</span>
                  </div>
                  <div v-if="previewHeaders.length" class="preview-headers">
                    <div v-for="line in previewHeaders" :key="line" class="mono">{{ line }}</div>
                  </div>
                  <div v-if="previewCurl" class="preview-curl">
                    <div class="curl-head">
                      <span>调用示例</span>
                      <button type="button" class="copy-command" @click="copyPreviewCurl">复制 curl</button>
                    </div>
                    <pre class="curl-code mono">{{ previewCurl }}</pre>
                  </div>
                </div>
                <div v-if="previewCollapsed" class="preview-collapsed-line">
                  <span class="mono">{{ previewMethod }}</span>
                  <span class="mono">{{ previewBytes }} B</span>
                  <span class="muted">{{ form.contentType || '未设置 Content-Type' }}</span>
                  <el-button size="small" text type="primary" @click="copyPreviewCurl">复制 curl</el-button>
                </div>
              </div>

              <div v-if="isCreateMode && !isCreateSuccess" class="rail-locked">
                <b>保存后解锁试跑与最近调用</b>
                <p>先确认路径与返回内容，点击“保存并试跑”后，这里会显示真实请求对照和这个环境的最近调用。</p>
              </div>

              <div v-if="!isCreateMode || isCreateSuccess" class="test-card">
                <header class="rail-head">
                  <div>
                    <span class="rail-kicker">试跑对照</span>
                    <h3>请求 → 响应 → 命中</h3>
                  </div>
                  <PtBadge v-if="currentEnvironment" tone="ok">{{ currentEnvironment.code }}</PtBadge>
                </header>
                <p class="rail-hint">
                  真实请求走平台入口，命中情况来自调用日志。
                  <template v-if="editorMode === 'create' || dirty">会先保存当前修改。</template>
                </p>
                <el-form-item label="测试请求体（可选）" :error="testBodyError">
                  <div class="json-format-tools">
                    <el-button
                      size="small"
                      link
                      type="primary"
                      title="格式化为 2 空格缩进；失焦或粘贴时也会自动格式化"
                      @mousedown.prevent
                      @click="testBodyJson.format"
                    >格式化</el-button>
                  </div>
                  <el-input
                    v-model="testBody"
                    type="textarea"
                    :rows="3"
                    class="mono"
                    placeholder="POST / PUT 可填 JSON，GET 留空即可"
                    @blur="testBodyJson.onBlur"
                    @paste="testBodyJson.onPaste"
                  />
                </el-form-item>
                <div class="test-headers">
                  <div class="condition-head">
                    <b>临时请求头</b>
                    <span class="condition-note">只用于本次试跑，不写入规则；同名时覆盖规则条件</span>
                    <el-button link type="primary" size="small" @click="addTestHeader()">+ 添加</el-button>
                  </div>
                  <div v-if="!testHeaderRows.length" class="condition-empty">
                    例如注入 <code class="mono">X-Mock-Scenario: pay-timeout</code> 试跑场景规则。
                    <el-button link type="primary" size="small" @click="addScenarioTestHeader">加场景头</el-button>
                  </div>
                  <div v-for="(row, index) in testHeaderRows" :key="`th-${index}`" class="condition-row">
                    <el-input v-model="row.name" placeholder="Header 名称，如 X-Mock-Scenario" />
                    <span class="condition-eq">:</span>
                    <el-input v-model="row.value" placeholder="Header 值，如 pay-timeout" />
                    <button type="button" class="icon-btn" aria-label="删除临时请求头" @click="testHeaderRows.splice(index, 1)">
                      ×
                    </button>
                  </div>
                </div>
                <div v-if="contextLog?.requestBody" class="test-actions">
                  <el-button
                    size="small"
                    text
                    type="primary"
                    @click="fillTestFromLog"
                  >
                    用日志请求体
                  </el-button>
                </div>

                <div v-if="testResult" class="test-result">
                  <div class="result-summary">
                    <PtBadge :type="testStatusType(testResult.status)">{{ testResult.status }}</PtBadge>
                    <span class="muted">{{ testResult.durationMs }} ms</span>
                    <span v-if="testHitRuleId" class="match-state is-hit">
                      命中 #{{ testHitRuleId }} {{ testHitRuleName }}
                    </span>
                    <span v-else-if="testResult.mockResult === 'MISS'" class="match-state is-miss">未命中规则</span>
                    <span v-else class="match-state is-miss">未命中规则</span>
                    <span v-if="testResult.mockResult" class="muted mono">X-Mock-Result: {{ testResult.mockResult }}</span>
                    <span v-if="testResult.delayMs !== ''" class="muted">
                      注入延迟 {{ testResult.delayMs }} ms
                    </span>
                    <span v-if="testResult.matchMode" class="muted">匹配方式 {{ testResult.matchMode }}</span>
                  </div>
                  <div v-if="testHitIsOtherRule" class="test-other-rule">
                    本次命中的是 #{{ testHitRuleId }}，不是当前编辑规则 #{{ editingId }}。
                    检查优先级、条件或临时请求头，确认是否预期。
                  </div>

                  <div class="compare-grid">
                    <div class="compare-side">
                      <div class="compare-label">请求</div>
                      <div class="mono compare-line">
                        {{ testRequest?.method }} {{ testRequest?.url }}
                      </div>
                      <pre v-if="testRequest?.body" class="compare-body">{{ testRequest.body }}</pre>
                      <div v-else class="compare-empty">无请求体</div>
                    </div>
                    <div class="compare-arrow" aria-hidden="true">→</div>
                    <div class="compare-side">
                      <div class="compare-label">响应</div>
                      <pre class="compare-body response-body">{{ testPrettyBody || '(空响应体)' }}</pre>
                    </div>
                  </div>

                  <div v-if="!testMatched && testMissReasons.length" class="miss-reasons">
                    <b>为什么没命中</b>
                    <span v-for="reason in testMissReasons" :key="reason">{{ reason }}</span>
                  </div>

                  <div class="result-actions">
                    <el-button v-if="testResult.traceId" size="small" text type="primary" @click="openTestLogs">
                      查看本次日志
                    </el-button>
                    <span v-if="testResult.traceId" class="mono trace-line">{{ testResult.traceId }}</span>
                    <PlatformJumpLinks :batch="testBatchNo" :trace-id="testResult.traceId || ''" />
                  </div>
                </div>
              </div>

              <div v-if="!isCreateMode || isCreateSuccess" class="recent-card">
                <header class="rail-head">
                  <div>
                    <span class="rail-kicker">最近调用</span>
                    <h3>{{ recentOnlyRule && editingId ? '本规则刚刚的调用' : '这个环境刚刚发生了什么' }}</h3>
                  </div>
                  <div class="rail-head-actions">
                    <el-checkbox
                      v-if="editorMode === 'edit' && editingId"
                      v-model="recentOnlyRule"
                      size="small"
                      @change="loadRecentLogs"
                    >
                      只看本规则
                    </el-checkbox>
                    <el-button size="small" text type="primary" @click="openSavedLogs">全部日志</el-button>
                  </div>
                </header>
                <div v-if="recentLoading" class="recent-empty">加载中…</div>
                <div v-else-if="!recentLogs.length" class="recent-empty">
                  {{ recentOnlyRule ? '本规则还没有调用记录，关闭“只看本规则”可查看环境内其他请求。' : '当前环境还没有 HTTP 调用，试跑一次或从调试台发请求。' }}
                </div>
                <ul v-else class="recent-list">
                  <li v-for="log in recentLogs" :key="log.id">
                    <button
                      type="button"
                      class="recent-item"
                      :class="{ 'is-active': String(activeRecentLogId) === String(log.id) }"
                      @click="openRecentLog(log)"
                    >
                      <span class="recent-time mono" :title="formatMoment(log.createdAt)">{{ formatClock(log.createdAt) }}</span>
                      <span class="recent-method mono">{{ log.httpMethod || 'GET' }}</span>
                      <span class="recent-path mono" :title="log.requestPath">{{ log.requestPath }}</span>
                      <span class="recent-status mono" :class="logStatusClass(log)">{{ logStatusCode(log) || '—' }}</span>
                      <span class="recent-flag" :class="log.matched ? 'is-hit' : 'is-miss'">
                        {{ log.matched ? '命中' : '未命中' }}
                      </span>
                    </button>
                  </li>
                </ul>
              </div>
              </template>
            </aside>
          </div>

          <div v-if="!isRuleView && !isCreateSuccess && !activeRecentLogId" class="editor-savebar">
            <span v-if="submitBlockedReason" class="step-hint" data-testid="savebar-hint">{{ submitBlockedReason }}</span>
            <span v-else-if="dirty" class="dirty-note">有未保存修改</span>
            <span v-else class="muted">
              {{ isCreateMode ? '第 3 步：保存后立即生效并试跑' : '已保存' }}
            </span>
            <div class="savebar-actions">
              <el-button @click="resetEditor">重置</el-button>
              <el-button
                type="primary"
                :loading="saving"
                :disabled="!canSubmit"
                data-testid="save-and-run"
                @click="saveAndRunTest"
              >
                保存并试跑
              </el-button>
            </div>
          </div>
        </template>
      </section>
    </div>

    <button
      v-if="activeRecentLogId"
      type="button"
      class="log-detail-scrim"
      aria-label="关闭记录详情"
      @click="closeRecentLog"
    />

    <el-drawer v-model="versionVisible" title="版本历史" size="720px">
      <RuleVersionPanel
        v-if="currentRule"
        :key="`${currentRule.id}-${currentRule.updatedAt}`"
        :project-id="store.currentId"
        :rule-id="currentRule.id"
        :rule-label="currentRule.name"
        :rule="currentRule"
        @rolled-back="onRolledBack"
      />
    </el-drawer>

    <el-dialog
      v-model="curlVisible"
      title="粘贴 curl 预填请求"
      width="640px"
      append-to-body
    >
      <p class="clone-hint">
        支持单条 curl 的 -X / -H / -d / --data-raw / -G；不支持多段命令、shell 变量与 -F/-T 文件上传。
        解析失败时不会改写当前表单。
      </p>
      <el-alert v-if="curlError" type="error" :closable="false" show-icon :title="curlError" class="curl-error" />
      <el-input
        v-model="curlText"
        type="textarea"
        :rows="8"
        class="mono"
        placeholder="curl 'https://api.example.com/users/1?active=true' -H 'Accept: application/json'"
        @input="curlError = ''"
      />
      <template #footer>
        <el-button @click="curlVisible = false">取消</el-button>
        <el-button type="primary" @click="applyCurlPaste">解析并填充</el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="cloneVisible"
      :title="cloneFromTemplate ? '从模板生成生效规则' : '复制 HTTP 规则'"
      width="520px"
      append-to-body
      :close-on-click-modal="!cloneLoading"
      @closed="cloneSource = null; cloneFromTemplate = false"
    >
      <p class="clone-hint">
        {{ cloneFromTemplate
          ? '模板本身不参与命中。确认名称和路径后点“复制并启用”，生成一条会响应流量的生效规则。'
          : '副本默认停用，不会开始响应流量；确认名称和路径后再启用。' }}
      </p>
      <el-form label-position="top" @submit.prevent>
        <el-form-item label="副本名称">
          <el-input v-model="cloneForm.name" maxlength="128" show-word-limit />
        </el-form-item>
        <el-form-item label="副本路径">
          <el-input v-model="cloneForm.path" maxlength="512" placeholder="/api/users/1" />
        </el-form-item>
      </el-form>
      <p v-if="cloneSource" class="clone-source muted">
        复制自：<span class="mono">{{ cloneSource.method }} {{ cloneSource.path }}</span>
      </p>
      <template #footer>
        <el-button :disabled="cloneLoading" @click="cloneVisible = false">取消</el-button>
        <el-button :loading="cloneLoading" @click="submitClone(false)">复制（停用）</el-button>
        <el-button
          type="primary"
          :loading="cloneLoading"
          :disabled="isProduction"
          :title="isProduction ? '生产环境只能复制为停用规则' : '复制后立即启用'"
          @click="submitClone(true)"
        >
          复制并启用
        </el-button>
      </template>
    </el-dialog>

    <BatchMockWizard
      v-model="batchMockVisible"
      :project-id="store.currentId"
      :project-code="project?.code || ''"
      :environments="environments"
      :default-environment-id="store.currentEnvironmentId"
      :rules="rules"
      :prefill-prefix="batchMockPrefillPrefix"
      @created="onWizardCreated"
      @open-rule="onWizardOpenRule"
      @open-rules="onWizardOpenRules"
    />

    <BatchConditionsDialog
      v-model="batchConditionsVisible"
      :project-id="store.currentId"
      :rules="selectedRules"
      :is-production="isProduction"
      @updated="onBatchUpdated"
    />

    <BatchResponseDialog
      v-model="batchResponseVisible"
      :project-id="store.currentId"
      :rules="selectedRules"
      :is-production="isProduction"
      @updated="onBatchUpdated"
    />

    <BatchUndoDialog
      v-model="batchUndoVisible"
      :project-id="store.currentId"
      :batch-id="lastBatchUndo?.batchId || ''"
      @rolled-back="onBatchRolledBack"
    />

    <OpenApiImportDialog
      v-model="openApiImportVisible"
      :project-id="store.currentId"
      :environment="currentEnvironment"
      @imported="loadRules"
      @edit="openImportedRuleAsDraft"
    />

    <RuleTemplateManager
      v-model="templateManagerVisible"
      :project-id="store.currentId"
      :templates="httpTemplates"
      resource-type="HTTP"
      title="规则模板"
      hint="模板保存规则的路径、方法、匹配条件、响应与优先级；应用后仍需选择环境并保存。每次修改都会保留历史版本，可导出/导入模板包。"
      @apply="(row) => { templateId = row.id; applyTemplate(row.id) }"
      @delete="removeTemplate"
      @changed="loadTemplates"
    />

    <el-dialog v-model="conflictVisible" title="与已有规则冲突" width="760px">
      <el-alert
        type="warning"
        :closable="false"
        title="同一环境下已有条件完全相同的规则：方法、路径、目标服务、Header/Query/Body 条件与优先级都一致。请先确认对方规则，再决定是否仍然创建。"
        style="margin-bottom: 12px"
      />
      <el-table :data="conflicts" border size="small">
        <el-table-column label="规则" min-width="170">
          <template #default="{ row }">
            <span class="mono">#{{ row.ruleId }}</span> {{ row.ruleName }}
            <small v-if="differenceSummary(row) !== '条件完全相同（无差异）'" class="conflict-diff">
              {{ differenceSummary(row) }}
            </small>
          </template>
        </el-table-column>
        <el-table-column label="条件" min-width="260">
          <template #default="{ row }">
            <span class="conflict-conditions mono">{{ conditionSummary(row.conditions) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="Owner" width="100">
          <template #default="{ row }">{{ actorLabel(row.owner) }}</template>
        </el-table-column>
        <el-table-column label="目标" min-width="150">
          <template #default="{ row }"><span class="mono">{{ row.method }} {{ row.path }}</span></template>
        </el-table-column>
        <el-table-column label="状态" width="80">
          <template #default="{ row }">
            <PtBadge :tone="row.enabled ? 'ok' : 'neutral'">{{ row.enabled ? '启用' : '停用' }}</PtBadge>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="76">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="viewConflictRule(row)">查看</el-button>
          </template>
        </el-table-column>
      </el-table>
      <template #footer>
        <el-button @click="conflictVisible = false">取消</el-button>
        <el-button type="warning" :loading="saving" @click="confirmForceSave">仍然创建</el-button>
      </template>
    </el-dialog>

    <RuleImpactDialog
      v-model="impactVisible"
      :project-id="store.currentId"
      :rule="impactRule"
    />

    <ExpiryReminderDialog
      v-model:visible="expiryVisible"
      :project-id="store.currentId"
      :environment-code="currentEnvironment?.code || ''"
      @open-rule="openDiagnosticRule"
    />

    <DuplicateRulesDialog
      v-model:visible="duplicatesVisible"
      :project-id="store.currentId"
      :environment-code="currentEnvironment?.code || ''"
      @open-rule="openDiagnosticRule"
    />

    <ContractDriftDialog
      v-model:visible="contractDriftVisible"
      :project-id="store.currentId"
      :environment-code="currentEnvironment?.code || ''"
      @open-rule="openDiagnosticRule"
    />

    <HttpRuleDiagnosticsDialog
      v-model:visible="diagnosticsVisible"
      :project-id="store.currentId"
      :environment-code="currentEnvironment?.code || ''"
      @open-rule="openDiagnosticRule"
    />

    <OpenApiCoverageDialog
      v-model:visible="coverageVisible"
      :project-id="store.currentId"
      :environment="currentEnvironment"
    />

    <OpenApiContractDialog
      v-model:visible="contractVisible"
      :project-id="store.currentId"
      :environment="currentEnvironment"
      @open-rule="openDiagnosticRule"
    />
  </div>
</template>

<style scoped>
.rules-view-switch {
  flex: none;
  margin-right: var(--pt-space-2);
}

.rules-view-switch :deep(.el-radio-button__inner) {
  font-size: var(--pt-font-sm);
  padding: 5px 12px;
}

.rules-layout {
  display: grid;
  grid-template-columns: clamp(340px, 27vw, 420px) minmax(0, 1fr);
  gap: var(--pt-space-4);
  align-items: start;
}

.el-button.list-toggle,
.el-button.list-close {
  display: none;
}

.list-scrim {
  display: none;
}

.list-head-actions {
  display: flex;
  align-items: center;
  gap: 6px;
}

.placeholder-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

/* ---------- left rule list ---------- */
.rule-list-panel {
  position: sticky;
  top: var(--pt-space-4);
  display: flex;
  flex-direction: column;
  max-height: calc(100vh - 132px);
  padding: var(--pt-space-3);
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-panel);
  background: var(--pt-panel);
  box-shadow: var(--pt-shadow-card);
}

.list-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: var(--pt-space-3);
}

.list-title {
  display: flex;
  align-items: baseline;
  gap: var(--pt-space-2);
  font-size: var(--pt-font-base);
}

.list-search {
  margin-bottom: var(--pt-space-2);
}

.filter-row {
  display: flex;
  gap: var(--pt-space-2);
  margin-bottom: var(--pt-space-2);
}

.list-filter-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-2);
  margin: calc(var(--pt-space-1) * -1) 0 var(--pt-space-2);
  font-size: 11px;
  line-height: 1.4;
}

.list-filter-foot .muted {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.filter-select {
  flex: 1;
  min-width: 0;
}

.list-batch {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--pt-space-2);
  min-height: 28px;
  padding-bottom: var(--pt-space-2);
  border-bottom: 1px solid var(--pt-line-soft);
}

.undo-hint {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  color: var(--pt-muted);
}

.selected-count {
  font-size: var(--pt-font-xs);
}

.rule-list {
  flex: 1;
  min-height: 160px;
  overflow: auto;
  padding-top: var(--pt-space-2);
}

.rule-group + .rule-group {
  margin-top: var(--pt-space-3);
}

.group-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 var(--pt-space-1) var(--pt-space-1);
  font-size: var(--pt-font-xs);
  color: var(--pt-faint);
}

.group-count {
  font-variant-numeric: tabular-nums;
}

.group-hint {
  flex: 1;
  min-width: 0;
  margin-left: auto;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  text-align: right;
  font-size: 10px;
  color: var(--pt-faint);
}

.rule-item {
  display: flex;
  align-items: center;
  gap: 5px;
  height: 32px;
  padding: 0 6px;
  border: 1px solid transparent;
  border-radius: var(--pt-r-md);
  cursor: pointer;
  overflow: hidden;
  transition:
    background-color var(--pt-dur-fast) var(--pt-ease-out),
    border-color var(--pt-dur-fast) var(--pt-ease-out);
}

.rule-item:hover {
  background: var(--pt-row-hover);
}

.rule-item:focus-visible {
  border-color: var(--pt-accent);
}

.rule-item.active {
  background: var(--pt-accent-soft);
  border-color: var(--pt-accent-line);
}

.row-check {
  flex: none;
}

.path-text {
  flex: 0 1 auto;
  max-width: 44%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 11px;
  color: var(--pt-muted);
}

.name-text {
  flex: 1 1 48px;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--pt-font-sm);
  font-weight: 500;
  color: var(--pt-text);
}

.dot {
  flex: none;
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--pt-text-disabled);
}

.dot-on {
  background: var(--pt-ok);
}

.dot-off {
  background: var(--pt-text-disabled);
}

.dot-expired {
  background: var(--pt-danger);
}

.rule-flag {
  flex: none;
  font-size: 10.5px;
  color: var(--pt-faint);
}

.rule-flag.purple {
  color: var(--pt-purple-text);
  background: var(--pt-purple-soft);
  border-color: var(--pt-purple-line);
}

.rule-flag.danger {
  color: var(--pt-danger);
}

.rule-flag.warn {
  color: var(--pt-warn-text);
}

.rule-flag.is-on {
  color: var(--pt-ok);
}

.row-more {
  flex: none;
}

.row-more-btn {
  width: 22px;
  height: 22px;
  display: grid;
  place-items: center;
  border: 0;
  border-radius: 5px;
  background: transparent;
  color: var(--pt-faint);
  cursor: pointer;
}

.row-more-btn:hover,
.row-more-btn:focus-visible {
  background: var(--pt-row-hover);
  color: var(--pt-text);
}

.method-chip {
  flex: none;
  display: inline-flex;
  align-items: center;
  height: 17px;
  padding: 0 5px;
  border: 1px solid var(--pt-line);
  border-radius: 4px;
  background: var(--pt-panel-2);
  font-family: var(--pt-mono);
  font-size: 10px;
  font-weight: 700;
  letter-spacing: 0.02em;
  color: var(--pt-muted);
  line-height: 1;
}

.method-get,
.method-head,
.method-options {
  color: var(--pt-ok-text);
  border-color: var(--pt-ok-line);
  background: var(--pt-ok-soft);
}

.method-post {
  color: var(--pt-accent-text);
  border-color: var(--pt-accent-line);
  background: var(--pt-accent-soft);
}

.method-put,
.method-patch {
  color: var(--pt-warn-text);
  border-color: var(--pt-warn-line);
  background: var(--pt-warn-soft);
}

.method-delete {
  color: var(--pt-p0-text);
  border-color: var(--pt-p0-line);
  background: var(--pt-p0-soft);
}

/* ---------- editor shell ---------- */
.rule-editor-panel {
  min-width: 0;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-panel);
  background: var(--pt-panel);
  box-shadow: var(--pt-shadow-card);
}

.editor-placeholder {
  display: grid;
  grid-template-columns: minmax(0, 1fr) clamp(280px, 22vw, 318px);
  align-items: stretch;
  gap: 16px;
  min-height: 560px;
  text-align: left;
}

.placeholder-main {
  min-width: 0;
  padding: 34px 38px 32px;
}

.placeholder-rail {
  display: flex;
  flex-direction: column;
  gap: 12px;
  min-width: 0;
  padding: 24px 24px 24px 0;
}

.placeholder-card {
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
  padding: 13px 14px 14px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel-2);
}

.placeholder-card:first-child {
  flex: 1;
}

.placeholder-card .recent-list {
  flex: 1;
  min-height: 0;
  overflow: auto;
}

.placeholder-card .recent-list .recent-item {
  cursor: pointer;
}

.rail-link {
  padding: 0;
  border: 0;
  background: none;
  color: var(--pt-accent-text);
  font-size: 11px;
  cursor: pointer;
}

.rail-link:hover {
  text-decoration: underline;
}

.rail-note {
  font-size: 10.5px;
}

.rail-empty {
  margin: 0;
  padding: 8px 0 4px;
  font-size: 11px;
  line-height: 17px;
  color: var(--pt-faint);
}

.rail-curl {
  margin: 0 0 10px;
  padding: 9px 10px;
  border: 1px dashed var(--pt-code-line);
  border-radius: var(--pt-r-sm);
  background: var(--pt-code-bg);
  color: var(--pt-code-text);
  font-size: 10.5px;
  line-height: 16px;
  white-space: pre-wrap;
  word-break: break-all;
}

.blank-kicker {
  font-size: 10px;
  font-weight: 700;
  letter-spacing: 0.14em;
  color: var(--pt-accent-text);
}

.editor-placeholder h2 {
  margin: 8px 0 0;
  font-size: 24px;
  line-height: 32px;
  font-weight: 700;
  letter-spacing: -0.4px;
  color: var(--pt-text);
}

.blank-lede {
  margin: 6px 0 24px;
  font-size: var(--pt-font-sm);
  color: var(--pt-muted);
}

.blank-steps {
  display: flex;
  flex-direction: column;
  gap: 12px;
  width: min(520px, 100%);
  margin: 0 0 26px;
  padding: 0;
  list-style: none;
}

.blank-steps li {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 13px 14px;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel-2);
}

.blank-steps li > div {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.blank-steps b {
  font-size: var(--pt-font-sm);
  color: var(--pt-text);
}

.blank-steps span:not(.step-no) {
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-muted);
}

.step-no {
  flex: none;
  display: inline-grid;
  place-items: center;
  width: 26px;
  height: 26px;
  border-radius: 50%;
  background: var(--pt-accent-soft);
  color: var(--pt-accent-text);
  font-family: var(--pt-mono);
  font-size: 10.5px;
  font-weight: 700;
}

.blank-example {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  width: min(620px, 100%);
  padding: 10px 12px;
  margin-bottom: 20px;
  border: 1px dashed var(--pt-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-code-bg);
  color: var(--pt-code-text);
  font-size: 11.5px;
}

.example-label {
  color: var(--pt-code-muted);
}

.example-env {
  padding-left: 10px;
  border-left: 1px solid var(--pt-code-line);
  color: var(--pt-code-muted-2);
}

.placeholder-tip {
  margin: 18px 0 0;
  max-width: 480px;
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-faint);
}

/* ---------- header / banners ---------- */
.editor-head {
  scroll-margin-top: 64px;
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--pt-space-4);
  padding: 16px 20px 12px;
  border-bottom: 1px solid var(--pt-line-soft);
}

.editor-title {
  min-width: 0;
}

.editor-title-line {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  flex-wrap: wrap;
}

.editor-title h2 {
  margin: 0;
  font-size: var(--pt-font-md);
  font-weight: 650;
  color: var(--pt-text);
}

.editor-title p {
  margin: 3px 0 0;
  font-size: 12px;
  line-height: var(--pt-lh-xs);
  color: var(--pt-faint);
  word-break: break-all;
}

.editor-actions {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  flex: none;
  flex-wrap: wrap;
  justify-content: flex-end;
}

.context-banner,
.saved-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-3);
  flex-wrap: wrap;
  margin: 12px 20px 0;
  padding: 10px 12px;
  border-radius: var(--pt-r-md);
  font-size: var(--pt-font-xs);
}

.context-banner {
  border: 1px solid var(--pt-info-line);
  background: var(--pt-info-soft);
}

.save-failure-alert {
  margin: 12px 20px 0;
}

.context-main {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  min-width: 0;
}

.context-kicker {
  font-weight: 700;
  color: var(--pt-info-text);
}

.context-target {
  font-size: 11.5px;
  color: var(--pt-text);
}

.context-actions {
  display: flex;
  gap: 4px;
}

.saved-banner {
  border: 1px solid var(--pt-ok-line);
  background: var(--pt-ok-soft);
}

.saved-banner.is-off {
  border-color: var(--pt-line);
  background: var(--pt-panel-2);
}

.saved-main {
  display: flex;
  align-items: flex-start;
  gap: 9px;
  min-width: 0;
}

.saved-dot {
  flex: none;
  width: 8px;
  height: 8px;
  margin-top: 5px;
  border-radius: 50%;
  background: var(--pt-ok);
  box-shadow: 0 0 0 3px var(--pt-ok-soft);
}

.saved-banner.is-off .saved-dot {
  background: var(--pt-faint);
  box-shadow: none;
}

.saved-copy {
  min-width: 0;
}

.saved-title {
  font-size: var(--pt-font-sm);
  font-weight: 600;
  color: var(--pt-text);
}

.saved-title .muted {
  margin-left: 6px;
  font-weight: 400;
}

.saved-url {
  margin-top: 2px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 11px;
  color: var(--pt-muted);
}

.saved-actions {
  display: flex;
  gap: 6px;
  flex: none;
}

.env-status-line {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
  margin: -6px 0 var(--pt-space-3);
  padding: 6px 10px;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-sm);
  background: var(--pt-panel-2);
  color: var(--pt-muted);
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
}

.env-status-line.is-warn {
  border-color: var(--pt-warn-line);
  background: var(--pt-warn-soft);
  color: var(--pt-warn-text);
}

.env-status-line.is-warn b {
  color: var(--pt-warn-text);
}

.env-status-kicker {
  padding: 1px 6px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-pill);
  background: var(--pt-panel);
  color: var(--pt-muted);
  font-weight: 600;
}

.env-status-line.is-warn .env-status-kicker {
  border-color: var(--pt-warn-line);
  color: var(--pt-warn-text);
}

.env-status-sep {
  color: var(--pt-faint);
}

.env-status-line code {
  font-size: 10.5px;
  color: inherit;
}

.empty-environment-alert {
  margin-bottom: var(--pt-space-3);
}

.fault-sample-banner {
  margin-bottom: var(--pt-space-3);
}

.fault-sample-action {
  margin-left: 8px;
  vertical-align: middle;
}

.empty-environment-switch {
  margin-left: 8px;
  vertical-align: middle;
}

.template-rule-alert {
  margin: 12px 20px 0;
}

.template-rule-action {
  margin-left: 8px;
  vertical-align: middle;
}

/* ---------- editor body ---------- */
.editor-body {
  display: grid;
  grid-template-columns: minmax(360px, 1fr) clamp(280px, 22vw, 318px);
  gap: 16px;
  align-items: stretch;
  padding: 16px 20px 20px;
}

.editor-body.has-log-detail,
.editor-placeholder.has-log-detail {
  grid-template-columns: minmax(0, 1fr);
}

.editor-body.has-log-detail > .editor-form,
.editor-placeholder.has-log-detail > .placeholder-main {
  display: none;
}

.log-workspace {
  grid-column: 1 / -1;
  display: grid;
  grid-template-columns: minmax(240px, 300px) minmax(0, 1fr);
  gap: 16px;
  align-items: start;
  min-width: 0;
}

.log-workspace-list {
  position: sticky;
  top: 16px;
  max-height: calc(100vh - 96px);
  overflow: hidden;
}

.recent-card.log-workspace-list .recent-list {
  flex: 1;
  min-height: 0;
  overflow: auto;
  justify-content: flex-start;
}

.log-workspace-list .recent-empty {
  flex: none;
}

.placeholder-rail.has-log-detail {
  display: block;
  min-width: 0;
}

.editor-form {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-width: 0;
}

.form-card {
  padding: 14px 16px 16px;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel);
}

.form-card-head {
  display: flex;
  align-items: center;
  gap: 10px;
  padding-bottom: 11px;
  margin-bottom: 13px;
  border-bottom: 1px solid var(--pt-line-soft);
}

.form-card-title {
  min-width: 0;
  flex: 1;
}

.form-card-title h3 {
  margin: 0;
  font-size: var(--pt-font-base);
  font-weight: 650;
  color: var(--pt-text);
}

.form-card-title p {
  margin: 1px 0 0;
  font-size: 12px;
  color: var(--pt-faint);
}

.condition-count,
.response-chip {
  flex: none;
  padding: 2px 7px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-pill);
  background: var(--pt-panel-2);
  font-size: 10.5px;
  color: var(--pt-muted);
  font-variant-numeric: tabular-nums;
}

.response-chip.is-error {
  border-color: var(--pt-danger-outline);
  background: var(--pt-p0-soft);
  color: var(--pt-danger);
}

.form-card :deep(.el-form-item) {
  margin-bottom: 12px;
}

.form-card :deep(.el-form-item__label) {
  padding-bottom: 4px;
  font-size: 11.5px;
  line-height: 16px;
  color: var(--pt-muted);
}

.editor-name {
  font-size: var(--pt-font-md);
  font-weight: 650;
  color: var(--pt-text);
}

.editor-enable {
  display: flex;
  align-items: center;
  gap: 6px;
  height: 24px;
  padding: 0 8px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 6px;
  font-size: 11.5px;
  color: var(--pt-muted);
}

.collapse-title {
  display: inline-flex;
  align-items: baseline;
  gap: 8px;
  min-width: 0;
}

.collapse-title em {
  font-style: normal;
  font-size: 10.5px;
  color: var(--pt-faint);
}

.collapse-meta {
  margin-left: auto;
  padding-right: 10px;
  font-size: 10.5px;
  color: var(--pt-faint);
}

.endpoint-grid {
  display: grid;
  grid-template-columns: 104px minmax(0, 1fr);
  grid-template-areas:
    'method env'
    'path path';
  gap: 10px;
}

.endpoint-grid > .el-form-item:nth-child(1) {
  grid-area: method;
}

.endpoint-grid > .el-form-item:nth-child(2) {
  grid-area: path;
}

.endpoint-grid > .el-form-item:nth-child(3) {
  grid-area: env;
}

.method-select :deep(.el-select__wrapper) {
  font-family: var(--pt-mono);
  font-weight: 650;
}

.path-input :deep(.el-input__inner) {
  font-size: 12px;
}

.endpoint-url {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
  padding: 7px 10px;
  margin: 0 0 14px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 7px;
  background: var(--pt-panel-2);
  font-size: 11px;
  color: var(--pt-muted);
}

.url-method {
  font-weight: 700;
  color: var(--pt-accent-text);
}

.url-text {
  word-break: break-all;
}

.url-hint {
  margin-left: auto;
  color: var(--pt-faint);
}

.field-hint {
  margin-top: 3px;
  line-height: var(--pt-lh-xs);
  font-size: 11px;
  color: var(--pt-faint);
}

.full {
  width: 100%;
}

/* ---------- condition rows ---------- */
.condition-block {
  margin-top: 12px;
  padding: 10px 12px;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-sm);
  background: var(--pt-panel-2);
}

.condition-head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 7px;
}

.condition-head b {
  font-size: 12px;
  font-weight: 650;
  color: var(--pt-text);
}

.condition-note {
  font-size: 10.5px;
  color: var(--pt-faint);
}

.condition-head .el-button {
  margin-left: auto;
}

.condition-type {
  width: 126px;
  margin-left: auto;
}

.condition-empty {
  padding: 4px 0 2px;
  font-size: 11px;
  color: var(--pt-faint);
}

.condition-row {
  display: grid;
  grid-template-columns: minmax(120px, 1fr) 14px minmax(140px, 1.4fr) 24px;
  gap: 6px;
  align-items: center;
  margin-top: 6px;
}

.condition-eq {
  text-align: center;
  font-family: var(--pt-mono);
  font-size: 11px;
  color: var(--pt-faint);
}

.condition-row-ops {
  grid-template-columns: minmax(96px, 0.8fr) minmax(130px, 1.3fr) minmax(96px, 0.8fr) minmax(120px, 1.2fr) 24px;
}

.match-body-table {
  margin-top: 6px;
}

.match-body-head,
.match-body-row {
  display: grid;
  grid-template-columns: minmax(140px, 1.3fr) minmax(132px, 1fr) minmax(140px, 1.2fr) 24px;
  gap: 6px;
  align-items: center;
}

.match-body-head {
  padding: 0 0 4px;
  font-size: 10.5px;
  color: var(--pt-faint);
}

.match-body-row {
  margin-top: 6px;
}

.match-body-row.has-error :deep(.el-input__wrapper),
.match-body-row.has-error :deep(.el-select__wrapper),
.condition-row.has-error :deep(.el-input__wrapper),
.condition-row.has-error :deep(.el-select__wrapper) {
  box-shadow: 0 0 0 1px var(--pt-danger) inset;
}

.match-body-row-error,
.condition-row-error {
  grid-column: 1 / -1;
  margin: 0 0 2px;
}

.match-body-advanced {
  margin-top: 8px;
}

.match-body-advanced :deep(.collapse-title) {
  flex: 1;
}

.match-body-raw {
  margin-top: 10px;
}

.match-body-raw-label {
  display: block;
  margin-bottom: 4px;
  font-size: 11px;
  color: var(--pt-muted);
}

.match-body-json {
  margin-top: 7px;
  font-size: 11px;
  color: var(--pt-faint);
}

.match-body-json summary {
  cursor: pointer;
}

.match-body-json pre {
  margin: 6px 0 0;
  padding: 8px;
  max-height: 180px;
  overflow: auto;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-sm);
  background: var(--pt-panel);
  color: var(--pt-text);
  font-size: 11px;
}

.condition-row .el-input {
  min-width: 0;
}

.condition-field-skipped {
  flex: 1;
  align-self: center;
  font-size: 11px;
  color: var(--pt-muted);
}

.icon-btn {
  display: grid;
  place-items: center;
  width: 24px;
  height: 24px;
  padding: 0;
  border: 1px solid transparent;
  border-radius: 5px;
  background: transparent;
  color: var(--pt-faint);
  font-size: 16px;
  line-height: 1;
  cursor: pointer;
}

.icon-btn:hover {
  border-color: var(--pt-line);
  background: var(--pt-panel);
  color: var(--pt-danger);
}

.field-error {
  margin-top: 4px;
  font-size: 11px;
  line-height: 16px;
  color: var(--pt-danger);
}

.body-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-top: 5px;
  width: 100%;
  font-size: 11px;
}

.token-hint {
  margin: 5px 0 0;
  font-size: 10.5px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}

.response-grid {
  display: grid;
  grid-template-columns: 132px minmax(0, 1fr);
  gap: 10px;
}

.fault-block {
  display: grid;
  gap: 10px;
}

.fault-presets {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: 8px;
}

.fault-preset {
  display: grid;
  gap: 4px;
  padding: 9px 11px;
  text-align: left;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-sm);
  background: var(--pt-panel-2);
  color: inherit;
  cursor: pointer;
  transition: border-color 0.15s ease, background 0.15s ease;
}

.fault-preset b {
  font-size: 13px;
}

.fault-preset small {
  color: var(--pt-muted);
  font-size: 11px;
  line-height: 1.5;
}

.fault-preset:hover:not(:disabled) {
  border-color: var(--pt-line);
}

.fault-preset.is-active {
  border-color: var(--pt-accent);
  background: var(--pt-accent-soft, var(--pt-panel-2));
}

.fault-preset:disabled {
  cursor: not-allowed;
  opacity: 0.6;
}

.fault-detail {
  display: grid;
  gap: 6px;
  padding: 8px 10px;
  border-left: 2px solid var(--pt-line-soft);
  background: var(--pt-panel-2);
  border-radius: var(--pt-r-sm);
}

.fault-chip {
  color: var(--pt-danger);
  font-weight: 600;
}

.sequence-block {
  display: grid;
  gap: 10px;
}

.sequence-empty {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 8px 10px;
  border: 1px dashed var(--pt-line-soft);
  border-radius: var(--pt-r-sm);
  background: var(--pt-panel-2);
}

.sequence-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.sequence-toolbar-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.sequence-label {
  font-size: 11.5px;
  font-weight: 650;
  color: var(--pt-muted);
}

.sequence-steps {
  display: grid;
  gap: 10px;
}

.sequence-step {
  padding: 10px 12px;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-sm);
  background: var(--pt-panel-2);
}

.sequence-step-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-bottom: 8px;
}

.sequence-step-no {
  font-size: 12px;
  font-weight: 650;
  color: var(--pt-text);
}

.sequence-step-tag {
  padding: 1px 7px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-pill);
  background: var(--pt-panel);
  font-size: 10px;
  color: var(--pt-muted);
}

.sequence-step-tag.is-step-fault {
  border-color: var(--pt-warn-line);
  background: var(--pt-warn-soft);
  color: var(--pt-warn-text);
}

.sequence-step-actions {
  display: flex;
  gap: 2px;
  margin-left: auto;
}

.sequence-step-actions .icon-btn {
  font-size: 13px;
}

.icon-btn:disabled {
  opacity: 0.35;
  cursor: not-allowed;
}

.sequence-step-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(130px, 1fr));
  gap: 10px;
}

.sequence-step :deep(.el-form-item) {
  margin-bottom: 8px;
}

.sequence-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.sequence-block .field-hint {
  margin-top: 0;
}

.form-collapse {
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  overflow: hidden;
}

.form-collapse :deep(.el-collapse-item__header) {
  padding: 0 13px;
  background: var(--pt-panel-2);
  font-size: 12px;
  color: var(--pt-muted);
}

.form-collapse :deep(.el-collapse-item__wrap) {
  background: var(--pt-panel);
}

.form-collapse :deep(.el-collapse-item__content) {
  padding: 12px 13px;
}

.more-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(140px, 1fr));
  gap: 10px;
}

.more-grid :deep(.el-form-item) {
  display: block;
  margin-bottom: 6px;
}

.more-grid :deep(.el-form-item__label) {
  display: block;
  width: 100%;
  padding: 0 0 3px;
  line-height: 16px;
}

.unit-input {
  position: relative;
  display: flex;
  width: 100%;
}

.unit-input :deep(.el-input-number) {
  width: 100%;
}

.unit-input :deep(.el-input__inner) {
  padding-right: 30px;
  font-variant-numeric: tabular-nums;
  text-align: left;
}

.unit-input-suffix {
  position: absolute;
  top: 50%;
  right: 34px;
  transform: translateY(-50%);
  font-size: 10.5px;
  color: var(--pt-faint);
  pointer-events: none;
}

.label-with-help {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.label-help {
  display: inline-grid;
  place-items: center;
  width: 14px;
  height: 14px;
  border: 1px solid var(--pt-line);
  border-radius: 50%;
  color: var(--pt-faint);
  font-size: 9.5px;
  font-weight: 600;
  line-height: 1;
  cursor: help;
}

.order-preview {
  margin-top: 8px;
  padding: 9px 10px;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-sm);
  background: var(--pt-panel-2);
}

.order-preview-head {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 11px;
}

.order-preview-head b {
  font-size: 12px;
  font-weight: 650;
  color: var(--pt-text);
}

.order-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
  margin: 7px 0 0;
  padding: 0;
  list-style: none;
}

.order-list li {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 4px 6px;
  border-radius: 5px;
  font-size: 11px;
  color: var(--pt-muted);
}

.order-list li.is-candidate {
  background: var(--pt-accent-soft);
  color: var(--pt-text);
}

.order-no {
  flex: none;
  display: grid;
  place-items: center;
  width: 16px;
  height: 16px;
  border: 1px solid var(--pt-line);
  border-radius: 50%;
  background: var(--pt-panel);
  font-size: 9.5px;
  font-variant-numeric: tabular-nums;
}

.order-name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.order-priority {
  flex: none;
  font-size: 10px;
  color: var(--pt-faint);
  font-variant-numeric: tabular-nums;
}

.shadow-preview {
  display: flex;
  flex-direction: column;
  gap: 3px;
  margin-top: 8px;
  padding: 8px 10px;
  border: 1px solid var(--pt-warn-line);
  border-radius: var(--pt-r-sm);
  background: var(--pt-warn-soft);
  color: var(--pt-warn-text);
  font-size: 11px;
  line-height: 1.6;
}

.shadow-preview b {
  font-size: 11.5px;
}

.expiry-note {
  margin-top: 2px;
  font-size: 11px;
  line-height: 17px;
}

.template-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding-top: 10px;
  margin-top: 10px;
  border-top: 1px dashed var(--pt-line);
}

.template-select {
  width: 200px;
}

/* ---------- preview rail ---------- */
.preview-rail {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-width: 0;
  align-self: stretch;
}

.preview-card,
.test-card,
.recent-card {
  padding: 13px 14px 14px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel);
  box-shadow: var(--pt-shadow-card);
}

.rail-locked {
  padding: 12px 14px;
  border: 1px dashed var(--pt-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel-2);
  color: var(--pt-muted);
}

.rail-locked b {
  display: block;
  font-size: 12px;
  color: var(--pt-text);
}

.rail-locked p {
  margin: 5px 0 0;
  font-size: 11px;
  line-height: 1.6;
}

.recent-card {
  flex: 1;
  display: flex;
  flex-direction: column;
  min-height: 0;
}

.recent-card .recent-list {
  flex: 1;
  min-height: 0;
  overflow: auto;
  justify-content: space-between;
}

.recent-card .recent-empty {
  flex: 1;
  display: flex;
  align-items: center;
  justify-content: center;
  text-align: center;
}

.rail-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 10px;
}

.rail-kicker {
  display: block;
  font-size: 9.5px;
  font-weight: 700;
  letter-spacing: 0.1em;
  color: var(--pt-faint);
}

.rail-head h3,
.rail-head b {
  margin: 2px 0 0;
  font-size: var(--pt-font-sm);
  font-weight: 650;
  color: var(--pt-text);
}

.rail-head-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: flex-end;
  gap: 4px 8px;
}

.clone-hint {
  margin: 0 0 12px;
  color: var(--pt-faint);
  font-size: 12.5px;
  line-height: 1.6;
}

.clone-source {
  margin: 4px 0 0;
  font-size: 12px;
}

.curl-error {
  margin-bottom: 10px;
}

.rail-head-side {
  display: flex;
  align-items: center;
  gap: 2px;
  flex-shrink: 0;
}

.rail-toggle {
  padding: 0 2px;
  font-size: 11px;
  color: var(--pt-faint);
}

.preview-collapsed-line {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 5px 8px;
  border-radius: 6px;
  background: var(--pt-panel-2);
  font-size: 10.5px;
}

.preview-collapsed-line .el-button {
  margin-left: auto;
}

.preview-line {
  display: flex;
  align-items: flex-start;
  gap: 7px;
  padding: 6px 8px;
  border-radius: 6px;
  background: var(--pt-panel-2);
  font-size: 10.5px;
  line-height: 16px;
}

.preview-url {
  min-width: 0;
  word-break: break-all;
  color: var(--pt-muted);
}

.preview-error {
  margin-top: 8px;
  padding: 6px 8px;
  border: 1px solid var(--pt-danger-outline);
  border-radius: 6px;
  background: var(--pt-p0-soft);
  font-size: 10.5px;
  line-height: 15px;
  color: var(--pt-danger);
}

.preview-body {
  margin: 8px 0 0;
  padding: 10px 11px;
  max-height: 260px;
  overflow: auto;
  border: 1px solid var(--pt-code-line);
  border-radius: 7px;
  background: var(--pt-code-bg);
  color: var(--pt-code-text);
  font-family: var(--pt-mono);
  font-size: 10.5px;
  line-height: 1.65;
  white-space: pre-wrap;
  word-break: break-all;
}

.preview-body.is-editable {
  cursor: pointer;
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
}

.preview-body.is-editable:hover {
  border-color: var(--pt-accent);
  box-shadow: 0 0 0 2px var(--pt-accent-soft, transparent);
}

.preview-body.has-error {
  border-color: var(--pt-danger-outline);
  opacity: 0.75;
}

.preview-meta {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: 7px;
  font-size: 10.5px;
  color: var(--pt-faint);
}

.preview-headers {
  max-height: 72px;
  overflow: auto;
  margin-top: 7px;
  padding-top: 7px;
  border-top: 1px dashed var(--pt-line-soft);
  font-size: 10px;
  line-height: 15px;
  color: var(--pt-faint);
}

.preview-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-top: 10px;
}

.preview-curl {
  margin-top: 9px;
  padding: 8px 9px;
  border: 1px solid var(--pt-code-line);
  border-radius: 7px;
  background: var(--pt-code-bg);
}

.curl-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 5px;
  font-size: 9.5px;
  letter-spacing: 0.04em;
  color: var(--pt-faint);
}

.copy-command {
  padding: 0;
  border: none;
  background: transparent;
  color: var(--pt-accent-text);
  font-size: 10px;
  cursor: pointer;
}

.copy-command:hover {
  text-decoration: underline;
}

.curl-code {
  margin: 0;
  max-height: 92px;
  overflow: auto;
  color: var(--pt-code-text);
  font-size: 10px;
  line-height: 1.55;
  white-space: pre-wrap;
  word-break: break-all;
}

.recent-empty {
  padding: 9px 2px 3px;
  font-size: 11px;
  line-height: 16px;
  color: var(--pt-faint);
}

.recent-list {
  display: flex;
  flex-direction: column;
  margin: 0 -6px;
  padding: 0;
  list-style: none;
}

.recent-list li {
  display: block;
  margin: 0;
  padding: 0;
}

.recent-item {
  display: grid;
  grid-template-columns: 58px 34px minmax(0, 1fr) 24px 34px;
  align-items: center;
  gap: 5px;
  width: 100%;
  padding: 4px 6px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--pt-text);
  font: inherit;
  font-size: 10.5px;
  text-align: left;
  cursor: pointer;
}

.recent-item:hover {
  background: var(--pt-row-hover);
}

.recent-item:focus-visible {
  outline: 2px solid var(--pt-accent);
  outline-offset: -2px;
}

.recent-item.is-active {
  background: var(--pt-accent-soft);
  box-shadow: inset 2px 0 0 var(--pt-accent);
}

.recent-item.is-active .recent-path {
  color: var(--pt-text);
}

.recent-time {
  font-size: 10px;
  color: var(--pt-faint);
}

.recent-method {
  font-weight: 700;
  color: var(--pt-text);
}

.recent-path {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--pt-muted);
}

.recent-status {
  text-align: right;
  font-size: 10px;
  color: var(--pt-muted);
}

.recent-status.is-ok {
  color: var(--pt-ok-text);
}

.recent-status.is-warn {
  color: var(--pt-warn);
}

.recent-status.is-error {
  color: var(--pt-danger);
}

.recent-flag {
  text-align: right;
  font-size: 10px;
}

.recent-flag.is-hit {
  color: var(--pt-ok-text);
}

.recent-flag.is-miss {
  color: var(--pt-faint);
}

.log-detail-scrim {
  display: none;
}

@media (max-width: 1100px) {
  .log-detail-scrim {
    display: block;
    position: fixed;
    inset: 0;
    z-index: 1300;
    padding: 0;
    border: 0;
    background: var(--pt-scrim);
  }
}

.rail-hint {
  margin: 0 0 10px;
  font-size: 11px;
  line-height: 16px;
  color: var(--pt-muted);
}

.test-card :deep(.el-form-item) {
  margin-bottom: 8px;
}

.test-card :deep(.el-form-item__label) {
  padding-bottom: 3px;
  font-size: 11px;
  line-height: 15px;
  color: var(--pt-muted);
}

.test-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.test-headers {
  margin-top: 10px;
  padding: 9px 11px;
  border: 1px dashed var(--pt-line);
  border-radius: var(--pt-r-sm);
}

.test-other-rule {
  margin-top: 8px;
  padding: 7px 9px;
  border: 1px solid var(--pt-warn-line);
  border-radius: var(--pt-r-sm);
  background: var(--pt-warn-soft);
  color: var(--pt-warn-text);
  font-size: 11px;
  line-height: 1.6;
}

.conflict-diff {
  display: block;
  margin-top: 2px;
  color: var(--pt-warn-text);
  font-size: 10.5px;
  line-height: 1.5;
}

.conflict-conditions {
  display: inline-block;
  font-size: 10.5px;
  line-height: 1.6;
  color: var(--pt-muted);
  word-break: break-word;
}

.test-result {
  margin-top: 12px;
  padding-top: 11px;
  border-top: 1px dashed var(--pt-line);
}

.result-summary {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 11px;
}

.match-state {
  padding: 2px 6px;
  border-radius: var(--pt-r-pill);
  font-size: 10px;
  font-weight: 600;
}

.match-state.is-hit {
  background: var(--pt-ok-soft);
  color: var(--pt-ok-text);
}

.match-state.is-miss {
  background: var(--pt-p0-soft);
  color: var(--pt-danger);
}

.compare-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 8px;
  align-items: stretch;
  margin-top: 10px;
}

.compare-side {
  min-width: 0;
}

.compare-label {
  margin-bottom: 4px;
  font-size: 9.5px;
  font-weight: 700;
  letter-spacing: 0.08em;
  color: var(--pt-faint);
}

.compare-line {
  padding: 5px 7px;
  border-radius: 5px;
  background: var(--pt-panel-2);
  font-size: 10px;
  line-height: 15px;
  word-break: break-all;
  color: var(--pt-muted);
}

.compare-body {
  margin: 5px 0 0;
  padding: 7px 8px;
  max-height: 120px;
  overflow: auto;
  border: 1px solid var(--pt-code-line);
  border-radius: 6px;
  background: var(--pt-code-bg);
  color: var(--pt-code-text);
  font-family: var(--pt-mono);
  font-size: 10px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-all;
}

.compare-empty {
  margin-top: 5px;
  font-size: 10px;
  color: var(--pt-faint);
}

.compare-arrow {
  display: none;
}

.miss-reasons {
  display: flex;
  flex-direction: column;
  gap: 2px;
  margin-top: 9px;
  padding: 8px 9px;
  border: 1px solid var(--pt-danger-outline);
  border-radius: 6px;
  background: var(--pt-p0-soft);
  font-size: 10.5px;
  line-height: 15px;
  color: var(--pt-danger);
}

.miss-reasons b {
  font-size: 10px;
  letter-spacing: 0.04em;
  text-transform: uppercase;
}

.result-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  margin-top: 8px;
}

.trace-line {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 9.5px;
  color: var(--pt-faint);
  max-width: 150px;
}

/* ---------- focus: conclusion, create steps, success ---------- */
.page :deep(.ui-page-title) {
  font-size: 17px;
}

.rule-conclusion {
  min-width: 0;
}

.conclusion-line {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.conclusion-path {
  font-size: 16px;
  font-weight: 650;
  color: var(--pt-text);
  word-break: break-all;
}

.conclusion-meta {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  margin: 5px 0 0;
  font-size: 12px;
  color: var(--pt-muted);
}

.conclusion-meta code {
  font-size: 11px;
  color: var(--pt-faint);
}

.conclusion-sep {
  color: var(--pt-line-active);
}

.example-card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-top: 10px;
  padding: 10px 12px;
  border: 1px dashed var(--pt-accent-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-accent-soft);
}

.example-copy {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.example-kicker {
  font-size: 10.5px;
  font-weight: 700;
  letter-spacing: 0.06em;
  color: var(--pt-accent-text);
}

.example-copy code {
  font-size: 12.5px;
  color: var(--pt-text);
}

.example-copy small {
  font-size: 12px;
  color: var(--pt-muted);
}

.create-steps {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  margin: 12px 20px 0;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel-2);
  overflow: hidden;
}

.create-step {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 14px;
  border: 0;
  border-right: 1px solid var(--pt-line-soft);
  background: transparent;
  color: var(--pt-muted);
  text-align: left;
  cursor: pointer;
  transition: background-color var(--pt-dur-fast) var(--pt-ease-out);
}

.create-step:last-child {
  border-right: 0;
}

.create-step:hover:not(:disabled) {
  background: var(--pt-row-hover);
}

.create-step:focus-visible {
  outline: 2px solid var(--pt-focus);
  outline-offset: -2px;
}

.create-step.is-active {
  background: var(--pt-panel);
  box-shadow: inset 0 -2px 0 var(--pt-accent);
}

.create-step.is-blocked {
  color: var(--pt-text-disabled);
  cursor: not-allowed;
}

.create-step-no {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 22px;
  height: 22px;
  border: 1px solid var(--pt-line);
  border-radius: 50%;
  background: var(--pt-panel);
  font-size: 11px;
  font-weight: 700;
  color: var(--pt-muted);
}

.create-step.is-active .create-step-no {
  border-color: var(--pt-accent);
  background: var(--pt-accent);
  color: var(--pt-white);
}

.create-step.is-done .create-step-no {
  border-color: var(--pt-ok-line);
  background: var(--pt-ok-soft);
  color: var(--pt-ok-text);
}

.create-step-copy {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}

.create-step-copy b {
  font-size: 12.5px;
  font-weight: 650;
  color: var(--pt-text);
}

.create-step.is-active .create-step-copy b {
  color: var(--pt-accent-text);
}

.create-step.is-blocked .create-step-copy b {
  color: var(--pt-text-disabled);
}

.create-step-copy small {
  font-size: 11px;
  color: var(--pt-faint);
}

.create-step-nav {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 2px 0 0;
}

.step-hint {
  font-size: 12px;
  line-height: 1.6;
  color: var(--pt-danger);
}

.step-hint.muted {
  color: var(--pt-muted);
}

.step-nav-actions {
  display: flex;
  gap: 8px;
  margin-left: auto;
}

.create-success {
  padding: 18px;
  border: 1px solid var(--pt-ok-line);
  border-radius: var(--pt-r-panel);
  background: var(--pt-ok-soft);
}

.success-head {
  display: flex;
  align-items: flex-start;
  gap: 12px;
}

.success-mark {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 30px;
  height: 30px;
  border-radius: 50%;
  background: var(--pt-ok);
  color: var(--pt-white);
}

.success-copy {
  flex: 1;
  min-width: 0;
}

.success-copy h3 {
  margin: 0;
  font-size: 15px;
  font-weight: 700;
  color: var(--pt-text);
}

.success-copy p {
  margin: 2px 0 0;
  font-size: 12px;
  color: var(--pt-muted);
}

.success-route {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: 14px;
  padding: 10px 12px;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel);
}

.success-url {
  flex: 1 1 240px;
  min-width: 0;
  font-size: 11.5px;
  color: var(--pt-text);
  word-break: break-all;
}

.success-suggestions {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
  margin-top: 12px;
}

.success-suggestion {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 11px 13px;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel);
  color: var(--pt-text);
  text-align: left;
  cursor: pointer;
}

.success-suggestion:hover {
  border-color: var(--pt-line);
  background: var(--pt-row-hover);
}

.success-suggestion:focus-visible {
  outline: 2px solid var(--pt-focus);
  outline-offset: 2px;
}

.success-suggestion.is-primary {
  border-color: var(--pt-accent-line);
  background: var(--pt-accent-soft);
}

.success-suggestion b {
  font-size: 13px;
}

.success-suggestion span:last-child {
  font-size: 11.5px;
  color: var(--pt-muted);
}

.suggestion-kicker {
  font-size: 10px;
  font-weight: 700;
  letter-spacing: 0.06em;
  color: var(--pt-accent-text);
}

.success-result {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-top: 12px;
  font-size: 12px;
}

.success-foot {
  display: flex;
  gap: 4px;
  margin-top: 10px;
}

.view-summary {
  padding: 16px 18px;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-panel);
  background: var(--pt-panel);
}

.view-summary-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding-bottom: 12px;
  border-bottom: 1px solid var(--pt-line-soft);
}

.view-kicker {
  font-size: 10.5px;
  font-weight: 700;
  letter-spacing: 0.06em;
  color: var(--pt-faint);
}

.view-summary-head h3 {
  margin: 2px 0 0;
  font-size: 14px;
  font-weight: 700;
  color: var(--pt-text);
}

.view-block {
  margin-top: 12px;
}

.view-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

.view-label {
  display: block;
  margin-bottom: 4px;
  font-size: 11px;
  font-weight: 600;
  color: var(--pt-faint);
}

.view-strong {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  color: var(--pt-text);
}

.view-block p.muted,
.view-empty {
  margin: 2px 0 0;
  font-size: 12px;
  color: var(--pt-muted);
}

.view-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.view-chip {
  padding: 2px 8px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-pill);
  background: var(--pt-panel-2);
  font-size: 11px;
  color: var(--pt-muted);
}

.view-body,
.review-body {
  margin: 12px 0 0;
  padding: 10px 12px;
  max-height: 260px;
  overflow: auto;
  border: 1px solid var(--pt-code-line);
  border-radius: var(--pt-r-sm);
  background: var(--pt-code-bg);
  color: var(--pt-code-text);
  font-size: 11.5px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-word;
}

.view-hint {
  margin: 12px 0 0;
  font-size: 12px;
  color: var(--pt-muted);
}

.review-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

.review-item {
  display: flex;
  flex-direction: column;
  gap: 3px;
  padding: 11px 13px;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel-2);
}

.review-item b {
  font-size: 13px;
  color: var(--pt-text);
}

.review-item small {
  font-size: 11.5px;
  color: var(--pt-muted);
}

.review-label {
  font-size: 10.5px;
  font-weight: 700;
  letter-spacing: 0.05em;
  color: var(--pt-faint);
}

.review-conditions {
  margin-top: 12px;
}

.review-hint {
  margin: 10px 0 0;
  font-size: 12px;
  color: var(--pt-muted);
}

@media (max-width: 760px) {
  .create-steps {
    grid-template-columns: minmax(0, 1fr);
  }

  .create-step {
    border-right: 0;
    border-bottom: 1px solid var(--pt-line-soft);
  }

  .create-step:last-child {
    border-bottom: 0;
  }

  .success-suggestions,
  .view-grid,
  .review-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

/* ---------- footer ---------- */
.editor-savebar {
  position: sticky;
  bottom: 0;
  z-index: 2;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-3);
  padding: 11px 20px;
  border-top: 1px solid var(--pt-line);
  border-radius: 0 0 var(--pt-r-panel) var(--pt-r-panel);
  background: var(--pt-panel);
}

.dirty-note {
  font-size: var(--pt-font-xs);
  color: var(--pt-warn);
}

.savebar-actions {
  display: flex;
  gap: var(--pt-space-2);
}

/* Keep the three panes side by side down to 1260px; below that the list
   becomes a drawer so the editor + preview rail keep their minimum width. */
@media (max-width: 1259px) {
  .rules-layout {
    grid-template-columns: minmax(0, 1fr);
  }

  .rule-list-panel {
    position: fixed;
    top: 0;
    bottom: 0;
    left: 0;
    z-index: 60;
    width: min(400px, 92vw);
    max-height: none;
    padding: 16px 14px;
    border-left: none;
    border-radius: 0 var(--pt-r-panel) var(--pt-r-panel) 0;
    transform: translateX(-100%);
    visibility: hidden;
    transition:
      transform var(--pt-dur-slow) var(--pt-ease-out),
      visibility var(--pt-dur-slow) var(--pt-ease-out);
  }

  .rule-list-panel.is-open {
    transform: translateX(0);
    visibility: visible;
    box-shadow: 16px 0 42px var(--pt-drawer-shadow);
  }

  .list-scrim {
    display: block;
    position: fixed;
    inset: 0;
    z-index: 55;
    background: var(--pt-scrim-soft);
  }

  .el-button.list-toggle,
  .el-button.list-close {
    display: inline-flex;
  }
}

@media (max-width: 1100px) {
  .log-workspace {
    grid-template-columns: minmax(0, 1fr);
  }

  .log-workspace-list {
    position: static;
    max-height: none;
  }
}

@media (max-width: 1000px) {
  .editor-body {
    grid-template-columns: minmax(0, 1fr);
  }

  .preview-rail {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    align-items: start;
  }

  .log-workspace {
    grid-column: 1 / -1;
  }

  .recent-card {
    grid-column: 1 / -1;
  }

  .editor-placeholder {
    grid-template-columns: minmax(0, 1fr);
  }

  .placeholder-main {
    padding: 30px 32px 8px;
  }

  .placeholder-rail {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    align-items: start;
    padding: 0 32px 28px;
  }

  .placeholder-card:first-child {
    flex: none;
  }
}

@media (max-width: 960px) {
  .endpoint-grid {
    grid-template-columns: 88px minmax(0, 1fr);
  }

  .more-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

@media (max-width: 760px) {
  .editor-head {
    flex-wrap: wrap;
  }

  .editor-actions {
    width: 100%;
    justify-content: flex-start;
  }

  .editor-head,
  .editor-body,
  .editor-savebar {
    padding-left: 13px;
    padding-right: 13px;
  }

  .preview-rail {
    grid-template-columns: minmax(0, 1fr);
  }

  .recent-card {
    grid-column: auto;
  }

  .context-banner,
  .saved-banner {
    margin-left: 13px;
    margin-right: 13px;
  }

  .endpoint-grid {
    grid-template-columns: minmax(0, 1fr);
    grid-template-areas:
      'method'
      'env'
      'path';
  }

  .response-grid {
    grid-template-columns: minmax(0, 1fr);
  }

  .condition-row {
    grid-template-columns: minmax(0, 1fr) 18px minmax(0, 1fr) 24px;
  }

  .condition-row-ops {
    grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  }

  .condition-row-ops .icon-btn {
    justify-self: end;
  }

  .match-body-head {
    display: none;
  }

  .match-body-row {
    grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) 24px;
  }

  .match-body-row > :nth-child(3) {
    grid-column: 1 / 3;
  }

  .match-body-row > .icon-btn {
    grid-column: 3;
    grid-row: 1;
    justify-self: end;
  }

  .editor-placeholder {
    min-height: 0;
  }

  .placeholder-main {
    padding: 24px 18px 6px;
  }

  .placeholder-rail {
    grid-template-columns: minmax(0, 1fr);
    padding: 0 18px 22px;
  }

  .editor-savebar {
    flex-wrap: wrap;
  }

  .savebar-actions {
    width: 100%;
    flex-wrap: wrap;
    justify-content: flex-end;
  }
}

.rule-list-skeleton {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 6px 2px;
}

.skeleton-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 9px 10px;
  border-radius: var(--pt-r-sm, 8px);
  background: var(--pt-panel-2);
}

.skeleton-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--pt-line);
  flex: 0 0 auto;
}

.skeleton-line {
  height: 10px;
  border-radius: var(--pt-r-pill, 99px);
  background: linear-gradient(90deg, var(--pt-panel-3), var(--pt-line-soft), var(--pt-panel-3));
  background-size: 200% 100%;
  animation: skeleton-shimmer 1.4s ease-in-out infinite;
}

.skeleton-method {
  width: 36px;
  flex: 0 0 auto;
}

.skeleton-path {
  width: 34%;
}

.skeleton-name {
  width: 28%;
}

@keyframes skeleton-shimmer {
  0% { background-position: 200% 0; }
  100% { background-position: -200% 0; }
}

.row-menu-stack {
  display: flex;
  flex-direction: column;
  line-height: 1.35;
  padding: 2px 0;
}

.row-menu-stack small {
  font-size: 11px;
  color: var(--pt-muted);
}

.exact-exception-banner {
  margin-top: 8px;
  padding: 8px 10px;
  border-radius: var(--pt-r-sm, 8px);
  border: 1px solid var(--pt-purple-line);
  background: var(--pt-purple-soft);
  font-size: 12px;
  line-height: 1.5;
  color: var(--pt-text);
}

.exact-exception-line {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.exact-exception-kicker {
  font-weight: 600;
  color: var(--pt-purple-text);
}

.exact-exception-preview {
  word-break: break-all;
}

.exact-exception-hint {
  margin: 4px 0;
  color: var(--pt-muted);
}

.path-batch-link {
  margin-top: 2px;
  line-height: 1.4;
}

@media (prefers-reduced-motion: reduce) {
  .skeleton-line {
    animation: none;
  }
}

.token-chips {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  margin: 6px 0 0;
  font-size: 12px;
}

.token-chip {
  border: 1px solid var(--el-border-color);
  border-radius: 3px;
  background: var(--el-fill-color-blank);
  color: var(--el-text-color-regular);
  font-size: 12px;
  padding: 1px 7px;
  cursor: pointer;
}

.token-chip:hover {
  color: var(--el-color-primary);
  border-color: var(--el-color-primary);
}

</style>

