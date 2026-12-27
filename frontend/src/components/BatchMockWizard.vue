<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import axios from 'axios'
import { ElMessage, ElMessageBox } from '../element'
import { listLogs } from '../api/logs'
import {
  createBatchHttpRules,
  listHttpRules,
  previewBatchHttpRules,
  previewOpenApiImport
} from '../api/httpRules'
import { concreteMockPath, mockBaseUrl } from '../utils/endpoint'
import { isTemplateRule, methodMatches, pathPatternsOverlap } from '../utils/rulePrecedence'
import {
  CONDITION_OPERATORS,
  CONDITION_SOURCES,
  DEFAULT_STATUS_CODE,
  DEFAULT_UNIFORM_BODY,
  RESPONSE_STRATEGIES,
  buildPreviewPayload,
  buildSuccessCurl,
  buildSummaryItems,
  conditionChips,
  conditionRowsFromRule,
  conditionRowsPayload,
  conditionsSummary,
  conflictDescription,
  defaultRuleNameForInterface,
  expiryLabel,
  expiryToPayload,
  extractConflicts,
  faultBatchNotice,
  filterInterfaces,
  formatJsonBody,
  groupInterfacesByTag,
  interfacesFromOpenApiRows,
  interfacesFromRecentLogs,
  makeConditionRow,
  normalizePrefixInput,
  primaryActionLabel,
  responseModeSummary,
  responsePatchFromRule,
  step1Blocker,
  step2Blocker,
  validateConditionRows,
  validateResponseBodyJson
} from '../utils/batchMock'
import {
  DEFAULT_FAULT_HOLD_MS,
  MAX_FAULT_HOLD_MS,
  MIN_FAULT_HOLD_MS,
  RESPONSE_PRESETS,
  faultInjectionError,
  responsePresetPatch
} from '../utils/ruleFields'
import PtBadge from './ui/PtBadge.vue'
import PtIcon from './ui/PtIcon.vue'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  projectId: { type: Number, default: null },
  projectCode: { type: String, default: '' },
  environments: { type: Array, default: () => [] },
  defaultEnvironmentId: { type: Number, default: null },
  rules: { type: Array, default: () => [] },
  prefillPrefix: { type: String, default: '' }
})

const emit = defineEmits(['update:modelValue', 'created', 'open-rule', 'open-rules'])

const visible = computed({
  get: () => props.modelValue,
  set: (value) => emit('update:modelValue', value)
})

const METHOD_OPTIONS = ['ANY', 'GET', 'POST', 'PUT', 'DELETE', 'PATCH', 'HEAD', 'OPTIONS']
const OPERATOR_LABELS = {
  equals: '等于',
  notEquals: '不等于',
  contains: '包含',
  regex: '正则',
  exists: '存在',
  notExists: '不存在'
}
const SOURCE_LABELS = { HEADER: 'Header', QUERY: 'Query', BODY: 'Body' }

const step = ref(1)
const environmentId = ref(null)
const method = ref('ANY')
const rangeType = ref('prefix')
const prefixInput = ref('')
const interfaceSource = ref('openapi')
const openApiFile = ref(null)
const openApiFileName = ref('')
const openApiRows = ref([])
const openApiLoading = ref(false)
const openApiError = ref('')
const fileInput = ref(null)
const recordedLogs = ref([])
const recordedLoaded = ref(false)
const recordedLoading = ref(false)
const recordedError = ref('')
const recordedLoadedEnvironmentId = ref(null)
const searchKeyword = ref('')
const selectedOpenApiKeys = ref([])
const selectedRecordedKeys = ref([])
const strategy = ref('uniform')
const conditionRows = ref([])
// 模板复用（backlog #5）：统一条件 / 统一响应都可以先从当前环境的已有规则整套套用。
const reuseRules = ref([])
const reuseRulesLoaded = ref(false)
const conditionReuseRuleId = ref(null)
const responseReuseRuleId = ref(null)
const uniformStatusCode = ref(DEFAULT_STATUS_CODE)
const uniformBody = ref(DEFAULT_UNIFORM_BODY)
/**
 * 「响应方式」预设：一次选择作用到本批全部规则，默认「正常」。底层拆成 `delayMs` + `faultInjection`
 * 两个真实字段（与规则编辑器共用 responsePresetPatch），预览、确认页与最终写入说的是同一件事。
 */
const responsePreset = ref('normal')
const slowSeconds = ref(3)
const timeoutHoldMs = ref(DEFAULT_FAULT_HOLD_MS)
const responseModePatch = computed(() => responsePresetPatch(responsePreset.value, {
  seconds: slowSeconds.value,
  holdMs: timeoutHoldMs.value
}))
const responseModeText = computed(() => responseModeSummary({
  delayMs: responseModePatch.value.delayMs,
  faultInjection: responseModePatch.value.faultInjection
}))
const responseModeBlocked = computed(() => faultInjectionError(responseModePatch.value.faultInjection))
const expiryMode = ref('permanent')
const customExpiresAt = ref(null)
const ruleName = ref('')
const enabledAfterCreate = ref(true)
const preview = ref(null)
const previewLoading = ref(false)
const previewError = ref('')
const previewChanged = ref(false)
const createError = ref('')
const submitting = ref(false)
const idempotencyKey = ref('')
const conflictVisible = ref(false)
const conflictList = ref([])
const result = ref(null)
const resultEnabled = ref(true)
const resultConditions = ref([])
const resultTest = ref(null)
const testing = ref(false)
const resultEnvironment = ref(null)
let lastPreviewFingerprint = ''
let wizardBodyRef = ref(null)

const selectedEnvironment = computed(() =>
  props.environments.find((env) => env.id === environmentId.value) || null)
const isProductionEnv = computed(() => selectedEnvironment.value?.production === true)
const envCode = computed(() => selectedEnvironment.value?.code || '')
const environmentLabel = computed(() => selectedEnvironment.value
  ? `${selectedEnvironment.value.name}（${selectedEnvironment.value.code}）`
  : '')
const prefixResult = computed(() => normalizePrefixInput(prefixInput.value))

const openApiItems = computed(() => interfacesFromOpenApiRows(openApiRows.value))
const recordedItems = computed(() => interfacesFromRecentLogs(recordedLogs.value))
const currentItems = computed(() =>
  interfaceSource.value === 'openapi' ? openApiItems.value : recordedItems.value)
const currentSelectedKeys = computed(() =>
  interfaceSource.value === 'openapi' ? selectedOpenApiKeys.value : selectedRecordedKeys.value)
const filteredItems = computed(() => filterInterfaces(currentItems.value, searchKeyword.value))
const groupedItems = computed(() =>
  groupInterfacesByTag(filteredItems.value, new Set(currentSelectedKeys.value)))
const selectedOpenApiItems = computed(() =>
  openApiItems.value.filter((item) => selectedOpenApiKeys.value.includes(item.key)))
const selectedRecordedItems = computed(() =>
  recordedItems.value.filter((item) => selectedRecordedKeys.value.includes(item.key)))
const selectedInterfaces = computed(() => [...selectedOpenApiItems.value, ...selectedRecordedItems.value])
const currentLoading = computed(() =>
  interfaceSource.value === 'openapi' ? openApiLoading.value : recordedLoading.value)
const currentError = computed(() =>
  interfaceSource.value === 'openapi' ? openApiError.value : recordedError.value)

const allFilteredSelected = computed(() => {
  const selectable = filteredItems.value.filter((item) => !item.disabled)
  return selectable.length > 0 && selectable.every((item) => isInterfaceSelected(item))
})
const someFilteredSelected = computed(() =>
  filteredItems.value.some((item) => !item.disabled && isInterfaceSelected(item)))

const overlapRules = computed(() => {
  if (!selectedEnvironment.value || !Array.isArray(props.rules) || !props.rules.length) return []
  const patterns = []
  if (rangeType.value === 'prefix') {
    if (!prefixResult.value.ok) return []
    patterns.push({ method: method.value, path: prefixResult.value.wildcard })
  } else {
    selectedInterfaces.value.forEach((item) => {
      patterns.push({ method: item.method || method.value, path: item.path })
    })
  }
  if (!patterns.length) return []
  return props.rules.filter((rule) => {
    if (!rule || rule.environmentId !== selectedEnvironment.value.id) return false
    if (!rule.enabled || isTemplateRule(rule)) return false
    if (rule.expiresAt && new Date(rule.expiresAt).getTime() <= Date.now()) return false
    return patterns.some((pattern) =>
      methodMatches(pattern.method, rule.method) && pathPatternsOverlap(pattern.path, rule.path))
  })
})

const overlapSummary = computed(() => {
  const names = overlapRules.value.slice(0, 2).map((rule) =>
    `#${rule.id} ${rule.name || `${rule.method} ${rule.path}`}`)
  return `${names.join('、')}${overlapRules.value.length > 2 ? ' 等' : ''}`
})

const step1Message = computed(() => step1Blocker({
  isProduction: isProductionEnv.value,
  environmentId: environmentId.value,
  rangeType: rangeType.value,
  prefixResult: prefixResult.value,
  selectedInterfaces: selectedInterfaces.value
}))

const expiryBlockedReason = computed(() => {
  if (expiryMode.value !== 'custom') return ''
  if (!customExpiresAt.value) return '请选择过期时间'
  const time = new Date(customExpiresAt.value).getTime()
  if (!Number.isFinite(time)) return '过期时间格式不合法'
  if (time <= Date.now()) return '过期时间需晚于当前时间'
  return ''
})

const step2Message = computed(() => {
  const base = step2Blocker({
    isProduction: isProductionEnv.value,
    rangeType: rangeType.value,
    selectedInterfaces: selectedInterfaces.value,
    strategy: strategy.value,
    conditionRows: conditionRows.value,
    uniformBody: uniformBody.value,
    delayMs: responseModePatch.value.delayMs,
    faultInjection: responseModePatch.value.faultInjection
  })
  return base || expiryBlockedReason.value
})

const conditionValidation = computed(() => validateConditionRows(conditionRows.value))
const conditionErrorsByIndex = computed(() => {
  const map = {}
  conditionValidation.value.errors.forEach((item) => {
    if (map[item.index] == null) map[item.index] = item.message
  })
  return map
})
const callerExampleText = computed(() => {
  const parts = conditionRows.value
    .filter((row) => String(row.field || '').trim())
    .map((row) => {
      const source = String(row.source || 'HEADER').toUpperCase()
      const field = String(row.field || '').trim()
      const value = String(row.value ?? '').trim()
      const op = row.operator || 'equals'
      if (source === 'HEADER') return `-H '${field}: ${op === 'exists' || op === 'notExists' ? '' : (value || '<value>')}'`
      if (source === 'QUERY') return op === 'exists' || op === 'notExists'
        ? `${field}（${OPERATOR_LABELS[op]}）`
        : `${field}=${value || '<value>'}`
      return `请求体 ${field} ${OPERATOR_LABELS[op] || op} ${op === 'exists' || op === 'notExists' ? '' : (value || '<value>')}`.trim()
    })
  return parts.length ? `调用方视角：${parts.join(' · ')}` : ''
})

const responseJsonError = computed(() =>
  strategy.value === 'uniform' ? validateResponseBodyJson(uniformBody.value) : '')

const ruleNamePlaceholder = computed(() => rangeType.value === 'prefix'
  ? `${prefixResult.value.normalized || '/api/pay'} 前缀 Mock`
  : '留空按接口名称自动命名')
const ruleNameHint = computed(() => rangeType.value === 'prefix'
  ? `留空自动命名为「${prefixResult.value.normalized || '/api/pay'} 前缀 Mock」`
  : '留空将按各接口的文档名称 / 最后路径段自动生成名称')

const rangeCount = computed(() =>
  rangeType.value === 'interfaces' ? selectedInterfaces.value.length : 1)
