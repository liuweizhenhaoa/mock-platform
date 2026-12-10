<script setup>
import { computed, nextTick, reactive, ref, watch } from 'vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import axios from 'axios'
import { ElMessage, ElMessageBox, ElNotification } from '../element'
import { useProjectStore } from '../store/project'
import { listEnvironments } from '../api/projects'
import { getLog } from '../api/logs'
import { concreteMockPath, exampleMockUrl, mockBaseUrl } from '../utils/endpoint'
import { actorLabel } from '../utils/actor'
import {
  cloneHttpRule,
  createHttpRule,
  deleteHttpRule,
  listHttpRules,
  updateHttpRule
} from '../api/httpRules'
import { restoreRecycleItem } from '../api/collaboration'
import { createRuleTemplate, deleteRuleTemplate, listRuleTemplates } from '../api/templates'
import { EXPIRY_OPTIONS, EXPIRY_OPTIONS_WITH_KEEP, expiryPayload, formatExpiry } from '../utils/expiry'
import RuleTemplateManager from '../components/RuleTemplateManager.vue'
import RuleVersionPanel from '../components/RuleVersionPanel.vue'
import PageHeader from '../components/ui/PageHeader.vue'
import PtBadge from '../components/ui/PtBadge.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ProductionMockAlert from '../components/ui/ProductionMockAlert.vue'

const store = useProjectStore()
const route = useRoute()
const router = useRouter()

const rules = ref([])
const environments = ref([])
const loading = ref(false)
const saving = ref(false)
const editorMode = ref('')
const selectedRuleId = ref(null)
const editingId = ref(null)
const searchKeyword = ref('')
const statusFilter = ref('all')
const methodFilter = ref('all')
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

const activeTab = ref('basic')
const nameInputRef = ref(null)
const pathInputRef = ref(null)
const errors = reactive({
  name: '',
  path: '',
  environmentId: '',
  bodyMatchValue: '',
  sourceIps: '',
  targetHost: '',
  responseBody: ''
})

const editorTabs = [
  { name: 'basic', label: '基本信息' },
  { name: 'match', label: '请求匹配' },
  { name: 'response', label: '响应' },
  { name: 'expiry', label: '有效期' },
  { name: 'version', label: '版本信息' }
]

const form = reactive({
  name: '',
  path: '',
  method: 'GET',
  bodyMatchType: 'NONE',
  bodyMatchValue: '',
  sourceIps: '',
  targetHost: '',
  statusCode: 200,
  contentType: 'application/json',
  responseBody: '{\n  "ok": true\n}',
  delayMs: 0,
  priority: 0,
  enabled: true,
  environmentId: null
})
const headerRows = ref([])
const queryRows = ref([])
const responseHeaderRows = ref([])

const project = computed(() => store.currentProject)
const currentEnvironment = computed(() => store.currentEnvironment)
const isProduction = computed(() => store.isProduction)
const entryBase = computed(() => mockBaseUrl(project.value?.code))
const httpTemplates = computed(() => templates.value.filter((item) => item.resourceType === 'HTTP'))
const currentRule = computed(() => rules.value.find((rule) => rule.id === editingId.value) || null)
const filteredRules = computed(() => {
  const environmentId = store.currentEnvironmentId
  const keyword = searchKeyword.value.trim().toLowerCase()
  return rules.value.filter((rule) => {
    if (environmentId && rule.environmentId !== environmentId) return false
    if (methodFilter.value !== 'all' && rule.method !== methodFilter.value) return false
    if (statusFilter.value === 'expired' && !isExpired(rule)) return false
    if (statusFilter.value === 'enabled' && (!rule.enabled || isExpired(rule))) return false
    if (statusFilter.value === 'disabled' && (rule.enabled || isExpired(rule))) return false
    if (!keyword) return true
    return `${rule.name || ''} ${rule.path || ''} ${rule.method || ''}`.toLowerCase().includes(keyword)
  })
})
const groupedRules = computed(() => {
  const groups = [
    { key: 'enabled', label: '启用中', rules: [] },
    { key: 'disabled', label: '已停用', rules: [] },
    { key: 'expired', label: '已过期', rules: [] }
  ]
  for (const rule of filteredRules.value) {
    const group = isExpired(rule) ? groups[2] : rule.enabled ? groups[0] : groups[1]
    group.rules.push(rule)
  }
  return groups.filter((group) => group.rules.length)
})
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
const editorSubtitle = computed(() => {
  if (!editorMode.value) return ''
  const parts = []
  if (currentEnvironment.value) parts.push(`${currentEnvironment.value.name} (${currentEnvironment.value.code})`)
  if (entryBase.value) parts.push(`入口 ${entryBase.value}/**`)
  if (form.targetHost) parts.push(`出站目标 ${form.targetHost}`)
  return parts.join(' · ')
})

const returnTo = computed(() => {
  const value = route.query.returnTo
  return typeof value === 'string' && value.startsWith('/') ? value : ''
})