const previewBadgeText = computed(() =>
  rangeType.value === 'interfaces' ? `${selectedInterfaces.value.length} 条精确规则` : '1 条通配规则')

/** 「响应方式」选中超时 / 断连时，同屏联动「本批 N 条都会中招」，随勾选清单与前缀输入实时更新。 */
const faultNotice = computed(() => faultBatchNotice({
  responsePreset: responsePreset.value,
  rangeType: rangeType.value,
  selectedInterfaces: selectedInterfaces.value,
  candidateItems: [...openApiItems.value, ...recordedItems.value],
  prefixResult: prefixResult.value
}))

const previewPayload = computed(() => {
  const expiry = expiryToPayload(expiryMode.value, customExpiresAt.value)
  return buildPreviewPayload({
    environmentId: environmentId.value,
    method: method.value,
    rangeType: rangeType.value,
    normalizedPrefix: prefixResult.value.normalized,
    prefixResult: prefixResult.value,
    selectedInterfaces: selectedInterfaces.value,
    conditionRows: conditionRows.value,
    strategy: strategy.value,
    uniformStatusCode: uniformStatusCode.value,
    uniformBody: uniformBody.value,
    delayMs: responseModePatch.value.delayMs,
    faultInjection: responseModePatch.value.faultInjection,
    ruleName: ruleName.value,
    priority: 0,
    enabled: enabledAfterCreate.value,
    expiresAt: expiry.expiresAt,
    permanent: expiry.permanent
  })
})

const summaryItems = computed(() => buildSummaryItems({
  environmentLabel: environmentLabel.value,
  rangeType: rangeType.value,
  normalizedPrefix: prefixResult.value.normalized,
  prefixResult: prefixResult.value,
  selectedInterfaces: selectedInterfaces.value,
  method: method.value,
  conditionRows: conditionRows.value,
  strategy: strategy.value,
  delayMs: responseModePatch.value.delayMs,
  faultInjection: responseModePatch.value.faultInjection,
  expiryMode: expiryMode.value,
  customExpiresAt: customExpiresAt.value,
  ruleName: ruleName.value,
  enabled: enabledAfterCreate.value
}, preview.value))

const previewRulesForDisplay = computed(() => {
  if (preview.value?.rules?.length) return preview.value.rules
  if (rangeType.value === 'prefix') {
    const path = prefixResult.value.wildcard || '/**'
    return [{
      method: method.value,
      path,
      name: ruleName.value.trim() || `${prefixResult.value.normalized || ''} 前缀 Mock`,
      enabled: enabledAfterCreate.value,
      statusCode: strategy.value === 'uniform' ? uniformStatusCode.value : DEFAULT_STATUS_CODE,
      matchConditions: conditionRows.value.length ? conditionRowsPayload(conditionRows.value) : []
    }]
  }
  return selectedInterfaces.value.map((item) => ({
    method: item.method,
    path: item.path,
    name: ruleName.value.trim() || defaultRuleNameForInterface(item),
    enabled: enabledAfterCreate.value,
    statusCode: strategy.value === 'uniform' ? uniformStatusCode.value : (Number(item.statusCode) || DEFAULT_STATUS_CODE),
    matchConditions: conditionRows.value.length ? conditionRowsPayload(conditionRows.value) : []
  }))
})

const actionLabel = computed(() => {
  if (submitting.value) return '提交中…'
  if (createError.value) return '重试'
  return primaryActionLabel(preview.value?.count ?? rangeCount.value, enabledAfterCreate.value)
})

const primaryCreateRule = computed(() => result.value?.created?.[0] || null)
const resultUrl = computed(() => {
  const rule = primaryCreateRule.value
  if (!rule) return ''
  return `${mockBaseUrl(props.projectCode)}${concreteMockPath(rule.path)}`
})
const resultCurl = computed(() => buildSuccessCurl({
  method: primaryCreateRule.value?.method || method.value,
  url: resultUrl.value,
  envCode: resultEnvironment.value?.code || envCode.value,
  conditions: resultConditions.value
}))
const resultConditionChips = computed(() => conditionChips(resultConditions.value))

const isDirty = computed(() => step.value < 4 && (
  step.value > 1
  || prefixInput.value.trim() !== ''
  || selectedInterfaces.value.length > 0
  || conditionRows.value.length > 0
  || ruleName.value.trim() !== ''
  || strategy.value !== 'uniform'
  || uniformBody.value !== DEFAULT_UNIFORM_BODY
  || uniformStatusCode.value !== DEFAULT_STATUS_CODE
  || responsePreset.value !== 'normal'
  || expiryMode.value !== 'permanent'
  || Boolean(customExpiresAt.value)
  || enabledAfterCreate.value === false
))

watch(
  () => props.modelValue,
  (open) => {
    if (open) resetWizard()
  }
)

watch(environmentId, (next, previous) => {
  if (next === previous) return
  clearOpenApiFile()
  recordedLogs.value = []
  recordedLoaded.value = false
  recordedLoadedEnvironmentId.value = null
  selectedRecordedKeys.value = []
  selectedOpenApiKeys.value = []
  if (rangeType.value === 'interfaces' && interfaceSource.value === 'recorded') {
    loadRecordedLogs()
  }
})

watch(interfaceSource, (value) => {
  searchKeyword.value = ''
  if (value === 'recorded') loadRecordedLogs()
})

watch(rangeType, (value) => {
  if (value === 'interfaces' && interfaceSource.value === 'recorded') loadRecordedLogs()
})

watch(
  [
    environmentId, method, rangeType, prefixInput,
    selectedOpenApiKeys, selectedRecordedKeys,
    strategy, conditionRows, uniformStatusCode, uniformBody,
    responsePreset, slowSeconds, timeoutHoldMs,
    expiryMode, customExpiresAt, ruleName, enabledAfterCreate
  ],
  () => {
    if (submitting.value) return
    // A new configuration needs a fresh idempotency key; a failed request keeps its key for retry.
    idempotencyKey.value = ''
    createError.value = ''
  },
  { deep: true }
)

function newIdempotencyKey() {
  if (globalThis.crypto?.randomUUID) return globalThis.crypto.randomUUID()
  return `batch-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`
}

function resetWizard(options = {}) {
  const keepEnvironmentId = options.keepEnvironment ? environmentId.value : null
  step.value = 1
  environmentId.value = keepEnvironmentId
    || props.defaultEnvironmentId
    || props.environments.find((env) => !env.production)?.id
    || props.environments[0]?.id
    || null
  method.value = 'ANY'
  rangeType.value = 'prefix'
  prefixInput.value = options.prefillPrefix ?? props.prefillPrefix ?? ''
  interfaceSource.value = 'openapi'
  openApiFile.value = null
  openApiFileName.value = ''
  openApiRows.value = []
  openApiLoading.value = false
  openApiError.value = ''
  recordedLogs.value = []
  recordedLoaded.value = false
  recordedLoading.value = false
  recordedError.value = ''
  recordedLoadedEnvironmentId.value = null
  searchKeyword.value = ''
  selectedOpenApiKeys.value = []
  selectedRecordedKeys.value = []
  strategy.value = 'uniform'
  conditionRows.value = []
  uniformStatusCode.value = DEFAULT_STATUS_CODE
  uniformBody.value = DEFAULT_UNIFORM_BODY
  responsePreset.value = 'normal'
  slowSeconds.value = 3
  timeoutHoldMs.value = DEFAULT_FAULT_HOLD_MS
  expiryMode.value = 'permanent'
  customExpiresAt.value = null
  ruleName.value = ''
  enabledAfterCreate.value = true
  preview.value = null
  previewLoading.value = false
  previewError.value = ''
  previewChanged.value = false
  createError.value = ''
  submitting.value = false
  idempotencyKey.value = ''
  conflictVisible.value = false
  conflictList.value = []
  result.value = null
  resultEnabled.value = true
  resultConditions.value = []
  resultTest.value = null
  testing.value = false
  resultEnvironment.value = null
  lastPreviewFingerprint = ''
  if (fileInput.value) fileInput.value.value = ''
}

function scrollWizardTop() {
  nextTick(() => {
    if (wizardBodyRef.value) wizardBodyRef.value.scrollTop = 0
  })
}

function closeNow() {
  visible.value = false
}

async function requestClose() {
  if (submitting.value) return
  if (step.value === 4 || !isDirty.value) {
    closeNow()
    return
  }
  try {
    await ElMessageBox.confirm(
      '退出后当前配置不会保存；已生成的规则不受影响。',
      '退出批量 Mock？',
      {
        type: 'warning',
        confirmButtonText: '退出',
        cancelButtonText: '继续编辑',
        distinguishCancelAndClose: true
      }
    )
    closeNow()
  } catch (error) {
    // keep editing
  }
}

function handleBeforeClose(done) {
  if (submitting.value) return
  if (step.value === 4 || !isDirty.value) {
    done()
    return
  }
  ElMessageBox.confirm(
    '退出后当前配置不会保存；已生成的规则不受影响。',
    '退出批量 Mock？',
    {
      type: 'warning',
      confirmButtonText: '退出',
      cancelButtonText: '继续编辑',
      distinguishCancelAndClose: true
    }
  ).then(() => done()).catch(() => {})
}

function pickOpenApiFile() {
  if (isProductionEnv.value) return
  fileInput.value?.click()
}

async function onOpenApiFileChange(event) {
  const picked = event.target.files?.[0] || null
  event.target.value = ''
  if (!picked) return
  openApiFile.value = picked
  openApiFileName.value = picked.name
  openApiRows.value = []
  selectedOpenApiKeys.value = []
  openApiError.value = ''
  await loadOpenApiPreview()
}

async function loadOpenApiPreview() {
  if (!openApiFile.value || !props.projectId || !environmentId.value) return
  openApiLoading.value = true
  openApiError.value = ''
  try {
    const { data } = await previewOpenApiImport(props.projectId, openApiFile.value, {
      environmentId: environmentId.value,
      onlyWithExample: false,
      includeMatchConditions: false,
      stripBasePath: false
    })
    openApiRows.value = data?.rows || []
  } catch (error) {
    openApiRows.value = []
    openApiError.value = error?.response?.data?.message || error?.message || 'OpenAPI 文档解析失败'
  } finally {
    openApiLoading.value = false
  }
}

function clearOpenApiFile() {
  openApiFile.value = null
  openApiFileName.value = ''
  openApiRows.value = []
  openApiLoading.value = false
  openApiError.value = ''
  if (fileInput.value) fileInput.value.value = ''
}

async function loadRecordedLogs(force = false) {
  if (!props.projectId || !selectedEnvironment.value?.code) return
  if (!force
    && recordedLoaded.value
    && recordedLoadedEnvironmentId.value === environmentId.value) return
  recordedLoading.value = true
  recordedError.value = ''
  try {
    const { data } = await listLogs(props.projectId, {
      type: 'HTTP',
      environment: selectedEnvironment.value.code,
      page: 0,
      size: 200
    })
    recordedLogs.value = data?.content || []
    recordedLoaded.value = true
    recordedLoadedEnvironmentId.value = environmentId.value
  } catch (error) {
    recordedLogs.value = []
    recordedError.value = error?.response?.data?.message || error?.message || '最近调用加载失败'
  } finally {
    recordedLoading.value = false
  }
}

function isInterfaceSelected(item) {
  const keys = item.source === 'openapi' ? selectedOpenApiKeys.value : selectedRecordedKeys.value
  return keys.includes(item.key)
}

function toggleInterface(item) {
  if (!item || item.disabled || isProductionEnv.value) return
  const target = item.source === 'openapi' ? selectedOpenApiKeys : selectedRecordedKeys
  if (target.value.includes(item.key)) {
    target.value = target.value.filter((key) => key !== item.key)
  } else {
    target.value = [...target.value, item.key]
  }
}

function toggleAllFiltered() {
  if (isProductionEnv.value) return
  const selectable = filteredItems.value.filter((item) => !item.disabled)
  if (!selectable.length) return
  const target = interfaceSource.value === 'openapi' ? selectedOpenApiKeys : selectedRecordedKeys
  const allSelected = selectable.every((item) => target.value.includes(item.key))
  if (allSelected) {
    const remove = new Set(selectable.map((item) => item.key))
    target.value = target.value.filter((key) => !remove.has(key))
  } else {
    const merged = new Set([...target.value, ...selectable.map((item) => item.key)])
    target.value = Array.from(merged)
  }
}

function switchInterfaceSource(source) {
  if (isProductionEnv.value) return
  interfaceSource.value = source
}

function usePrefixInstead() {
  if (isProductionEnv.value) return
  rangeType.value = 'prefix'
}

function addCondition(source) {
  if (isProductionEnv.value) return
  if (!CONDITION_SOURCES.includes(source)) return
  conditionRows.value.push(makeConditionRow({ source }))
}

function removeCondition(index) {
  conditionRows.value.splice(index, 1)
}

function conditionFieldPlaceholder(row) {
  if (row.source === 'HEADER') return '例如 X-Mock-Case'
  if (row.source === 'QUERY') return '例如 tenantId'
  return 'JSONPath，例如 $.orderNo'
}

function onConditionSourceChange(row) {
  row.field = ''
  row.value = ''
  row.operator = 'equals'
}

function formatUniformJson() {
  const formatted = formatJsonBody(uniformBody.value)
  if (formatted.ok) {
    uniformBody.value = formatted.text
  } else {
    ElMessage.warning(formatted.error)
  }
}

function insertUniformExample() {
  uniformBody.value = JSON.stringify(JSON.parse(DEFAULT_UNIFORM_BODY), null, 2)
}

function useUniformStrategy() {
  strategy.value = 'uniform'
}

function openOverlapRules() {
  const ids = overlapRules.value.map((rule) => rule.id)
  emit('open-rules', ids)
  closeNow()
}

function goNextFromStep1() {
  if (step1Message.value) {
    ElMessage.warning(step1Message.value)
    return
  }
  step.value = 2
  scrollWizardTop()
}

function goBack() {
  if (submitting.value || step.value <= 1) return
  step.value -= 1
  scrollWizardTop()
}

async function goStep3() {
  if (step2Message.value) {
    ElMessage.warning(step2Message.value)
    return
  }
  step.value = 3
  scrollWizardTop()
  if (!idempotencyKey.value) idempotencyKey.value = newIdempotencyKey()
  await runPreview()
}

function previewFingerprint(data) {
  return JSON.stringify({
    count: data?.count ?? 0,
    conflicts: (data?.conflicts || []).map((item) => [
      item.candidateIndex, item.candidatePath, item.reason, item.ruleId
    ]),
    rules: (data?.rules || []).map((rule) => [
      rule.method, rule.path, rule.name, rule.enabled, rule.statusCode
    ])
  })
}

async function runPreview() {
  if (!props.projectId) {
    previewError.value = '缺少项目信息，无法预检'
    return false
  }
  if (step1Message.value || step2Message.value) {
    previewError.value = step2Message.value || step1Message.value
    return false
  }
  previewLoading.value = true
  previewError.value = ''
  try {
    const { data } = await previewBatchHttpRules(props.projectId, previewPayload.value)
    const fingerprint = previewFingerprint(data)
    previewChanged.value = Boolean(lastPreviewFingerprint && lastPreviewFingerprint !== fingerprint)
    lastPreviewFingerprint = fingerprint
    preview.value = data || {}
    return true
  } catch (error) {
    previewError.value = error?.response?.data?.message || error?.message || '预检失败，请稍后重试'
    preview.value = null
    return false
  } finally {
    previewLoading.value = false
  }
}

async function handlePrimaryAction() {
  if (submitting.value) return
  if (!idempotencyKey.value) idempotencyKey.value = newIdempotencyKey()
  const ok = await runPreview()
  if (!ok) return
  const conflictsFound = extractConflicts(preview.value)
  if (conflictsFound.length) {
    conflictList.value = conflictsFound
    conflictVisible.value = true
    return
  }
  await doCreate(false)
}

async function confirmCreateDuplicate() {
  conflictVisible.value = false
  await doCreate(true)
}

function cancelConflict() {
  conflictVisible.value = false
}

function openExistingFromConflict() {
  const target = conflictList.value.find((item) => item.ruleId)
  conflictVisible.value = false
  if (target?.ruleId) {
    emit('open-rule', target.ruleId)
  } else {
    emit('open-rules', [])
  }
  closeNow()
}

async function doCreate(force) {
  if (submitting.value) return
  const rules = preview.value?.rules || []
  if (!rules.length) {
    createError.value = '预检未返回可创建的规则，请重新预检'
    return
  }
  const key = idempotencyKey.value || newIdempotencyKey()
  idempotencyKey.value = key
  submitting.value = true
  createError.value = ''
  try {
    const { data } = await createBatchHttpRules(props.projectId, {
      rules,
      idempotencyKey: key
    }, { force, idempotencyKey: key })
    result.value = data || {}
    resultEnabled.value = enabledAfterCreate.value
    resultConditions.value = conditionRows.value.length ? conditionRowsPayload(conditionRows.value) : []
    resultEnvironment.value = selectedEnvironment.value
    resultTest.value = null
    lastPreviewFingerprint = ''
    step.value = 4
    scrollWizardTop()
    emit('created', {
      result: data,
      environment: selectedEnvironment.value,
      rules: data?.created || [],
      enabled: resultEnabled.value
    })
  } catch (error) {
    const status = error?.response?.status
    const serverConflicts = error?.response?.data?.conflicts
    if (status === 409 && Array.isArray(serverConflicts) && serverConflicts.length) {
      conflictList.value = serverConflicts
      conflictVisible.value = true
      return
    }
    createError.value = error?.response?.data?.message || error?.message || '网络异常或服务端超时'
  } finally {
    submitting.value = false
  }
}

function resetForAnother() {
  const keepEnvironmentId = environmentId.value
  resetWizard({ keepEnvironment: true, prefillPrefix: '' })
  if (keepEnvironmentId) environmentId.value = keepEnvironmentId
}

function goRuleList(ids) {
  emit('open-rules', ids || [])
  closeNow()
}

function openRuleFromResult() {
  if (primaryCreateRule.value?.id) {
    emit('open-rule', primaryCreateRule.value.id)
    closeNow()
  }
}

function buildSampleBody(conditions) {
  const root = {}
  for (const item of conditions) {
    if (String(item.source || '').toUpperCase() !== 'BODY' || !item.field) continue
    const path = String(item.field).replace(/^\$\.?/, '').split('.').filter(Boolean)
    if (!path.length) continue
    let cursor = root
    path.forEach((segment, index) => {
      if (index === path.length - 1) {
        cursor[segment] = item.value
      } else {
        if (!cursor[segment] || typeof cursor[segment] !== 'object') cursor[segment] = {}
        cursor = cursor[segment]
      }
    })
  }
  return Object.keys(root).length ? JSON.stringify(root) : ''
}

/**
 * 「断连 / 超时」预设下调用失败正是预期结果，别让它看起来像平台坏了；其余情况仍照实报错。
 */
function faultExpectedNote(error) {
  const message = error?.message || '网络异常'
  if (responsePreset.value === 'reset') {
    return `连接被平台中断（${message}）——这正是「断连」预设要让调用方遇到的现象：响应头已发出、响应体未返回。`
  }
  if (responsePreset.value === 'timeout') {
    return `等待超时或连接中断（${message}）——这是「超时」预设的预期现象：平台挂起 ${timeoutHoldMs.value} ms 后中断。`
  }
  return `调用失败：${message}。可在本地执行上方 curl 排查。`
}

async function runResultTest() {
  const rule = primaryCreateRule.value
  if (!rule || !resultEnabled.value || testing.value) return
  const headers = { 'X-Mock-Env': resultEnvironment.value?.code || envCode.value }
  const query = []
  for (const item of resultConditions.value) {
    const source = String(item.source || '').toUpperCase()
    if (source === 'HEADER' && item.field) {
      headers[item.field] = item.value == null ? '' : String(item.value)
    } else if (source === 'QUERY' && item.field) {
      query.push(`${encodeURIComponent(item.field)}=${encodeURIComponent(item.value == null ? '' : String(item.value))}`)
    }
  }
  const body = buildSampleBody(resultConditions.value)
  if (body && !Object.keys(headers).some((key) => key.toLowerCase() === 'content-type')) {
    headers['Content-Type'] = 'application/json'
  }
  const requestPath = concreteMockPath(rule.path || '/')
  const requestUrl = `/mock/${props.projectCode}${requestPath}${query.length ? `?${query.join('&')}` : ''}`
  const requestMethod = String(rule.method || 'GET').toUpperCase() === 'ANY'
    ? 'GET'
    : String(rule.method || 'GET').toUpperCase()
  testing.value = true
  resultTest.value = null
  const startedAt = performance.now()
  try {
    const response = await axios.request({
      url: requestUrl,
      method: requestMethod,
      headers,
      data: body || undefined,
      validateStatus: () => true,
      transformResponse: [(data) => data]
    })
    resultTest.value = {
      status: response.status,
      durationMs: Math.round(performance.now() - startedAt),
      body: response.data,
      ruleId: response.headers['x-mock-rule-id'] || '',
      delayMs: response.headers['x-mock-delay-ms'] || '',
      matchMode: response.headers['x-mock-match-mode'] || '',
      mockResult: response.headers['x-mock-result'] || '',
      fault: response.headers['x-mock-fault'] || '',
      error: ''
    }
  } catch (error) {
    resultTest.value = {
      status: 0,
      durationMs: Math.round(performance.now() - startedAt),
      body: '',
      ruleId: '',
      fault: responsePreset.value === 'timeout' || responsePreset.value === 'reset' ? responsePreset.value : '',
      error: faultExpectedNote(error)
    }
  } finally {
    testing.value = false
  }
}

function resultStatusTone(status) {
  if (status >= 200 && status < 300) return 'ok'
  if (status >= 400) return 'danger'
  return 'neutral'
}

function readableBody(body) {
  if (body == null || body === '') return '（空响应体）'
  const text = typeof body === 'string' ? body : JSON.stringify(body)
  try {
    return JSON.stringify(JSON.parse(text), null, 2)
  } catch (error) {
    return text
  }
}

async function copyText(text, label) {
  if (!text) return
  try {
    await navigator.clipboard.writeText(text)
  } catch (error) {
    const area = document.createElement('textarea')
    area.value = text
    area.style.position = 'fixed'
    area.style.opacity = '0'
    document.body.appendChild(area)
    area.select()
    try {
      document.execCommand('copy')
    } catch (fallbackError) {
      // ignore
    }
    document.body.removeChild(area)
  }
  ElMessage.success(`${label}已复制`)
}

function advanceStep() {
  if (step.value === 1) goNextFromStep1()
  else if (step.value === 2) goStep3()
}

function conditionForDisplay(rule) {
  const raw = rule?.matchConditions
  if (!raw) return '无统一条件'
  if (Array.isArray(raw)) return raw.length ? conditionsSummary(raw) : '无统一条件'
  if (typeof raw === 'string') {
    try {
      const parsed = JSON.parse(raw)
      return Array.isArray(parsed) && parsed.length ? conditionsSummary(parsed) : '无统一条件'
    } catch (error) {
      return '无统一条件'
    }
  }
  return '无统一条件'
}

// ---------------------------------------------------------------- 模板复用（已有规则一键套用）