watch(
  () => [store.currentId, store.currentEnvironmentId],
  async ([id, environmentId]) => {
    rules.value = []
    editorMode.value = ''
    editingId.value = null
    selectedRuleId.value = null
    selectedRules.value = []
    testResult.value = null
    if (!id) return
    if (!environments.value.length || environments.value.some((env) => env.id === environmentId) === false) {
      const { data } = await listEnvironments(id)
      environments.value = data
    }
    await loadRules()
    const fromLogId = Number(route.query.fromLogId)
    if (fromLogId) {
      await openFromLog(fromLogId)
      return
    }
    if (route.query.new === '1') {
      await openCreateFromQuery()
      return
    }
    const editRuleId = Number(route.query.editRuleId)
    if (editRuleId) {
      const rule = rules.value.find((item) => item.id === editRuleId)
      if (rule) openEdit(rule)
    }
  },
  { immediate: true }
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
    if (rule) openEdit(rule)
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

function clearQueryKeys(keys) {
  const query = { ...route.query }
  for (const key of keys) delete query[key]
  if (JSON.stringify(query) !== JSON.stringify(route.query)) {
    router.replace({ query })
  }
}

async function openCreateFromQuery() {
  if (!(await openCreate())) {
    clearQueryKeys(['new', 'method', 'path', 'fromLogId', 'templateId'])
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
    if (method || path) form.name = `${form.method} ${form.path}`.slice(0, 120)
  }
  markClean()
  clearQueryKeys(['new', 'method', 'path', 'fromLogId', 'templateId'])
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
  try {
    const { data } = await listHttpRules(store.currentId)
    rules.value = data
  } finally {
    loading.value = false
  }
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
  rows.value.push({ name: '', value: '' })
}

function removeRow(rows, index) {
  rows.value.splice(index, 1)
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

async function openCreate(skipGuard = false) {
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止创建 Mock 规则')
    return false
  }
  if (!skipGuard && !(await confirmDiscard())) return false
  editorMode.value = 'create'
  editingId.value = null
  selectedRuleId.value = null
  Object.assign(form, {
    name: '',
    path: '/api/example',
    method: 'GET',
    bodyMatchType: 'NONE',
    bodyMatchValue: '',
    sourceIps: '',
    targetHost: '',
    statusCode: 200,
    contentType: 'application/json',
    responseBody: '{\n  "ok": true\n}',
    delayMs: 0,
    priority: 0,
    enabled: true,
    environmentId: store.currentEnvironmentId ?? environments.value[0]?.id ?? null
  })
  headerRows.value = []
  queryRows.value = []
  responseHeaderRows.value = []
  expiryMode.value = '24h'
  testBody.value = ''
  testResult.value = null
  templateId.value = null
  activeTab.value = 'basic'
  clearErrors()
  markClean()
  await nextTick()
  nameInputRef.value?.focus()
  return true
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
  const method = (log.httpMethod || 'GET').toUpperCase()
  form.method = method
  form.path = log.requestPath || '/'
  form.name = `${method} ${form.path}`.slice(0, 120)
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
    delayMs: payload.delayMs ?? 0,
    priority: payload.priority ?? 0,
    enabled: true,
    environmentId: form.environmentId
  })
  headerRows.value = rowsFromJson(payload.matchHeaders)
  queryRows.value = rowsFromJson(payload.matchQuery)
  responseHeaderRows.value = rowsFromJson(payload.responseHeaders)
  expiryMode.value = '24h'
  markClean()
  ElMessage.success(`已应用模板「${template.name}」`)
}