async function loadReuseRules() {
  if (!props.projectId || reuseRulesLoaded.value) return
  try {
    const { data } = await listHttpRules(props.projectId)
    reuseRules.value = Array.isArray(data) ? data : []
    reuseRulesLoaded.value = true
  } catch (error) {
    reuseRules.value = []
  }
}

watch(
  () => [props.modelValue, step.value],
  ([open, currentStep]) => {
    if (open && currentStep === 2) {
      conditionReuseRuleId.value = null
      responseReuseRuleId.value = null
      loadReuseRules()
    }
  }
)

const reusableRuleOptions = computed(() => {
  const envId = environmentId.value
  return reuseRules.value
    .filter((rule) => (envId == null ? true : rule.environmentId === envId))
    .map((rule) => ({ id: rule.id, label: `#${rule.id} ${rule.method} ${rule.path} · ${rule.name}` }))
})

function applyConditionReuse(ruleId) {
  if (!ruleId) return
  const rule = reuseRules.value.find((item) => item.id === ruleId)
  if (!rule) return
  const rows = conditionRowsFromRule(rule)
  conditionRows.value = rows
  ElMessage.success(rows.length
    ? `已套用「${rule.name}」的 ${rows.length} 个条件`
    : `已套用：「${rule.name}」没有附加条件，当前条件已清空`)
}

function applyResponseReuse(ruleId) {
  if (!ruleId) return
  const rule = reuseRules.value.find((item) => item.id === ruleId)
  if (!rule) return
  const patch = responsePatchFromRule(rule, { defaultHoldMs: DEFAULT_FAULT_HOLD_MS })
  if (patch.statusCode != null) uniformStatusCode.value = patch.statusCode
  const formatted = patch.body ? formatJsonBody(patch.body) : { ok: false }
  uniformBody.value = formatted.ok ? formatted.text : (patch.body || DEFAULT_UNIFORM_BODY)
  responsePreset.value = patch.preset
  if (patch.preset === 'slow' && patch.seconds != null) slowSeconds.value = patch.seconds
  if (patch.preset === 'timeout' && patch.holdMs != null) timeoutHoldMs.value = patch.holdMs
  ElMessage.success(patch.hasSequence
    ? `已套用「${rule.name}」的响应（响应序列不进批量向导，保持逐次返回）`
    : `已套用「${rule.name}」的响应`)
}
</script>

<template>
  <el-dialog
    v-model="visible"
    :title="step === 4
      ? (resultEnabled ? '批量 Mock · 已完成' : '批量 Mock · 草稿已保存')
      : '批量 Mock'"
    width="980px"
    top="4vh"
    class="batch-wizard-dialog"
    data-testid="batch-wizard-dialog"
    append-to-body
    :close-on-click-modal="false"
    :close-on-press-escape="!submitting && !conflictVisible"
    :before-close="handleBeforeClose"
    :show-close="!submitting"
  >
    <div ref="wizardBodyRef" class="wizard-body" data-testid="batch-wizard">
      <el-steps
        :active="step === 4 ? 3 : step - 1"
        finish-status="success"
        align-center
        class="wizard-steps"
      >
        <el-step title="1 选范围" />
        <el-step title="2 设条件与返回" />
        <el-step title="3 确认并生成" />
      </el-steps>

      <!-- S1 选范围 -->
      <template v-if="step === 1">
        <el-alert
          v-if="isProductionEnv"
          class="prod-alert"
          type="error"
          show-icon
          :closable="false"
          title="生产环境禁止 Mock：不会生成或启用任何规则"
          description="前端鉴权只是第一层，服务端也会拒绝写入 prod 规则。请切换到非生产环境后再批量 Mock。"
        />
        <div class="wizard-split">
          <div class="wizard-main">
            <section class="section-card">
              <div class="section-title">目标环境与方法</div>
              <div class="two-col">
                <div class="field-block">
                  <label class="field-label">环境 <span class="req">*</span></label>
                  <el-select
                    v-model="environmentId"
                    placeholder="选择目标环境"
                    class="full-width"
                    :disabled="!environments.length"
                  >
                    <el-option
                      v-for="env in environments"
                      :key="env.id"
                      :label="`${env.name} (${env.code})${env.production ? ' · 生产' : ''}`"
                      :value="env.id"
                      :disabled="env.production === true"
                    />
                  </el-select>
                </div>
                <div class="field-block">
                  <label class="field-label">方法</label>
                  <el-select v-model="method" class="full-width" :disabled="isProductionEnv || rangeType === 'interfaces'">
                    <el-option
                      v-for="m in METHOD_OPTIONS"
                      :key="m"
                      :label="m === 'ANY' ? 'ANY（所有方法）' : m"
                      :value="m"
                    />
                  </el-select>
                </div>
              </div>
              <p class="hint-text">
                请求须显式带 <code class="mono">X-Mock-Env: {{ envCode || '<env>' }}</code>，未命中（含条件不满足）返回 404 <code class="mono">NO_RULE</code>，不透传真实后端。
              </p>
            </section>

            <section class="section-card">
              <div class="section-title">生成方式</div>
              <div class="range-tabs" role="tablist">
                <button
                  type="button"
                  role="tab"
                  class="range-tab"
                  data-testid="batch-range-prefix"
                  :class="{ active: rangeType === 'prefix' }"
                  :aria-selected="rangeType === 'prefix'"
                  :disabled="isProductionEnv"
                  @click="rangeType = 'prefix'"
                >
                  按路径前缀
                </button>
                <button
                  type="button"
                  role="tab"
                  class="range-tab"
                  data-testid="batch-range-interfaces"
                  :class="{ active: rangeType === 'interfaces' }"
                  :aria-selected="rangeType === 'interfaces'"
                  :disabled="isProductionEnv"
                  @click="rangeType = 'interfaces'"
                >
                  选接口清单
                </button>
                <el-tooltip content="后续增强，当前不可选" placement="top">
                  <span class="range-tab disabled" aria-disabled="true" tabindex="0">按域名（需后端支持）</span>
                </el-tooltip>
              </div>

              <!-- 按路径前缀 -->
              <template v-if="rangeType === 'prefix'">
                <div class="field-block">
                  <label class="field-label">路径前缀 <span class="req">*</span></label>
                  <el-input
                    v-model="prefixInput"
                    class="mono prefix-input"
                    data-testid="batch-prefix-input"
                    placeholder="例如 /api/pay/"
                    :disabled="isProductionEnv"
                    clearable
                    @keyup.enter="goNextFromStep1"
                  />
                  <p v-if="prefixResult.ok && prefixResult.changed" class="hint-text is-info">
                    已规范化：<code class="mono">{{ prefixResult.wildcard }}</code>
                    （将生成 1 条通配规则覆盖该前缀下所有接口）
                  </p>
                  <p v-else-if="prefixResult.ok" class="hint-text">
                    将生成通配规则 <code class="mono">{{ prefixResult.wildcard }}</code>
                  </p>

                  <div v-if="!prefixResult.ok && prefixResult.isRootCatchAll" class="inline-error root-error" data-testid="batch-root-error">
                    <div class="error-title">
                      <PtIcon name="alert" :size="14" />
                      <span>{{ prefixResult.error }}</span>
                    </div>
                    <div class="root-actions">
                      <el-button
                        v-for="(suggestion, index) in prefixResult.suggestions"
                        :key="suggestion"
                        size="small"
                        :disabled="isProductionEnv"
                        @click="prefixInput = index === 0 ? '/api/**' : '/api/pay/**'"
                      >
                        {{ suggestion }}
                      </el-button>
                    </div>
                    <p class="hint-text">{{ prefixResult.hint }}</p>
                  </div>
                  <p v-else-if="!prefixResult.ok && prefixResult.error" class="inline-error">
                    {{ prefixResult.error }}
                  </p>

                  <el-alert
                    v-if="prefixResult.ok && prefixResult.warning"
                    class="wide-warning"
                    data-testid="batch-wide-warning"
                    type="warning"
                    show-icon
                    :closable="false"
                    :title="prefixResult.warning"
                  />
                </div>

                <div v-if="overlapRules.length" class="info-strip" data-testid="batch-overlap-strip">
                  <PtIcon name="alert" :size="14" />
                  <span>
                    已有 {{ overlapRules.length }} 条规则与当前范围重叠：{{ overlapSummary }}。
                    生成后沿用现有优先级与命中顺序，不会覆盖已有规则。
                  </span>
                  <el-button link type="primary" size="small" @click="openOverlapRules">查看这些规则</el-button>
                </div>
              </template>

              <!-- 选接口清单 -->
              <template v-else>
                <div class="interface-toolbar">
                  <el-radio-group
                    :model-value="interfaceSource"
                    data-testid="batch-interface-source"
                    size="small"
                    :disabled="isProductionEnv"
                    @change="switchInterfaceSource"
                  >
                    <el-radio-button value="openapi">OpenAPI 文档</el-radio-button>
                    <el-radio-button value="recorded">最近调用（24h）</el-radio-button>
                  </el-radio-group>
                  <div class="interface-toolbar-right">
                    <el-button
                      v-if="interfaceSource === 'openapi' && openApiFile"
                      size="small"
                      :disabled="isProductionEnv"
                      @click="pickOpenApiFile"
                    >
                      更换文件
                    </el-button>
                    <el-button
                      size="small"
                      :disabled="isProductionEnv || currentLoading"
                      @click="interfaceSource === 'openapi' ? loadOpenApiPreview() : loadRecordedLogs(true)"
                    >
                      刷新
                    </el-button>
                  </div>
                </div>

                <input
                  ref="fileInput"
                  type="file"
                  class="hidden-file-input"
                  data-testid="batch-openapi-file"
                  accept=".json,.yaml,.yml"
                  @change="onOpenApiFileChange"
                >

                <template v-if="interfaceSource === 'openapi'">
                  <div v-if="!openApiFile" class="empty-box">
                    <p>从 OpenAPI / Swagger 文档勾选一批接口，每个接口生成一条精确规则。</p>
                    <el-button type="primary" plain size="small" :disabled="isProductionEnv" @click="pickOpenApiFile">
                      选择 OpenAPI 文件
                    </el-button>
                  </div>
                  <div v-else class="file-chip-row">
                    <span class="file-chip">
                      <PtIcon name="file" :size="14" />
                      <span class="mono">{{ openApiFileName }}</span>
                    </span>
                    <el-button link size="small" :disabled="isProductionEnv" @click="clearOpenApiFile">移除文件</el-button>
                  </div>
                </template>

                <template v-else>
                  <p class="hint-text">
                    最近 24 小时内调用过的 HTTP 接口（按 方法 + 路径去重）。日志只保留响应摘要（responseSummary），录制规则会直接使用 JSON 摘要，非 JSON 摘要会包装为 <code class="mono">recordedSummary</code>。
                  </p>
                </template>

                <div v-if="openApiError || recordedError" class="inline-error">
                  {{ openApiError || recordedError }}
                  <el-button
                    link
                    type="primary"
                    size="small"
                    @click="interfaceSource === 'openapi' ? loadOpenApiPreview() : loadRecordedLogs(true)"
                  >
                    重试
                  </el-button>
                </div>

                <template v-if="currentItems.length || currentLoading || searchKeyword">
                  <div class="interface-search-row">
                    <el-input
                      v-model="searchKeyword"
                      data-testid="batch-interface-search"
                      placeholder="搜索接口路径 / 名称 / 标签"
                      clearable
                      size="small"
                    />
                    <el-checkbox
                      :model-value="allFilteredSelected"
                      data-testid="batch-select-all"
                      :indeterminate="someFilteredSelected && !allFilteredSelected"
                      :disabled="!filteredItems.length || isProductionEnv"
                      @change="toggleAllFiltered"
                    >
                      全选当前结果
                    </el-checkbox>
                  </div>

                  <div v-loading="currentLoading" class="interface-groups">
                    <div v-if="currentLoading && !filteredItems.length" class="loading-note">正在加载接口清单…</div>
                    <template v-else-if="groupedItems.length">
                      <div v-for="group in groupedItems" :key="group.tag" class="interface-group">
                        <div class="group-head">
                          <span class="group-tag">{{ group.tag }}</span>
                          <span class="group-count">已选 {{ group.selectedCount }} / {{ group.items.length }}</span>
                        </div>
                        <label
                          v-for="item in group.items"
                          :key="item.key"
                          class="interface-row"
                          data-testid="batch-interface-row"
                          :class="{ disabled: item.disabled, selected: isInterfaceSelected(item) }"
                          :title="item.disabled ? (item.statusReason || '文档不支持该接口') : `${item.method} ${item.path}`"
                        >
                          <el-checkbox
                            :model-value="isInterfaceSelected(item)"
                            :disabled="item.disabled || isProductionEnv"
                            @change="toggleInterface(item)"
                          />
                          <span class="method-chip" :class="`method-${(item.method || 'GET').toLowerCase()}`">{{ item.method }}</span>
                          <span class="path-text mono">{{ item.path }}</span>
                          <span class="name-text">{{ item.name }}</span>
                          <span v-if="item.disabled" class="mini-flag danger">不支持</span>
                          <span v-else-if="item.recorded" class="mini-flag info">最近调用</span>
                        </label>
                      </div>
                    </template>
                    <div v-else class="empty-box">
                      <p v-if="searchKeyword">没有匹配「{{ searchKeyword }}」的接口。</p>
                      <p v-else-if="interfaceSource === 'recorded'">最近 24 小时没有调用记录，无法按录制生成。</p>
                      <p v-else>文档中没有可勾选的接口。</p>
                      <div class="empty-actions">
                        <el-button size="small" :disabled="isProductionEnv" @click="switchInterfaceSource(interfaceSource === 'openapi' ? 'recorded' : 'openapi')">
                          切换到{{ interfaceSource === 'openapi' ? '最近调用' : 'OpenAPI 文档' }}
                        </el-button>
                        <el-button size="small" :disabled="isProductionEnv" @click="usePrefixInstead">改用按路径前缀</el-button>
                      </div>
                    </div>
                  </div>
                </template>
                <div v-else-if="!currentLoading && !openApiError && !recordedError" class="empty-box">
                  <p v-if="interfaceSource === 'openapi'">
                    {{ openApiFile ? '文档中没有解析到可用接口。' : '还没有选择 OpenAPI 文档。' }}
                  </p>
                  <p v-else>最近 24 小时没有调用记录。</p>
                  <div class="empty-actions">
                    <el-button
                      v-if="interfaceSource === 'openapi' && openApiFile"
                      size="small"
                      :disabled="isProductionEnv"
                      @click="pickOpenApiFile"
                    >
                      更换文件
                    </el-button>
                    <el-button
                      size="small"
                      :disabled="isProductionEnv"
                      @click="interfaceSource === 'openapi' ? switchInterfaceSource('recorded') : switchInterfaceSource('openapi')"
                    >
                      切换到{{ interfaceSource === 'openapi' ? '最近调用' : 'OpenAPI 文档' }}
                    </el-button>
                    <el-button size="small" :disabled="isProductionEnv" @click="usePrefixInstead">改用按路径前缀</el-button>
                  </div>
                </div>

                <div class="selection-footer" data-testid="batch-selection-footer">
                  <span v-if="selectedInterfaces.length">
                    已选 {{ selectedInterfaces.length }} 个接口 · 将生成 {{ selectedInterfaces.length }} 条精确规则
                  </span>
                  <span v-else class="is-warning">已选 0 个接口 · 至少勾选 1 个接口</span>
                </div>

                <div v-if="overlapRules.length" class="info-strip" data-testid="batch-overlap-strip">
                  <PtIcon name="alert" :size="14" />
                  <span>
                    已有 {{ overlapRules.length }} 条规则与已选接口重叠：{{ overlapSummary }}。
                    生成后按现有优先级命中，不会自动覆盖。
                  </span>
                  <el-button link type="primary" size="small" @click="openOverlapRules">查看这些规则</el-button>
                </div>
              </template>
            </section>
          </div>

          <aside class="wizard-side">
            <div class="preview-panel">
              <div class="preview-head">
                <span class="preview-title">将生成什么</span>
                <PtBadge :tone="rangeType === 'interfaces' ? 'info' : 'purple'">{{ previewBadgeText }}</PtBadge>
              </div>
              <div v-if="rangeType === 'prefix'">
                <template v-if="prefixResult.ok">
                  <div class="preview-path mono">{{ prefixResult.wildcard }}</div>
                  <div class="preview-meta">
                    <span>方法：{{ method }}</span>
                    <span>条件：{{ conditionsSummary(conditionRows) }}</span>
                    <span>未命中返回 404 <code class="mono">NO_RULE</code></span>
                  </div>
                </template>
                <p v-else class="preview-empty">填写合法路径前缀后，这里显示将生成的规则。</p>
              </div>
              <div v-else>
                <div v-if="selectedInterfaces.length" class="preview-list">
                  <div v-for="item in selectedInterfaces.slice(0, 8)" :key="item.key" class="preview-row">
                    <span class="method-chip" :class="`method-${(item.method || 'GET').toLowerCase()}`">{{ item.method }}</span>
                    <span class="mono preview-row-path">{{ item.path }}</span>
                  </div>
                  <p v-if="selectedInterfaces.length > 8" class="preview-more">
                    还有 {{ selectedInterfaces.length - 8 }} 条…
                  </p>
                </div>
                <p v-else class="preview-empty">勾选至少 1 个接口后，这里显示将生成的精确规则。</p>
              </div>
              <div class="preview-notes">
                <p>未命中（含条件不满足）返回 404 <code class="mono">NO_RULE</code>，不透传真实后端。</p>
                <p>
                  请求仍须显式带
                  <code class="mono">X-Mock-Env: {{ envCode || '<env>' }}</code>
                  <template v-if="conditionRows.length">与条件头</template>。
                </p>
              </div>
            </div>
          </aside>
        </div>
      </template>

      <!-- S2 设条件与返回 -->
      <template v-else-if="step === 2">
        <el-alert
          v-if="isProductionEnv"
          class="prod-alert"
          type="error"
          show-icon
          :closable="false"
          title="生产环境禁止 Mock：不会生成或启用任何规则"
          description="前端鉴权只是第一层，服务端也会拒绝写入 prod 规则。"
        />
        <div class="wizard-split">
          <div class="wizard-main">
            <section class="section-card">
              <div class="section-head">
                <div>
                  <div class="section-title">统一条件（可选）</div>
                  <p class="hint-text section-sub">多个条件之间是 AND 关系；条件不满足时返回 404 NO_RULE。</p>
                </div>
                <el-select
                  v-model="conditionReuseRuleId"
                  size="small"
                  clearable
                  filterable
                  placeholder="从已有规则复用条件"
                  class="reuse-select"
                  data-testid="batch-reuse-conditions"
                  :disabled="isProductionEnv"
                  @change="applyConditionReuse"
                >
                  <el-option
                    v-for="opt in reusableRuleOptions"
                    :key="opt.id"
                    :label="opt.label"
                    :value="opt.id"
                  />
                </el-select>
                <el-dropdown trigger="click" :disabled="isProductionEnv" @command="addCondition">
                  <el-button size="small" data-testid="batch-add-condition" :disabled="isProductionEnv">
                    添加条件
                  </el-button>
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

              <div v-if="!conditionRows.length" class="empty-box compact">
                <p>未设置统一条件 · 这批接口对所有符合路径与方法的请求生效。</p>
              </div>
              <div v-else class="condition-list">
                <div
                  v-for="(row, index) in conditionRows"
                  :key="index"
                  class="condition-row"
                  data-testid="batch-condition-row"
                  :class="{ 'has-error': conditionErrorsByIndex[index] }"
                >
                  <div class="condition-fields">
                    <el-select
                      v-model="row.source"
                      size="small"
                      class="cond-source"
                      :disabled="isProductionEnv"
                      @change="onConditionSourceChange(row)"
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
                      :disabled="isProductionEnv"
                    />
                    <el-select
                      v-model="row.operator"
                      size="small"
                      class="cond-operator"
                      :disabled="isProductionEnv"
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
                      :disabled="isProductionEnv || row.operator === 'exists' || row.operator === 'notExists'"
                    />
                    <el-button
                      link
                      type="danger"
                      size="small"
                      :disabled="isProductionEnv"
                      @click="removeCondition(index)"
                    >
                      删除
                    </el-button>
                  </div>
                  <p v-if="conditionErrorsByIndex[index]" class="inline-error condition-error">
                    {{ conditionErrorsByIndex[index] }}
                  </p>
                </div>
              </div>
              <p v-if="callerExampleText" class="caller-example mono">{{ callerExampleText }}</p>
            </section>

            <section class="section-card">
              <div class="section-title">返回策略</div>
              <div class="strategy-grid" role="radiogroup" aria-label="返回策略">
                <button
                  v-for="option in RESPONSE_STRATEGIES"
                  :key="option.value"
                  type="button"
                  role="radio"
                  class="strategy-card"
                  :data-testid="`batch-strategy-${option.value}`"
                  :class="{ active: strategy === option.value }"
                  :aria-checked="strategy === option.value"
                  :disabled="isProductionEnv"
                  @click="strategy = option.value"
                >
                  <span class="strategy-radio" aria-hidden="true" />
                  <span class="strategy-text">
                    <b>{{ option.label }}</b>
                    <small>{{ option.summary }}</small>
                  </span>
                </button>
              </div>

              <!-- A 统一响应体 -->
              <div v-if="strategy === 'uniform'" class="strategy-body">
                <div class="reuse-row">
                  <span class="field-label reuse-label">从已有规则复用响应</span>
                  <el-select
                    v-model="responseReuseRuleId"
                    size="small"
                    clearable
                    filterable
                    placeholder="选择一条当前环境的规则"
                    class="reuse-select"
                    data-testid="batch-reuse-response"
                    :disabled="isProductionEnv"
                    @change="applyResponseReuse"
                  >
                    <el-option
                      v-for="opt in reusableRuleOptions"
                      :key="opt.id"
                      :label="opt.label"
                      :value="opt.id"
                    />
                  </el-select>
                  <span class="hint-text">整套套用状态码 / 响应体 / 响应方式，套完仍可继续编辑</span>
                </div>
                <div class="two-col compact-gap">
                  <div class="field-block">
                    <label class="field-label">状态码</label>
                    <el-input-number
                      v-model="uniformStatusCode"
                      data-testid="batch-status-code"
                      :min="100"
                      :max="599"
                      :step="1"
                      step-strictly
                      controls-position="right"
                      :disabled="isProductionEnv"
                    />
                  </div>
                  <div class="field-block">
                    <label class="field-label">Content-Type</label>
                    <el-input model-value="application/json" disabled class="mono" />
                    <p class="hint-text">固定返回 JSON（application/json）</p>
                  </div>
                </div>
                <div class="field-block">
                  <div class="field-label-row">
                    <label class="field-label">响应体（JSON）</label>
                    <div class="field-tools">
                      <el-button link size="small" :disabled="isProductionEnv" @click="formatUniformJson">格式化</el-button>
                      <el-button link size="small" :disabled="isProductionEnv" @click="insertUniformExample">插入示例</el-button>
                    </div>
                  </div>
                  <el-input
                    v-model="uniformBody"
                    data-testid="batch-unified-body"
                    type="textarea"
                    :rows="7"
                    resize="vertical"
                    class="mono"
                    :disabled="isProductionEnv"
                  />
                  <p v-if="responseJsonError" class="inline-error">{{ responseJsonError }}</p>
                </div>
              </div>

              <!-- B 按 OpenAPI 文档 -->
              <div v-else-if="strategy === 'openapi'" class="strategy-body">
                <template v-if="selectedOpenApiItems.length">
                  <p class="hint-text">
                    已选 {{ selectedOpenApiItems.length }} 个 OpenAPI 接口：每个接口按文档示例生成一条精确规则；
                    文档无示例的接口使用统一默认响应体（状态码 {{ uniformStatusCode }}）。
                  </p>
                </template>
                <template v-else>
                  <el-alert
                    type="warning"
                    show-icon
                    :closable="false"
                    title="按 OpenAPI 文档批量生成需先在「选接口清单」勾选来自文档的接口"
                  />
                  <div class="strategy-actions">
                    <el-button size="small" :disabled="isProductionEnv" @click="useUniformStrategy">改用统一响应体</el-button>
                  </div>
                </template>
              </div>

              <!-- C 从最近请求录制 -->
              <div v-else class="strategy-body">
                <template v-if="selectedRecordedItems.length">
                  <p class="hint-text">
                    已选 {{ selectedRecordedItems.length }} 个最近调用接口：按方法 + 路径生成精确规则，响应体取自日志响应摘要。
                    日志不保存完整原始响应体，非 JSON 摘要会包装为 <code class="mono">{"recordedSummary": "..."}</code>。
                  </p>
                </template>
                <template v-else>
                  <el-alert
                    type="warning"
                    show-icon
                    :closable="false"
                    :title="recordedLoaded && recordedItems.length === 0
                      ? '最近 24 小时没有调用记录，无法按录制生成'
                      : '从最近请求录制生成需先在「选接口清单」勾选最近调用接口'"
                  />
                  <div class="strategy-actions">
                    <el-button size="small" :disabled="isProductionEnv" @click="useUniformStrategy">改用统一响应体</el-button>
                  </div>
                </template>
              </div>
              <div class="field-block response-mode-block">
                <label class="field-label">响应方式（默认正常）</label>
                <div class="strategy-grid resp-presets" role="radiogroup" aria-label="响应方式预设">
                  <button
                    v-for="preset in RESPONSE_PRESETS"
                    :key="preset.value"
                    type="button"
                    role="radio"
                    class="strategy-card"
                    :class="{ active: responsePreset === preset.value }"
                    :aria-checked="responsePreset === preset.value"
                    :data-testid="`batch-response-${preset.value}`"
                    :disabled="isProductionEnv"
                    @click="responsePreset = preset.value"
                  >
                    <span class="strategy-radio" aria-hidden="true" />
                    <span class="strategy-text">
                      <b>{{ preset.label }}</b>
                      <small>{{ preset.hint }}</small>
                    </span>
                  </button>
                </div>
                <el-alert
                  v-if="faultNotice"
                  class="resp-batch-alert"
                  type="warning"
                  show-icon
                  :closable="false"
                  data-testid="batch-fault-batch-alert"
                  :title="faultNotice.title"
                  :description="faultNotice.description"
                />
                <div v-if="responsePreset === 'slow'" class="resp-detail">
                  <el-input-number
                    v-model="slowSeconds"
                    :min="0"
                    :max="60"
                    :step="0.5"
                    :precision="2"
                    controls-position="right"
                    :disabled="isProductionEnv"
                    data-testid="batch-slow-seconds"
                  />
                  <span class="resp-unit">秒后再返回（{{ responseModePatch.delayMs }} ms）</span>
                </div>
                <div v-else-if="responsePreset === 'timeout'" class="resp-detail">
                  <el-input-number
                    v-model="timeoutHoldMs"
                    :min="MIN_FAULT_HOLD_MS"
                    :max="MAX_FAULT_HOLD_MS"
                    :step="1000"
                    controls-position="right"
                    :disabled="isProductionEnv"
                    data-testid="batch-timeout-hold"
                  />
                  <span class="resp-unit">ms 挂起后中断连接</span>
                </div>
                <p v-if="responseModeBlocked" class="inline-error">{{ responseModeBlocked }}</p>
                <p v-else class="hint-text">
                  本批 {{ rangeCount }} 条规则都会带上「{{ responseModeText }}」。只有命中这些规则的请求会中招，
                  其他规则、其他环境和未命中的请求不受影响；超时 / 断连发生在「规则命中之后、响应返回之前」，
                  响应体不会发出，但日志仍记为命中并带 X-Mock-Fault 证据头。默认「正常」，不选就绝不会误伤。
                </p>
              </div>
            </section>

            <section class="section-card">
              <div class="section-title">生效期与名称</div>
              <div class="two-col">
                <div class="field-block">
                  <label class="field-label">生效期</label>
                  <el-radio-group v-model="expiryMode" :disabled="isProductionEnv">
                    <el-radio value="permanent">永久有效</el-radio>
                    <el-radio value="custom">指定过期时间</el-radio>
                  </el-radio-group>
                  <el-date-picker
                    v-if="expiryMode === 'custom'"
                    v-model="customExpiresAt"
                    type="datetime"
                    placeholder="选择过期时间"
                    value-format="YYYY-MM-DDTHH:mm:ss"
                    class="expiry-picker"
                    :disabled="isProductionEnv"
                  />
                  <p v-if="expiryBlockedReason" class="inline-error">{{ expiryBlockedReason }}</p>
                </div>
                <div class="field-block">
                  <label class="field-label">规则名称（可选）</label>
                  <el-input
                    v-model="ruleName"
                    data-testid="batch-rule-name"
                    maxlength="128"
                    show-word-limit
                    :placeholder="ruleNamePlaceholder"
                    :disabled="isProductionEnv"
                  />
                  <p class="hint-text">{{ ruleNameHint }}</p>
                </div>
              </div>
            </section>

            <p v-if="step2Message" class="inline-error step-blocker">{{ step2Message }}</p>
          </div>

          <aside class="wizard-side">
            <div class="preview-panel">
              <div class="preview-head">
                <span class="preview-title">规则预览</span>
                <PtBadge :tone="rangeType === 'interfaces' ? 'info' : 'purple'">{{ previewBadgeText }}</PtBadge>
              </div>
              <div v-if="rangeType === 'prefix'" class="preview-meta">
                <div class="preview-path mono">{{ prefixResult.wildcard }}</div>
                <span>方法：{{ method }}</span>
                <span>条件：{{ conditionsSummary(conditionRows) }}</span>
                <span>响应：{{ strategy === 'uniform' ? `${uniformStatusCode}` : '按所选策略逐接口生成' }}</span>
                <span>生效期：{{ expiryLabel(expiryMode, customExpiresAt) }}</span>
              </div>
              <div v-else>
                <div v-if="selectedInterfaces.length" class="preview-list">
                  <div v-for="item in selectedInterfaces.slice(0, 6)" :key="item.key" class="preview-row">
                    <span class="method-chip" :class="`method-${(item.method || 'GET').toLowerCase()}`">{{ item.method }}</span>
                    <span class="mono preview-row-path">{{ item.path }}</span>
                  </div>
                  <p v-if="selectedInterfaces.length > 6" class="preview-more">
                    还有 {{ selectedInterfaces.length - 6 }} 条…共 {{ selectedInterfaces.length }} 条精确规则
                  </p>
                  <div class="preview-meta">
                    <span>条件：{{ conditionsSummary(conditionRows) }}</span>
                    <span>响应：{{ strategy === 'uniform' ? `${uniformStatusCode}` : '按所选策略逐接口生成' }}</span>
                  </div>
                </div>
                <p v-else class="preview-empty">尚未勾选接口。</p>
              </div>
              <div class="preview-notes">
                <p>未命中（含条件不满足）返回 404 <code class="mono">NO_RULE</code>，不透传真实后端。</p>
                <p>
                  请求仍须显式带
                  <code class="mono">X-Mock-Env: {{ envCode || '<env>' }}</code>
                  <template v-if="conditionRows.length">与条件头</template>。
                </p>
              </div>
            </div>
          </aside>
        </div>
      </template>

      <!-- S3 确认并生成 -->
      <template v-else-if="step === 3">
        <el-alert
          v-if="previewChanged"
          class="s3-alert"
          data-testid="batch-preview-changed"
          type="warning"
          show-icon
          :closable="false"
          title="预检结果已变化，摘要已刷新，请核对后再生成。"
        />
        <el-alert
          v-if="previewError"
          class="s3-alert"
          data-testid="batch-preview-error"
          type="error"
          show-icon
          :closable="false"
          :title="`预检失败：${previewError}`"
        >
          <template #default>
            <el-button size="small" type="danger" plain :loading="previewLoading" @click="runPreview">重新预检</el-button>
          </template>
        </el-alert>
        <el-alert
          v-if="createError"
          class="s3-alert"
          data-testid="batch-create-error"
          type="error"
          show-icon
          :closable="false"
          title="生成失败，未创建任何规则"
          :description="`${createError}。服务端已原子回滚，不会留下半成品；当前配置已保留，可直接重试。`"
        />

        <section class="section-card">
          <div class="section-title">确认摘要</div>
          <div class="summary-grid" data-testid="batch-summary-grid">
            <div v-for="item in summaryItems" :key="item.key" class="summary-item">
              <span class="summary-label">{{ item.label }}</span>
              <div class="summary-value">
                <span>{{ item.value }}</span>
                <PtBadge
                  v-if="item.badge"
                  :tone="item.badge === '通配' ? 'purple' : (item.badge === '启用' ? 'ok' : 'neutral')"
                >
                  {{ item.badge }}
                </PtBadge>
              </div>
            </div>
          </div>
        </section>

        <section class="section-card">
          <div class="section-head">
            <div class="section-title">预览规则表</div>
            <span class="muted">共 {{ preview?.count ?? rangeCount }} 条</span>
          </div>
          <div v-if="previewLoading && !preview" class="loading-note">正在预检并生成规则预览…</div>
          <el-table v-else :data="previewRulesForDisplay" size="small" border class="preview-table" data-testid="batch-preview-table">
            <el-table-column label="方法" width="82">
              <template #default="{ row }">
                <span class="method-chip" :class="`method-${(row.method || 'GET').toLowerCase()}`">{{ row.method }}</span>
              </template>
            </el-table-column>
            <el-table-column label="路径" min-width="180">
              <template #default="{ row }">
                <span class="mono">{{ row.path }}</span>
                <span v-if="rangeType === 'prefix'" class="mini-flag purple">通配</span>
              </template>
            </el-table-column>
            <el-table-column label="匹配条件" min-width="180">
              <template #default="{ row }">
                <span class="condition-cell">{{ conditionForDisplay(row) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="名称" min-width="150" prop="name" />
            <el-table-column label="状态" width="120">
              <template #default="{ row }">
                <span v-if="row.enabled !== false && enabledAfterCreate" class="status-enabled">
                  启用 · {{ row.statusCode || uniformStatusCode }}
                </span>
                <span v-else class="status-draft">草稿 · 停用</span>
              </template>
            </el-table-column>
          </el-table>
        </section>

        <section class="section-card">
          <div class="section-title">生效后的行为</div>
          <ul class="behavior-list">
            <li>命中后返回上面配置的状态码与 JSON 响应体，并带上 <code class="mono">X-Mock-Rule-Id</code> 等平台响应头。</li>
            <li>条件不满足或未命中时返回 404 <code class="mono">NO_RULE</code>，不会透传真实后端。</li>
            <li>请求必须显式携带 <code class="mono">X-Mock-Env: {{ envCode }}</code>，否则返回 400 <code class="mono">MISSING_ENV</code>。</li>
            <li>立即启用会马上影响目标环境流量；保存为草稿不会响应任何流量，启用后可随时开启。</li>
          </ul>
          <div class="enable-toggle">
            <el-checkbox v-model="enabledAfterCreate" data-testid="batch-enable-checkbox" :disabled="isProductionEnv || submitting">
              生成后立即启用
            </el-checkbox>
            <p v-if="!enabledAfterCreate" class="hint-text is-warning">
              草稿不会响应任何流量，启用后可随时开启。
            </p>
          </div>
        </section>
      </template>

      <!-- S4 成功页 -->
      <template v-else>
        <div class="success-banner" data-testid="batch-success-banner" :class="{ draft: !resultEnabled }">
          <span class="success-icon">
            <PtIcon :name="resultEnabled ? 'check' : 'file'" :size="18" />
          </span>
          <div>
            <h3>{{ resultEnabled ? '已生成，立即生效' : '已保存为草稿' }}</h3>
            <p v-if="resultEnabled">
              已生成 {{ result?.count ?? result?.created?.length ?? 0 }} 条规则并立即启用，按下方入口即可调用。
            </p>
            <p v-else>
              已保存 {{ result?.count ?? result?.created?.length ?? 0 }} 条草稿规则，不会响应任何流量；去规则列表启用后生效。
            </p>
          </div>
        </div>

        <div v-if="resultEnabled" class="effect-strip">
          <PtIcon name="check" :size="14" />
          <span v-if="resultConditionChips.length">
            已命中条件：{{ resultConditionChips.join(' · ') }}。调用时请携带对应 Header / Query / Body 条件。
          </span>
          <span v-else>未设置统一条件：对所有符合路径与方法的请求生效。</span>
        </div>

        <div class="result-grid">
          <section class="section-card">
            <div class="section-title">入口 URL</div>
            <div class="url-row">
              <code class="url-code mono" data-testid="batch-result-url">{{ resultUrl || '—' }}</code>
              <el-button size="small" :disabled="!resultUrl" @click="copyText(resultUrl, '入口 URL')">复制</el-button>
            </div>
            <div class="chip-row">
              <span class="req-chip mono">X-Mock-Env: {{ resultEnvironment?.code || envCode }}</span>
              <span v-for="(chip, index) in resultConditionChips" :key="index" class="req-chip mono">{{ chip }}</span>
            </div>
            <p class="hint-text">
              未命中（含条件不满足）返回 404 <code class="mono">NO_RULE</code>，不透传真实后端。
            </p>

            <div class="curl-head">
              <span class="section-title">curl</span>
              <el-button link size="small" @click="copyText(resultCurl, 'curl')">复制 curl</el-button>
            </div>
            <pre class="code-block" data-testid="batch-result-curl">{{ resultCurl }}</pre>
          </section>

          <section v-if="resultEnabled" class="section-card test-section">
            <div class="section-head">
              <div>
                <div class="section-title">试试调用</div>
                <p class="hint-text section-sub">直接向本平台 Mock 入口发一次真实请求，验证命中与返回。</p>
              </div>
              <el-button
                type="primary"
                size="small"
                data-testid="batch-test-call"
                :loading="testing"
                @click="runResultTest"
              >
                试试调用
              </el-button>
            </div>

            <div v-if="!resultTest && !testing" class="empty-box compact">
              <p>点「试试调用」会带上 <code class="mono">X-Mock-Env</code> 与条件头，请求本平台 Mock 入口并展示结果。</p>
            </div>
            <div v-if="resultTest" class="test-result-card" data-testid="batch-test-result">
              <div class="test-result-head">
                <span class="test-result-title">调用结果</span>
                <PtBadge :tone="resultStatusTone(resultTest.status)">
                  {{ resultTest.status || 'ERR' }}
                </PtBadge>
                <span class="muted">{{ resultTest.durationMs }} ms</span>
              </div>
              <p v-if="resultTest.error" class="inline-error">{{ resultTest.error }}</p>
              <template v-else>
                <div class="test-meta">
                  <span>状态码 {{ resultTest.status }}</span>
                  <span>耗时 {{ resultTest.durationMs }} ms</span>
                  <span>命中规则 {{ resultTest.ruleId ? `#${resultTest.ruleId}` : '未命中' }}</span>
                  <span v-if="resultTest.mockResult">结果 {{ resultTest.mockResult }}</span>
                <span v-if="resultTest.fault">故障注入 {{ resultTest.fault }}</span>
                </div>
                <pre class="code-block">{{ readableBody(resultTest.body) }}</pre>
              </template>
            </div>
          </section>
        </div>

        <div class="success-actions">
          <template v-if="resultEnabled">
            <el-button
              type="primary"
              data-testid="batch-test-call-footer"
              :loading="testing"
              @click="runResultTest"
            >
              试试调用
            </el-button>
            <el-button data-testid="batch-view-rules" @click="goRuleList((result?.created || []).map((rule) => rule.id))">查看规则列表</el-button>
            <el-button :disabled="testing" @click="resetForAnother">再加一个前缀</el-button>
          </template>
          <template v-else>
            <el-button type="primary" data-testid="batch-view-rules-draft" @click="goRuleList((result?.created || []).map((rule) => rule.id))">
              去规则列表启用
            </el-button>
            <el-button @click="resetForAnother">再加一个前缀</el-button>
            <el-button @click="closeNow">关闭</el-button>
          </template>
        </div>
      </template>
    </div>

    <template v-if="step <= 3" #footer>
      <div class="wizard-footer">
        <span class="footer-hint">
          <template v-if="step === 1 && step1Message">{{ step1Message }}</template>
          <template v-else-if="step === 2 && step2Message">{{ step2Message }}</template>
          <template v-else-if="step === 3 && submitting">正在原子写入，请勿关闭…</template>
          <template v-else-if="step === 3 && createError">失败未写入任何规则，可用同一幂等键安全重试</template>
          <template v-else>仅生成到所选环境，不会影响其他环境</template>
        </span>
        <div class="footer-actions">
          <el-button data-testid="batch-cancel" :disabled="submitting" @click="requestClose">取消</el-button>
          <el-button v-if="step > 1" data-testid="batch-back" :disabled="submitting" @click="goBack">上一步</el-button>
          <el-button
            v-if="step < 3"
            data-testid="batch-next"
            type="primary"
            :disabled="isProductionEnv || (step === 1 ? Boolean(step1Message) : Boolean(step2Message))"
            @click="advanceStep"
          >
            {{ step === 1 ? '下一步：设条件与返回' : '下一步：确认并生成' }}
          </el-button>
          <el-button
            v-else
            data-testid="batch-primary"
            type="primary"
            :loading="submitting || previewLoading"
            :disabled="isProductionEnv"
            @click="handlePrimaryAction"
          >
            {{ actionLabel }}
          </el-button>
        </div>
      </div>
    </template>

    <el-dialog
      v-model="conflictVisible"
      data-testid="batch-conflict-dialog"
      title="已存在相同路径的规则"
      width="620px"
      append-to-body
      :close-on-click-modal="false"
    >
      <el-alert
        type="warning"
        show-icon
        :closable="false"
        title="以下规则与本次将生成的规则重复。平台不会静默覆盖已有规则，请确认如何处理。"
        class="conflict-alert"
      />
      <ul class="conflict-list">
        <li v-for="(item, index) in conflictList" :key="index">
          <span class="conflict-desc">{{ conflictDescription(item) }}</span>
          <span v-if="item.method || item.path" class="mono conflict-target">
            {{ item.method }} {{ item.path }}
          </span>
        </li>
      </ul>
      <template #footer>
        <el-button data-testid="batch-conflict-cancel" @click="cancelConflict">取消</el-button>
        <el-button
          v-if="conflictList.some((item) => item.ruleId)"
          data-testid="batch-conflict-open-existing"
          type="primary"
          @click="openExistingFromConflict"
        >
          打开已有规则
        </el-button>
        <el-button data-testid="batch-conflict-force" :type="conflictList.some((item) => item.ruleId) ? 'default' : 'primary'" @click="confirmCreateDuplicate">
          仍然新建重复规则
        </el-button>
      </template>
    </el-dialog>
  </el-dialog>
</template>

<style scoped>
.wizard-body {
  max-height: 70vh;
  overflow-y: auto;
  padding: 2px 2px 4px;
}

.wizard-steps {
  margin-bottom: var(--pt-space-4, 16px);
}

.wizard-split {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 286px;
  gap: 16px;
  align-items: start;
}

.wizard-main {
  min-width: 0;
}

.wizard-side {
  min-width: 0;
}

.section-card {
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-panel, 12px);
  background: var(--pt-panel);
  padding: 14px 16px;
  margin-bottom: 12px;
  box-shadow: var(--pt-shadow-card);
}

.section-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 10px;
}