async function saveAsTemplate() {
  let payload
  try {
    payload = buildPayload()
  } catch (error) {
    ElMessage.error(error.message)
    return
  }
  const { value } = await ElMessageBox.prompt('保存当前规则为项目模板，环境与有效期不会写入模板。', '存为模板', {
    inputValue: form.name || '常用规则',
    inputPattern: /\S+/,
    inputErrorMessage: '请填写模板名称',
    confirmButtonText: '保存模板'
  })
  templateSaving.value = true
  try {
    const templatePayload = {
      name: payload.name,
      path: payload.path,
      method: payload.method,
      bodyMatchType: payload.bodyMatchType,
      bodyMatchValue: payload.bodyMatchValue,
      sourceIps: payload.sourceIps,
      targetHost: payload.targetHost,
      statusCode: payload.statusCode,
      contentType: payload.contentType,
      responseBody: payload.responseBody,
      delayMs: payload.delayMs,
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
  await ElMessageBox.confirm(`删除模板「${template.name}」？规则不会受影响。`, '删除模板', { type: 'warning' })
  try {
    await deleteRuleTemplate(store.currentId, template.id)
    await loadTemplates()
    if (templateId.value === template.id) templateId.value = null
    ElMessage.success('模板已删除')
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '删除模板失败')
  }
}

function openEdit(rule) {
  editorMode.value = 'edit'
  editingId.value = rule.id
  selectedRuleId.value = rule.id
  Object.assign(form, {
    name: rule.name,
    path: rule.path,
    method: rule.method,
    bodyMatchType: rule.bodyMatchType || 'NONE',
    bodyMatchValue: rule.bodyMatchValue || '',
    sourceIps: rule.sourceIps || '',
    targetHost: rule.targetHost || '',
    statusCode: rule.statusCode,
    contentType: rule.contentType,
    responseBody: rule.responseBody || '',
    delayMs: rule.delayMs,
    priority: rule.priority,
    enabled: rule.enabled,
    environmentId: rule.environmentId
  })
  headerRows.value = rowsFromJson(rule.matchHeaders)
  queryRows.value = rowsFromJson(rule.matchQuery)
  responseHeaderRows.value = responseHeaderRowsOf(rule)
  expiryMode.value = 'keep'
  testBody.value = rule.bodyMatchType === 'JSON' ? prettyJson(rule.bodyMatchValue) : (rule.bodyMatchValue || '')
  testResult.value = null
  activeTab.value = 'basic'
  clearErrors()
  markClean()
}

async function selectRule(rule) {
  if (editorMode.value === 'edit' && editingId.value === rule.id) return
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
  return {
    ...form,
    ...expiryPayload(expiryMode.value),
    bodyMatchValue: form.bodyMatchType === 'NONE' ? null : form.bodyMatchValue,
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
  errors.environmentId = ''
  errors.bodyMatchValue = ''
  errors.sourceIps = ''
  errors.targetHost = ''
  errors.responseBody = ''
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

function ipSpecError(value) {
  const text = (value || '').trim()
  if (!text) return ''
  for (const token of text.split(/[,\s;]+/).filter(Boolean)) {
    if (!ipTokenValid(token)) {
      return `来源 IP 条件不合法：${token}（支持单个 IP 或 CIDR，多个用逗号分隔）`
    }
  }
  return ''
}

function ipTokenValid(token) {
  const parts = token.split('/')
  if (parts.length > 2) return false
  const address = parts[0]
  const prefix = parts[1]
  if (prefix !== undefined && !/^\d+$/.test(prefix)) return false
  if (address.includes(':')) {
    return /^[0-9a-fA-F:.]+$/.test(address) && (prefix === undefined || Number(prefix) <= 128)
  }
  const octets = address.split('.')
  return octets.length === 4
    && octets.every((part) => /^\d{1,3}$/.test(part) && Number(part) <= 255)
    && (prefix === undefined || Number(prefix) <= 32)
}

function isExpired(rule) {
  return Boolean(rule?.expiresAt) && new Date(rule.expiresAt).getTime() < Date.now()
}

async function validate() {
  clearErrors()
  if (!form.name.trim()) errors.name = '请填写规则名称'
  if (!form.path.trim()) errors.path = '请填写规则路径'
  if (!form.environmentId) errors.environmentId = '请选择规则所属环境'
  if (form.bodyMatchType !== 'NONE' && !(form.bodyMatchValue || '').trim()) {
    errors.bodyMatchValue = '请填写 Body 匹配内容'
  } else {
    const bodyError = bodyMatchError()
    if (bodyError) errors.bodyMatchValue = bodyError
  }
  if (responseJsonError.value) errors.responseBody = responseJsonError.value
  const sourceIpError = ipSpecError(form.sourceIps)
  if (sourceIpError) errors.sourceIps = sourceIpError
  const targetHostIssue = targetHostError(form.targetHost)
  if (targetHostIssue) errors.targetHost = targetHostIssue

  const basicError = errors.name || errors.path || errors.environmentId
  const contentError = errors.bodyMatchValue || errors.sourceIps || errors.targetHost || errors.responseBody
  if (!basicError && !contentError) return true

  activeTab.value = basicError ? 'basic' : 'match'
  if (basicError) {
    await nextTick()
    if (errors.name) nameInputRef.value?.focus()
    else if (errors.path) pathInputRef.value?.focus()
  }
  ElMessage.warning(basicError || contentError)
  return false
}

async function save(runAfter = false, force = false) {
  if (isProduction.value) {
    if (editorMode.value === 'create') {
      ElMessage.warning('生产环境禁止创建 Mock 规则')
      return
    }
    if (form.enabled) {
      ElMessage.warning('生产环境禁止启用 Mock 规则，请先关闭“启用”再保存')
      return
    }
  }
  if (!(await validate())) return
  let payload
  try {
    payload = buildPayload()
  } catch (buildError) {
    ElMessage.error(buildError.message)
    return
  }
  saving.value = true
  try {
    const response = editingId.value
      ? await updateHttpRule(editingId.value, payload, force)
      : await createHttpRule(store.currentId, payload, force)
    const savedId = response.data?.id || editingId.value
    editingId.value = savedId
    editorMode.value = 'edit'
    selectedRuleId.value = savedId
    await loadRules()
    markClean()
    if (form.environmentId && form.environmentId !== store.currentEnvironmentId) {
      store.selectEnvironment(form.environmentId)
    }
    ElMessage.success('保存成功')
    if (runAfter) {
      await runTest()
    }
  } catch (saveError) {
    if (saveError.response?.status === 409) {
      conflicts.value = saveError.response.data?.conflicts || []
      pendingSave.value = { runAfter }
      conflictVisible.value = true
      return
    }
    ElMessage.error(saveError.response?.data?.message || '保存失败')
  } finally {
    saving.value = false
  }
}

async function confirmForceSave() {
  const pending = pendingSave.value
  conflictVisible.value = false
  await save(Boolean(pending?.runAfter), true)
  pendingSave.value = null
}

function viewConflictRule(conflict) {
  const rule = rules.value.find((item) => item.id === conflict.ruleId)
  if (rule) {
    conflictVisible.value = false
    openEdit(rule)
  } else {
    ElMessage.info(`冲突规则 #${conflict.ruleId} 不在当前环境列表中`)
  }
}

function openVersionTab() {
  activeTab.value = 'version'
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
    if (rule) openEdit(rule)
  } else {
    openCreate()
  }
}

async function remove(rule) {
  await ElMessageBox.confirm(`确定删除规则「${rule.name}」吗？删除后进入回收站保留 30 天。`, '删除规则', { type: 'warning' })
  const { data } = await deleteHttpRule(rule.id)
  await loadRules()
  if (editingId.value === rule.id) {
    editorMode.value = ''
    editingId.value = null
    selectedRuleId.value = null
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

async function batchSetEnabled(enabled) {
  if (!selectedRules.value.length) return
  await ElMessageBox.confirm(
    `确定${enabled ? '启用' : '停用'}选中的 ${selectedRules.value.length} 条规则吗？`,
    '批量操作',
    { type: 'warning' }
  )
  for (const rule of selectedRules.value) {
    if (rule.enabled === enabled) continue
    await updateHttpRule(rule.id, { ...rule, enabled })
  }
  await loadRules()
  ElMessage.success('批量操作完成')
}

async function batchDelete() {
  if (!selectedRules.value.length) return
  await ElMessageBox.confirm(
    `确定删除选中的 ${selectedRules.value.length} 条规则吗？批量删除不支持撤销。`,
    '批量删除',
    { type: 'warning' }
  )
  for (const rule of selectedRules.value) {
    await deleteHttpRule(rule.id)
  }
  await loadRules()
  if (editingId.value && !rules.value.some((rule) => rule.id === editingId.value)) {
    editorMode.value = ''
    editingId.value = null
    selectedRuleId.value = null
  }
  selectedRules.value = []
  ElMessage.success('已批量删除')
}

async function copyMockUrl(rule) {
  const url = exampleMockUrl(project.value?.code, rule.path)
  const hint = rule.environmentId ? `；请求头 X-Mock-Env: ${envCode(rule.environmentId)}` : ''
  try {
    await navigator.clipboard.writeText(url)
    ElMessage.success(`已复制：${url}${hint}`)
  } catch (error) {
    ElMessage.info(url)
  }
}

async function copyCurl(rule) {
  if (!project.value) return
  const method = rule.method === 'ANY' ? 'GET' : (rule.method || 'GET')
  const path = concreteMockPath(rule.path)
  const query = rowsFromJson(rule.matchQuery)
    .filter((row) => row.name)
    .map((row) => `${encodeURIComponent(row.name)}=${encodeURIComponent(row.value ?? '')}`)
    .join('&')
  const url = `${entryBase.value}${path === '/' ? '' : path}${query ? `?${query}` : ''}`
  const lines = []
  if (rule.targetHost) {
    lines.push(`# 探针拦截出站目标 ${rule.targetHost} 的请求，平台入口如下`)
  }
  lines.push(`curl -X ${method} '${url}'`)
  const envCodeValue = envCode(rule.environmentId)
  if (envCodeValue) lines.push(`  -H 'X-Mock-Env: ${envCodeValue}'`)
  if (rule.contentType && method !== 'GET' && method !== 'HEAD') {
    lines.push(`  -H 'Content-Type: ${rule.contentType}'`)
  }
  for (const row of rowsFromJson(rule.matchHeaders)) {
    if (row.name) lines.push(`  -H '${row.name}: ${String(row.value ?? '').replace(/'/g, "'\\''")}'`)
  }
  if (rule.bodyMatchType && rule.bodyMatchType !== 'NONE' && rule.bodyMatchValue
      && method !== 'GET' && method !== 'HEAD') {
    lines.push(`  --data-raw '${String(rule.bodyMatchValue).replace(/'/g, "'\\''")}'`)
  }
  const command = lines.join(' \\\n')
  try {
    await navigator.clipboard.writeText(command)
    ElMessage.success('curl 已复制（含 X-Mock-Env 与匹配条件）')
  } catch (error) {
    ElMessage.info(command)
  }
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

function onRowCommand(command, rule) {
  if (command === 'copy-url') copyMockUrl(rule)
  else if (command === 'copy-curl') copyCurl(rule)
  else if (command === 'debug') openDebug(rule)
  else if (command === 'history') openVersionTab()
  else if (command === 'clone') cloneRule(rule)
  else if (command === 'delete') remove(rule)
}

async function cloneRule(rule) {
  try {
    const { data } = await cloneHttpRule(rule.id)
    await loadRules()
    const created = rules.value.find((item) => item.id === data.id)
    if (created) openEdit(created)
    ElMessage.success(`已复制为停用规则「${data.name}」`)
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '复制规则失败')
  }
}

async function batchClone() {
  if (!selectedRules.value.length) return
  await ElMessageBox.confirm(
    `将选中的 ${selectedRules.value.length} 条规则各复制一份（默认停用），继续？`,
    '批量复制',
    { type: 'info', confirmButtonText: '复制' }
  )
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
  if (!currentRule.value) return
  onRowCommand(command, currentRule.value)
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
  const environment = environments.value.find((env) => env.id === form.environmentId)
  if (environment?.code) headers['X-Mock-Env'] = environment.code
  if (testBody.value && !Object.keys(headers).some((key) => key.toLowerCase() === 'content-type')) {
    headers['Content-Type'] = form.contentType || 'application/json'
  }
  testing.value = true
  testResult.value = null
  const startedAt = performance.now()
  try {
    const result = await axios.request({
      url: `/mock/${project.value.code}${path}${query ? `?${query}` : ''}`,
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
      traceId: result.headers['x-mock-trace-id'] || ''
    }
  } catch (error) {
    testResult.value = { status: 0, durationMs: Math.round(performance.now() - startedAt), body: error.message, headers: {} }
  } finally {
    testing.value = false
  }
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
  <div class="page">
    <PageHeader
      title="HTTP Mock"
      :subtitle="project
        ? `入口 ${entryBase}/** · 左侧列表仅显示当前环境，切换顶部环境即切换规则集`
        : '为 HTTP 请求配置 Mock 响应'"
    >
      <template #actions>
        <el-button v-if="returnTo" @click="router.push(returnTo)">返回来源</el-button>
        <el-button :loading="loading" @click="loadRules">刷新</el-button>
        <el-button type="primary" :disabled="!project || isProduction" @click="openCreate()">新建规则</el-button>
      </template>
    </PageHeader>

    <ProductionMockAlert :environment="currentEnvironment" />

    <EmptyState
      v-if="!project"
      title="还没有可用的项目"
      description="先创建项目与环境，再配置 HTTP Mock 规则。"
    >
      <template #actions>
        <el-button type="primary" @click="router.push('/projects')">前往项目与成员</el-button>
      </template>
    </EmptyState>

    <div v-else class="rules-layout">
      <aside class="rule-list-panel">
        <div class="list-head">
          <div class="list-title">
            <b>规则列表</b>
            <span class="muted">{{ filteredRules.length }} / {{ rules.length }}</span>
          </div>
          <el-button size="small" type="primary" plain :disabled="isProduction" @click="openCreate()">新建</el-button>
        </div>

        <el-input
          v-model="searchKeyword"
          size="small"
          placeholder="搜索名称 / 路径 / 方法"
          clearable
          class="list-search"
        />

        <div class="filter-row">
          <el-select v-model="statusFilter" size="small" class="filter-select">
            <el-option label="全部状态" value="all" />
            <el-option label="启用中" value="enabled" />
            <el-option label="已停用" value="disabled" />
            <el-option label="已过期" value="expired" />
          </el-select>
          <el-select v-model="methodFilter" size="small" class="filter-select">
            <el-option label="全部方法" value="all" />
            <el-option
              v-for="m in ['GET', 'POST', 'PUT', 'DELETE', 'PATCH', 'HEAD', 'OPTIONS', 'ANY']"
              :key="m"
              :label="m"
              :value="m"
            />
          </el-select>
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
            <span class="muted selected-count">已选 {{ selectedRules.length }}</span>
            <el-button link size="small" :disabled="isProduction" @click="batchSetEnabled(true)">启用</el-button>
            <el-button link size="small" @click="batchSetEnabled(false)">停用</el-button>
            <el-button link size="small" @click="batchClone">复制</el-button>
            <el-button link size="small" type="danger" @click="batchDelete">删除</el-button>
          </template>
        </div>

        <div class="rule-list" v-loading="loading">
          <template v-if="groupedRules.length">
            <div v-for="group in groupedRules" :key="group.key" class="rule-group">
              <div class="group-title">
                <span>{{ group.label }}</span>
                <span class="group-count">{{ group.rules.length }}</span>
              </div>
              <div
                v-for="rule in group.rules"
                :key="rule.id"
                class="rule-item"
                :class="{ active: selectedRuleId === rule.id }"
                role="button"
                tabindex="0"
                @click="selectRule(rule)"
                @keydown.enter="selectRule(rule)"
              >
                <el-checkbox
                  :model-value="isRuleSelected(rule)"
                  class="row-check"
                  @click.stop
                  @change="toggleRuleSelection(rule)"
                />
                <div class="rule-item-main">
                  <div class="rule-name">
                    <span
                      class="dot"
                      :class="isExpired(rule) ? 'dot-expired' : (rule.enabled ? 'dot-on' : 'dot-off')"
                    />
                    <span class="name-text">{{ rule.name }}</span>
                  </div>
                  <div class="rule-path mono">{{ rule.method }} {{ rule.path }}</div>
                </div>
                <span
                  v-if="rule.sourceIps"
                  class="rule-flag"
                  :title="`来源 IP：${rule.sourceIps}`"
                >IP 定向</span>
                <span
                  v-if="rule.targetHost"
                  class="rule-flag"
                  :title="`出站目标：${rule.targetHost}`"
                >出站</span>
                <span v-if="isExpired(rule)" class="rule-flag danger">过期</span>
                <span v-else-if="!rule.enabled" class="rule-flag">停用</span>
              </div>
            </div>
          </template>
          <EmptyState
            v-else
            :title="rules.length ? '没有匹配的规则' : '还没有 HTTP Mock 规则'"
            :description="rules.length
              ? '换个关键词或筛选条件，查看当前环境的其他规则。'
              : '新建第一条规则，命中后返回固定响应；停用或到期时返回 404 NO_RULE。'"
          >
            <template #actions>
              <el-button v-if="!rules.length" type="primary" :disabled="isProduction" @click="openCreate()">新建规则</el-button>
              <el-button v-else @click="searchKeyword = ''; statusFilter = 'all'; methodFilter = 'all'">清空筛选</el-button>
            </template>
          </EmptyState>
        </div>
      </aside>

      <section class="rule-editor-panel">
        <div v-if="!editorMode" class="editor-placeholder">
          <el-empty description="从左侧选择一条规则开始编辑" :image-size="72">
            <el-button type="primary" :disabled="isProduction" @click="openCreate()">新建规则</el-button>
          </el-empty>
          <p class="placeholder-tip">停用或到期后，命中该路径的请求返回 404 NO_RULE，不会回落真实接口。</p>
        </div>

        <template v-else>
          <header class="editor-head">
            <div class="editor-title">
              <h2>{{ editorTitle }}</h2>
              <p>{{ editorSubtitle }}</p>
            </div>
            <div class="editor-actions">
              <PtBadge v-if="editorMode === 'create'" tone="warn">未保存</PtBadge>
              <PtBadge v-else-if="isExpired(currentRule)" tone="danger">已过期</PtBadge>
              <PtBadge v-else-if="currentRule && !currentRule.enabled" tone="neutral">已停用</PtBadge>
              <el-dropdown v-if="currentRule" trigger="click" @command="onEditorCommand">
                <el-button size="small">操作</el-button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item command="copy-url">复制地址</el-dropdown-item>
                    <el-dropdown-item command="copy-curl">复制 curl</el-dropdown-item>
                    <el-dropdown-item command="debug">去调试</el-dropdown-item>
                    <el-dropdown-item command="history">版本历史</el-dropdown-item>
                    <el-dropdown-item command="clone" divided>复制规则</el-dropdown-item>
                    <el-dropdown-item command="delete">删除规则</el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </div>
          </header>

          <el-tabs v-model="activeTab" class="editor-tabs">
            <el-tab-pane label="基本信息" name="basic">
              <div class="tab-panel">
                <div v-if="editorMode === 'create'" class="template-bar">
                  <el-select
                    v-model="templateId"
                    placeholder="从模板填充"
                    clearable
                    size="small"
                    style="width: 220px"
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
                  <span class="muted">模板为项目共享，不包含环境与有效期</span>
                </div>
                <el-form label-position="top" @submit.prevent>
                  <el-row :gutter="12">
                    <el-col :span="15">
                      <el-form-item label="规则名称" required :error="errors.name">
                        <el-input
                          ref="nameInputRef"
                          v-model="form.name"
                          maxlength="128"
                          show-word-limit
                          @input="errors.name = ''"
                        />
                      </el-form-item>
                    </el-col>
                    <el-col :span="9">
                      <el-form-item label="方法" required>
                        <el-select v-model="form.method" style="width: 100%">
                          <el-option
                            v-for="m in ['GET', 'POST', 'PUT', 'DELETE', 'PATCH', 'HEAD', 'OPTIONS', 'ANY']"
                            :key="m"
                            :label="m"
                            :value="m"
                          />
                        </el-select>
                      </el-form-item>
                    </el-col>
                  </el-row>
                  <el-form-item label="路径" required :error="errors.path">
                    <el-input
                      ref="pathInputRef"
                      v-model="form.path"
                      class="mono"
                      placeholder="/api/users/1 或 /api/users/**"
                      @input="errors.path = ''"
                    />
                    <div class="muted field-hint">
                      支持 * 单段、** 多段、{id} 占位；示例：{{ exampleMockUrl(project?.code, form.path) }}
                    </div>
                  </el-form-item>
                  <el-row :gutter="12">
                    <el-col :span="14">
                      <el-form-item label="环境" required :error="errors.environmentId">
                        <el-select
                          v-model="form.environmentId"
                          placeholder="选择环境"
                          style="width: 100%"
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
                    </el-col>
                    <el-col :span="10">
                      <el-form-item label="启用">
                        <el-switch v-model="form.enabled" :disabled="isProduction && !form.enabled" />
                        <div v-if="isProduction" class="muted">生产环境只能停用，不能启用</div>
                      </el-form-item>
                    </el-col>
                  </el-row>
                  <el-row :gutter="12">
                    <el-col :span="12">
                      <el-form-item label="延迟(ms)">
                        <el-input-number v-model="form.delayMs" :min="0" :max="60000" :step="100" style="width: 100%" />
                      </el-form-item>
                    </el-col>
                    <el-col :span="12">
                      <el-form-item label="优先级">
                        <el-input-number v-model="form.priority" :min="-9999" :max="9999" style="width: 100%" />
                      </el-form-item>
                    </el-col>
                  </el-row>
                </el-form>
              </div>
            </el-tab-pane>

            <el-tab-pane label="请求匹配" name="match">
              <div class="tab-panel">
                <el-form label-position="top" @submit.prevent>
                  <el-form-item label="目标服务（出站拦截）" :error="errors.targetHost || targetHostError(form.targetHost)">
                    <el-input
                      v-model="form.targetHost"
                      class="mono"
                      placeholder="如 api.example.com、api.example.com:8443、*.example.com、[::1]:8080；留空=仅平台入口"
                      @input="errors.targetHost = ''"
                    />
                    <div class="muted">
                      探针按业务实际调用的目标服务匹配；填写后，只有发往该主机（口径 host、host:port 或 [IPv6]:port）的请求会被改写为平台 Mock，其余流量原样透传。
                    </div>
                  </el-form-item>

                  <el-form-item label="来源 IP / CIDR" :error="errors.sourceIps || ipSpecError(form.sourceIps)">
                    <el-input
                      v-model="form.sourceIps"
                      class="mono"
                      placeholder="如 127.0.0.1、10.0.0.0/8、192.168.1.10,192.168.1.11；留空=不限"
                      @input="errors.sourceIps = ''"
                    />
                    <div class="muted">
                      按服务端 TCP 来源地址（remoteAddr）匹配，不信任 X-Forwarded-For。留空表示任意来源。
                    </div>
                  </el-form-item>

                  <el-form-item label="Headers 匹配（键值行）">
                    <div class="kv-editor">
                      <div v-for="(row, index) in headerRows" :key="`h-${index}`" class="kv-row">
                        <el-input v-model="row.name" size="small" placeholder="Header 名" />
                        <el-input v-model="row.value" size="small" placeholder="值；* 表示只需存在" />
                        <el-button size="small" text type="danger" @click="removeRow(headerRows, index)">删除</el-button>
                      </div>
                      <el-button size="small" plain @click="addRow(headerRows)">+ 添加 Header 条件</el-button>
                    </div>
                  </el-form-item>

                  <el-form-item label="Query 匹配（键值行）">
                    <div class="kv-editor">
                      <div v-for="(row, index) in queryRows" :key="`q-${index}`" class="kv-row">
                        <el-input v-model="row.name" size="small" placeholder="参数名" />
                        <el-input v-model="row.value" size="small" placeholder="值；* 表示只需存在" />
                        <el-button size="small" text type="danger" @click="removeRow(queryRows, index)">删除</el-button>
                      </div>
                      <el-button size="small" plain @click="addRow(queryRows)">+ 添加 Query 条件</el-button>
                    </div>
                  </el-form-item>

                  <el-form-item label="Body 匹配">
                    <el-select v-model="form.bodyMatchType" style="width: 100%">
                      <el-option label="不匹配（NONE）" value="NONE" />
                      <el-option label="完全相等（EXACT）" value="EXACT" />
                      <el-option label="包含子串（CONTAINS）" value="CONTAINS" />
                      <el-option label="JSON 子集（JSON）" value="JSON" />
                    </el-select>
                  </el-form-item>
                  <el-form-item :error="errors.bodyMatchValue || bodyMatchError()">
                    <el-input
                      v-model="form.bodyMatchValue"
                      type="textarea"
                      :rows="5"
                      class="mono"
                      :disabled="form.bodyMatchType === 'NONE'"
                      placeholder='EXACT / CONTAINS 填文本；JSON 填子集对象，如 {"user":{"name":"alice"}}'
                      @input="errors.bodyMatchValue = ''"
                    />
                  </el-form-item>
                </el-form>
              </div>
            </el-tab-pane>

            <el-tab-pane label="响应" name="response">
              <div class="tab-panel">
                <el-form label-position="top" @submit.prevent>
                  <el-row :gutter="12">
                    <el-col :span="8">
                      <el-form-item label="状态码">
                        <el-input-number v-model="form.statusCode" :min="100" :max="599" style="width: 100%" />
                      </el-form-item>
                    </el-col>
                    <el-col :span="16">
                      <el-form-item label="Content-Type">
                        <el-input v-model="form.contentType" class="mono" />
                      </el-form-item>
                    </el-col>
                  </el-row>
                  <el-form-item label="响应体" :error="errors.responseBody || responseJsonError">
                    <el-input
                      v-model="form.responseBody"
                      type="textarea"
                      :rows="10"
                      class="mono"
                      @input="errors.responseBody = ''"
                    />
                  </el-form-item>
                  <el-form-item label="响应头">
                    <div style="width: 100%">
                      <div v-for="(row, index) in responseHeaderRows" :key="index" class="kv-row">
                        <el-input v-model="row.name" size="small" placeholder="Header 名称，如 Set-Cookie" />
                        <el-input v-model="row.value" size="small" placeholder="Header 值" />
                        <el-button size="small" text type="danger" @click="removeRow(responseHeaderRows, index)">删除</el-button>
                      </div>
                      <el-button size="small" plain @click="addRow(responseHeaderRows)">+ 添加响应头</el-button>
                    </div>
                  </el-form-item>
                </el-form>

                <el-divider content-position="left">试跑验证</el-divider>
                <el-card shadow="never" class="test-card">
                  <div class="test-head">
                    <b>试跑请求</b>
                    <PtBadge v-if="currentEnvironment" tone="ok">{{ currentEnvironment.code }}</PtBadge>
                  </div>
                  <div class="muted test-hint">
                    {{ form.method }} {{ concreteMockPath(form.path) }}，自动带 X-Mock-Env。试跑前请先保存规则。
                  </div>
                  <el-form label-position="top">
                    <el-form-item label="测试请求体" :error="testBodyError">
                      <el-input v-model="testBody" type="textarea" :rows="5" class="mono" placeholder="可选，JSON / 文本" />
                    </el-form-item>
                  </el-form>
                  <div class="test-actions">
                    <el-button type="primary" size="small" :loading="testing" :disabled="Boolean(testBodyError)" @click="runTest">
                      发送测试请求
                    </el-button>
                    <el-button size="small" :loading="saving" @click="save(true)">保存并试跑</el-button>
                  </div>
                  <div v-if="testResult" class="test-result">
                    <div class="toolbar">
                      <PtBadge :type="testStatusType(testResult.status)">{{ testResult.status }}</PtBadge>
                      <span class="muted">{{ testResult.durationMs }} ms</span>
                      <el-button v-if="testResult.traceId" size="small" text type="primary" @click="openTestLogs">查看日志</el-button>
                    </div>
                    <div class="muted mono trace-line">{{ testResult.traceId || '无 trace' }}</div>
                    <pre class="json-box small-box">{{ testPrettyBody || '(空响应体)' }}</pre>
                  </div>
                </el-card>
              </div>
            </el-tab-pane>

            <el-tab-pane label="有效期" name="expiry">
              <div class="tab-panel">
                <el-alert
                  type="info"
                  :closable="false"
                  title="停用或到期后，命中该路径的请求返回 404 NO_RULE，不会回落真实接口；删除后进入回收站保留 30 天。"
                  class="expiry-alert"
                />
                <el-form label-position="top" @submit.prevent>
                  <el-form-item label="有效期设置">
                    <el-select v-model="expiryMode" style="width: 240px">
                      <el-option
                        v-for="option in (editorMode === 'edit' ? EXPIRY_OPTIONS_WITH_KEEP : EXPIRY_OPTIONS)"
                        :key="option.value"
                        :label="option.label"
                        :value="option.value"
                      />
                    </el-select>
                    <div class="muted field-hint">
                      {{ expiryMode === 'keep'
                        ? '保持现有有效期不变。'
                        : '保存后按所选时长计算到期时间，可在列表中查看有效期。' }}
                    </div>
                  </el-form-item>
                </el-form>
                <div v-if="currentRule" class="expiry-current">
                  <span class="k">当前有效期</span>
                  <span class="v">{{ currentRule.expiresAt ? formatExpiry(currentRule.expiresAt) : '永久有效' }}</span>
                </div>
              </div>
            </el-tab-pane>

            <el-tab-pane label="版本信息" name="version">
              <div class="tab-panel">
                <RuleVersionPanel
                  v-if="currentRule"
                  :key="`${currentRule.id}-${currentRule.updatedAt}`"
                  :project-id="store.currentId"
                  :rule-id="currentRule.id"
                  :rule-label="currentRule.name"
                  :rule="currentRule"
                  @rolled-back="onRolledBack"
                />
                <EmptyState
                  v-else
                  title="保存后可查看版本"
                  description="新建规则保存后会生成第一个版本，可在此对比差异或回滚。"
                />
              </div>
            </el-tab-pane>
          </el-tabs>

          <div class="editor-savebar">
            <span v-if="dirty" class="dirty-note">有未保存修改</span>
            <span v-else class="muted">{{ editorMode === 'create' ? '填写完成后保存' : '已保存' }}</span>
            <div class="savebar-actions">
              <el-button @click="resetEditor">重置</el-button>
              <el-button :loading="saving" :disabled="isProduction" @click="save(true)">保存并试跑</el-button>
              <el-button type="primary" :loading="saving" @click="save(false)">保存</el-button>
            </div>
          </div>
        </template>
      </section>
    </div>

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

    <el-dialog v-model="conflictVisible" title="与已有规则冲突" width="640px">
      <el-alert
        type="warning"
        :closable="false"
        title="同一环境下已有他人创建的相同方法 + 路径规则。请先确认对方规则，再决定是否仍然创建。"
        style="margin-bottom: 12px"
      />
      <el-table :data="conflicts" border size="small">
        <el-table-column label="规则" min-width="160">
          <template #default="{ row }">#{{ row.ruleId }} {{ row.ruleName }}</template>
        </el-table-column>
        <el-table-column label="Owner" width="110">
          <template #default="{ row }">{{ actorLabel(row.owner) }}</template>
        </el-table-column>
        <el-table-column label="目标" min-width="160">
          <template #default="{ row }"><span class="mono">{{ row.method }} {{ row.path }}</span></template>
        </el-table-column>
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <PtBadge :tone="row.enabled ? 'ok' : 'neutral'">{{ row.enabled ? '启用' : '停用' }}</PtBadge>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="90">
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
  </div>
</template>

<style scoped>
.rules-layout {
  display: grid;
  grid-template-columns: 320px minmax(0, 1fr);
  gap: var(--pt-space-5);
  align-items: start;
}

.rule-list-panel {
  position: sticky;
  top: var(--pt-space-4);
  display: flex;
  flex-direction: column;
  max-height: calc(100vh - 140px);
  padding: var(--pt-space-3);
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-panel);
  background: var(--pt-panel);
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

.filter-select {
  flex: 1;
  min-width: 0;
}

.list-batch {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  min-height: 28px;
  padding-bottom: var(--pt-space-2);
  border-bottom: 1px solid var(--pt-line-soft);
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

.rule-item {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  padding: var(--pt-space-2) var(--pt-space-2);
  border: 1px solid transparent;
  border-radius: var(--pt-r-md);
  cursor: pointer;
  outline: none;
  transition: background 0.12s ease, border-color 0.12s ease;
}

.rule-item:hover {
  background: var(--pt-row-hover);
}

.rule-item:focus-visible {
  border-color: var(--pt-accent);
}

.rule-item.active {
  background: var(--pt-accent-soft);
  border-color: #bfd3fb;
}

.row-check {
  flex: none;
}

.rule-item-main {
  flex: 1;
  min-width: 0;
}

.rule-name {
  display: flex;
  align-items: center;
  gap: var(--pt-space-1);
  min-width: 0;
}

.name-text {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--pt-font-sm);
  color: var(--pt-text);
}

.rule-path {
  margin-top: 2px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--pt-font-xs);
  color: var(--pt-faint);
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
  font-size: 11px;
  color: var(--pt-faint);
}

.rule-flag.danger {
  color: var(--pt-danger);
}

.rule-editor-panel {
  min-width: 0;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-panel);
  background: var(--pt-panel);
}

.editor-placeholder {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  min-height: 420px;
  padding: var(--pt-space-6);
  text-align: center;
}

.placeholder-tip {
  max-width: 420px;
  margin-top: var(--pt-space-3);
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-faint);
}

.editor-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--pt-space-4);
  padding: var(--pt-space-4) var(--pt-space-5) var(--pt-space-2);
  border-bottom: 1px solid var(--pt-line-soft);
}

.editor-title h2 {
  margin: 0;
  font-size: var(--pt-font-md);
  font-weight: 600;
  color: var(--pt-text);
}

.editor-title p {
  margin: var(--pt-space-1) 0 0;
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-faint);
}