.section-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--pt-text);
  margin-bottom: 10px;
}

.section-head .section-title {
  margin-bottom: 2px;
}

.section-sub {
  margin: 0;
}

.reuse-select {
  width: 232px;
  flex: none;
}

.reuse-row {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 12px;
  padding: 8px 10px;
  border: 1px dashed var(--pt-line-soft);
  border-radius: var(--pt-r-sm, 8px);
  background: var(--pt-panel-2);
}

.reuse-row .reuse-label {
  margin: 0;
  white-space: nowrap;
}

.reuse-row .hint-text {
  margin: 0;
}

.two-col {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px;
}

.compact-gap {
  margin-bottom: 12px;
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

.req {
  color: var(--pt-danger);
}

.field-tools {
  display: flex;
  gap: 8px;
  margin-bottom: 6px;
}

.full-width {
  width: 100%;
}

.hint-text {
  margin: 6px 0 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--pt-muted);
}

.hint-text.is-info {
  color: var(--pt-info-text);
}

.hint-text.is-warning {
  color: var(--pt-warn-text);
}

.inline-error {
  margin: 6px 0 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--pt-danger);
}

.inline-error.root-error {
  border: 1px solid var(--pt-p0-line);
  background: var(--pt-p0-soft);
  border-radius: var(--pt-r-sm, 8px);
  padding: 10px 12px;
}

.error-title {
  display: flex;
  align-items: center;
  gap: 6px;
  font-weight: 600;
}

.root-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 8px;
}

.wide-warning {
  margin-top: 10px;
}

.info-strip {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 10px;
  padding: 8px 10px;
  border: 1px solid var(--pt-info-line);
  background: var(--pt-info-soft);
  border-radius: var(--pt-r-sm, 8px);
  font-size: 12px;
  line-height: 1.5;
  color: var(--pt-info-text);
}

.range-tabs {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 14px;
  border-bottom: 1px solid var(--pt-line-soft);
  padding-bottom: 10px;
}

.range-tab {
  border: 1px solid var(--pt-line);
  background: var(--pt-panel);
  color: var(--pt-muted);
  border-radius: var(--pt-r-sm, 8px);
  padding: 6px 12px;
  font-size: 13px;
  cursor: pointer;
}

.range-tab:hover:not(:disabled):not(.disabled) {
  border-color: var(--pt-accent-line);
  color: var(--pt-accent-text);
}

.range-tab.active {
  border-color: var(--pt-accent-line);
  background: var(--pt-accent-soft);
  color: var(--pt-accent-text);
  font-weight: 600;
}

.range-tab:disabled,
.range-tab.disabled {
  cursor: not-allowed;
  color: var(--pt-placeholder);
  background: var(--pt-panel-2);
  border-color: var(--pt-line-soft);
}

.prefix-input :deep(.el-input__inner) {
  font-family: var(--pt-font-mono, ui-monospace, SFMono-Regular, Menlo, monospace);
}

.interface-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}

.interface-toolbar-right {
  display: flex;
  gap: 8px;
}

.hidden-file-input {
  display: none;
}

.empty-box {
  border: 1px dashed var(--pt-line);
  border-radius: var(--pt-r-sm, 8px);
  background: var(--pt-panel-2);
  padding: 18px 14px;
  text-align: center;
  color: var(--pt-muted);
  font-size: 13px;
  line-height: 1.6;
}

.empty-box.compact {
  padding: 12px;
  margin: 0;
}