.editor-actions {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  flex: none;
}

.editor-tabs {
  padding: 0 var(--pt-space-5);
}

.editor-tabs :deep(.el-tabs__header) {
  margin-bottom: var(--pt-space-3);
}

.tab-panel {
  min-height: 320px;
  max-width: 100%;
  padding-top: var(--pt-space-1);
  padding-bottom: var(--pt-space-4);
}

.field-hint {
  margin-top: var(--pt-space-1);
  line-height: var(--pt-lh-xs);
}

.kv-editor {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.kv-row {
  display: flex;
  gap: 6px;
  align-items: center;
}

.template-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 10px 12px;
  margin-bottom: 14px;
  border: 1px dashed var(--pt-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-row-hover);
}

.test-card {
  border: 1px solid var(--pt-line-soft);
}

.test-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 6px;
}

.test-hint {
  margin-bottom: var(--pt-space-3);
  font-size: var(--pt-font-xs);
}

.test-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.test-result {
  margin-top: 12px;
}

.trace-line {
  margin: 6px 0;
  word-break: break-all;
}

.small-box {
  max-height: 240px;
}

.expiry-alert {
  margin-bottom: var(--pt-space-4);
}

.expiry-current {
  display: flex;
  gap: var(--pt-space-3);
  padding: var(--pt-space-3);
  border-radius: var(--pt-r-md);
  background: var(--pt-row-hover);
  font-size: var(--pt-font-sm);
}

.expiry-current .k {
  color: var(--pt-muted);
}

.expiry-current .v {
  color: var(--pt-text);
  font-weight: 500;
}

.editor-savebar {
  position: sticky;
  bottom: 0;
  z-index: 2;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-3);
  padding: var(--pt-space-3) var(--pt-space-5);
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

@media (max-width: 1200px) {
  .rules-layout {
    grid-template-columns: 280px minmax(0, 1fr);
  }
}

@media (max-width: 960px) {
  .rules-layout {
    grid-template-columns: minmax(0, 1fr);
  }

  .rule-list-panel {
    position: static;
    max-height: none;
  }

  .rule-list {
    max-height: 320px;
  }
}
</style>