.empty-box p {
  margin: 0 0 10px;
}

.empty-actions {
  display: flex;
  justify-content: center;
  flex-wrap: wrap;
  gap: 8px;
}

.file-chip-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}

.file-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px 10px;
  border-radius: var(--pt-r-pill, 99px);
  border: 1px solid var(--pt-line);
  background: var(--pt-panel-2);
  font-size: 12px;
  color: var(--pt-text);
}

.interface-search-row {
  display: flex;
  align-items: center;
  gap: 12px;
  margin: 10px 0;
}

.interface-groups {
  max-height: 320px;
  overflow-y: auto;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-sm, 8px);
}

.interface-group + .interface-group {
  border-top: 1px solid var(--pt-line-soft);
}

.group-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 7px 10px;
  background: var(--pt-thead);
  font-size: 12px;
  color: var(--pt-muted);
}

.group-tag {
  font-weight: 600;
  color: var(--pt-text);
}

.interface-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 10px;
  border-top: 1px solid var(--pt-line-soft);
  cursor: pointer;
  font-size: 12px;
}

.interface-row:hover {
  background: var(--pt-row-hover);
}

.interface-row.selected {
  background: var(--pt-accent-soft);
}

.interface-row.disabled {
  cursor: not-allowed;
  opacity: 0.6;
}

.interface-row .path-text {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  flex: 1 1 auto;
  color: var(--pt-text);
}

.interface-row .name-text {
  flex: 0 1 auto;
  max-width: 180px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--pt-muted);
}

.selection-footer {
  margin-top: 8px;
  font-size: 12px;
  color: var(--pt-text);
}

.selection-footer .is-warning {
  color: var(--pt-warn-text);
}

.method-chip {
  display: inline-block;
  min-width: 40px;
  text-align: center;
  padding: 1px 5px;
  border-radius: var(--pt-r-xs, 6px);
  font-size: 11px;
  font-weight: 600;
  background: var(--pt-panel-3);
  color: var(--pt-muted);
}

.method-get {
  color: var(--pt-ok-text);
  background: var(--pt-ok-soft);
}

.method-post {
  color: var(--pt-info-text);
  background: var(--pt-info-soft);
}

.method-put {
  color: var(--pt-warn-text);
  background: var(--pt-warn-soft);
}

.method-delete {
  color: var(--pt-danger);
  background: var(--pt-p0-soft);
}

.method-any {
  color: var(--pt-purple-text);
  background: var(--pt-purple-soft);
}

.mini-flag {
  display: inline-block;
  padding: 1px 6px;
  margin-left: 6px;
  border-radius: var(--pt-r-pill, 99px);
  font-size: 11px;
  line-height: 1.6;
  border: 1px solid var(--pt-line);
  color: var(--pt-muted);
  background: var(--pt-panel-2);
  white-space: nowrap;
}

.mini-flag.purple {
  color: var(--pt-purple-text);
  background: var(--pt-purple-soft);
  border-color: var(--pt-purple-line);
}

.mini-flag.info {
  color: var(--pt-info-text);
  background: var(--pt-info-soft);
  border-color: var(--pt-info-line);
}

.mini-flag.danger {
  color: var(--pt-danger);
  background: var(--pt-p0-soft);
  border-color: var(--pt-p0-line);
}

.preview-panel {
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-panel, 12px);
  background: var(--pt-side-bg);
  padding: 14px;
  font-size: 12px;
  color: var(--pt-muted);
}

.preview-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 10px;
}

.preview-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--pt-text);
}

.preview-path {
  font-size: 13px;
  color: var(--pt-purple-text);
  word-break: break-all;
  margin-bottom: 8px;
}

.preview-meta {
  display: flex;
  flex-direction: column;
  gap: 6px;
  line-height: 1.5;
}

.preview-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-bottom: 8px;
}

.preview-row {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.preview-row-path {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--pt-text);
}

.preview-more,
.preview-empty {
  margin: 0 0 8px;
  line-height: 1.6;
}

.preview-notes {
  margin-top: 12px;
  padding-top: 10px;
  border-top: 1px solid var(--pt-line-soft);
  font-size: 12px;
  line-height: 1.6;
}

.preview-notes p {
  margin: 0 0 6px;
}

.preview-notes p:last-child {
  margin-bottom: 0;
}

.section-head .section-sub {
  color: var(--pt-muted);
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
  background: var(--pt-panel);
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
  flex: 1 1 150px;
  min-width: 120px;
}

.cond-operator {
  width: 96px;
}

.cond-value {
  flex: 1 1 140px;
  min-width: 110px;
}

.condition-error {
  margin-top: 6px;
}

.caller-example {
  margin: 10px 0 0;
  padding: 6px 8px;
  border-radius: var(--pt-r-xs, 6px);
  background: var(--pt-panel-2);
  font-size: 11px;
  line-height: 1.6;
  color: var(--pt-muted);
  word-break: break-all;
}

.strategy-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
  margin-bottom: 12px;
}

.strategy-card {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  text-align: left;
  padding: 10px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-sm, 8px);
  background: var(--pt-panel);
  cursor: pointer;
  color: var(--pt-text);
}

.strategy-card:hover:not(:disabled) {
  border-color: var(--pt-accent-line);
}

.strategy-card.active {
  border-color: var(--pt-accent-line);
  background: var(--pt-accent-soft);
  box-shadow: inset 0 0 0 1px var(--pt-accent-line);
}

.strategy-card:disabled {
  cursor: not-allowed;
  opacity: 0.6;
}

.strategy-radio {
  flex: 0 0 auto;
  width: 14px;
  height: 14px;
  margin-top: 2px;
  border-radius: 50%;
  border: 1.5px solid var(--pt-line);
  background: var(--pt-panel);
}

.strategy-card.active .strategy-radio {
  border-color: var(--pt-accent);
  box-shadow: inset 0 0 0 3px var(--pt-panel), inset 0 0 0 7px var(--pt-accent);
}

.strategy-text {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}

.strategy-text b {
  font-size: 12px;
  line-height: 1.4;
}

.strategy-text small {
  font-size: 11px;
  line-height: 1.5;
  color: var(--pt-muted);
}

.strategy-body {
  border-top: 1px solid var(--pt-line-soft);
  padding-top: 12px;
}

.strategy-actions {
  margin-top: 8px;
}

/* 「响应方式」预设沿用 strategy-card 的视觉，只是四列 + 更紧凑的下边距。 */
.response-mode-block {
  margin-top: 14px;
  padding-top: 12px;
  border-top: 1px solid var(--pt-line-soft);
}

.resp-presets {
  grid-template-columns: repeat(4, minmax(0, 1fr));
  margin-bottom: 8px;
}

.resp-batch-alert {
  margin: 0 0 8px;
}

.resp-batch-alert :deep(.el-alert__title) {
  font-weight: 600;
}

.resp-detail {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 4px;
}

.resp-unit {
  font-size: 11px;
  color: var(--pt-muted);
}

.expiry-picker {
  margin-top: 8px;
  width: 100%;
}

.step-blocker {
  margin: 2px 0 10px;
}

.s3-alert {
  margin-bottom: 10px;
}

.summary-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 10px;
}

.summary-item {
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-sm, 8px);
  background: var(--pt-panel-2);
  padding: 8px 10px;
  min-width: 0;
}

.summary-label {
  display: block;
  font-size: 11px;
  color: var(--pt-muted);
  margin-bottom: 4px;
}

.summary-value {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 12px;
  color: var(--pt-text);
  word-break: break-all;
}

.condition-cell {
  font-size: 12px;
  color: var(--pt-muted);
  word-break: break-all;
}

.status-enabled {
  color: var(--pt-ok-text);
  font-size: 12px;
}

.status-draft {
  color: var(--pt-muted);
  font-size: 12px;
}

.behavior-list {
  margin: 0 0 12px;
  padding-left: 18px;
  font-size: 12px;
  line-height: 1.8;
  color: var(--pt-muted);
}

.enable-toggle {
  border-top: 1px solid var(--pt-line-soft);
  padding-top: 10px;
}

.success-banner {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 14px 16px;
  border-radius: var(--pt-r-panel, 12px);
  border: 1px solid var(--pt-ok-line);
  background: var(--pt-ok-soft);
  margin-bottom: 10px;
}

.success-banner.draft {
  border-color: var(--pt-line);
  background: var(--pt-panel-2);
}

.success-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  flex: 0 0 30px;
  border-radius: 50%;
  background: var(--pt-panel);
  color: var(--pt-ok-text);
  border: 1px solid var(--pt-ok-line);
}

.success-banner.draft .success-icon {
  color: var(--pt-muted);
  border-color: var(--pt-line);
}

.success-banner h3 {
  margin: 0 0 4px;
  font-size: 15px;
  color: var(--pt-text);
}

.success-banner p {
  margin: 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--pt-muted);
}

.effect-strip {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  padding: 8px 12px;
  border-radius: var(--pt-r-sm, 8px);
  border: 1px solid var(--pt-info-line);
  background: var(--pt-info-soft);
  color: var(--pt-info-text);
  font-size: 12px;
  line-height: 1.6;
  margin-bottom: 12px;
}

.result-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 12px;
  align-items: start;
}

.url-row {
  display: flex;
  align-items: center;
  gap: 8px;
}

.url-code {
  flex: 1 1 auto;
  min-width: 0;
  padding: 7px 10px;
  border-radius: var(--pt-r-sm, 8px);
  border: 1px solid var(--pt-line);
  background: var(--pt-panel-2);
  font-size: 12px;
  color: var(--pt-text);
  overflow-x: auto;
  white-space: nowrap;
}

.chip-row {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 8px;
}

.req-chip {
  display: inline-block;
  padding: 2px 8px;
  border-radius: var(--pt-r-pill, 99px);
  border: 1px solid var(--pt-line);
  background: var(--pt-panel-2);
  font-size: 11px;
  color: var(--pt-text);
}

.curl-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 12px;
}

.curl-head .section-title {
  margin-bottom: 6px;
}

.code-block {
  margin: 0;
  padding: 10px 12px;
  border-radius: var(--pt-r-sm, 8px);
  background: var(--pt-code-bg);
  color: var(--pt-code-text);
  font-family: var(--pt-font-mono, ui-monospace, SFMono-Regular, Menlo, monospace);
  font-size: 11px;
  line-height: 1.6;
  overflow-x: auto;
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 220px;
  overflow-y: auto;
}

.test-result-card {
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-sm, 8px);
  background: var(--pt-panel-2);
  padding: 10px;
}

.test-result-head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}

.test-result-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--pt-text);
}

.test-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 12px;
  color: var(--pt-muted);
  margin-bottom: 8px;
}

.success-actions {
  display: flex;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 10px;
  margin-top: 4px;
  padding-top: 12px;
  border-top: 1px solid var(--pt-line-soft);
}

.wizard-footer {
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

.prod-alert {
  margin-bottom: 12px;
}

.conflict-alert {
  margin-bottom: 10px;
}

.conflict-list {
  margin: 0;
  padding-left: 18px;
  font-size: 12px;
  line-height: 1.8;
  color: var(--pt-text);
}

.conflict-desc {
  color: var(--pt-text);
}

.conflict-target {
  margin-left: 6px;
  color: var(--pt-muted);
}

.loading-note {
  padding: 14px;
  text-align: center;
  font-size: 12px;
  color: var(--pt-muted);
}

@media (max-width: 900px) {
  .wizard-split,
  .result-grid,
  .two-col {
    grid-template-columns: 1fr;
  }

  .strategy-grid {
    grid-template-columns: 1fr;
  }

  /* 四个响应方式预设竖排会很高，窄屏仍保持两列。 */
  .resp-presets {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .summary-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>

<style>
.batch-wizard-dialog {
  max-width: calc(100vw - 24px);
}
</style>
