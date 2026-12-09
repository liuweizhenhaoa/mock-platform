<script setup>
import { computed, nextTick, onUnmounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox, ElNotification } from 'element-plus'
import { useProjectStore } from '../store/project'
import {
  createMethodRule,
  deleteMethodRule,
  listMethodRules,
  updateMethodRule
} from '../api/methodRules'
import { restoreRecycleItem } from '../api/collaboration'
import { createRuleTemplate, deleteRuleTemplate, listRuleTemplates } from '../api/templates'
import { listAgents, listEnvironments } from '../api/projects'
import { getLog } from '../api/logs'
import { EXPIRY_OPTIONS, EXPIRY_OPTIONS_WITH_KEEP, expiryPayload, formatExpiry } from '../utils/expiry'
import { agentCommand } from '../utils/endpoint'
import { actorLabel } from '../utils/actor'
import RuleHistoryDrawer from '../components/RuleHistoryDrawer.vue'
import RuleTemplateManager from '../components/RuleTemplateManager.vue'
import PageHeader from '../components/ui/PageHeader.vue'
import TableToolbar from '../components/ui/TableToolbar.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import StatusTag from '../components/ui/StatusTag.vue'
import DrawerForm from '../components/ui/DrawerForm.vue'
import ProductionMockAlert from '../components/ui/ProductionMockAlert.vue'

const store = useProjectStore()
const route = useRoute()
const router = useRouter()
const rules = ref([])
const agents = ref([])
const environments = ref([])
const loading = ref(false)
const dialogVisible = ref(false)
const editingId = ref(null)
const searchKeyword = ref('')
const selectedRules = ref([])
const expiryMode = ref('24h')
const conflicts = ref([])
const conflictVisible = ref(false)
const pendingSave = ref(null)
const historyVisible = ref(false)
const historyRule = ref(null)
const templates = ref([])
const templateId = ref(null)
const templateSaving = ref(false)
const templateManagerVisible = ref(false)
const activeTab = ref('basic')
const classInputRef = ref(null)
const methodInputRef = ref(null)
const loadError = ref('')
const errors = reactive({
  className: '',
  methodName: '',
  environmentId: '',
  argMatchValue: '',
  targetIps: '',
  returnJson: ''
})

const extraColumns = reactive({
  env: false,
  source: false,
  owner: false,
  expiry: false,
  argMatch: false,
  returnJson: false,
  priority: false
})
const editorTabs = [
  { name: 'basic', label: '基本信息' },
  { name: 'content', label: '返回内容' }
]
let liveTimer = null
let handledFromLogId = null
let handlingNewQuery = false

const form = reactive({
  className: '',
  methodName: '',
  argMatchType: 'NONE',
  argMatchValue: '',
  returnJson: '{\n  "ok": true\n}',
  targetIps: '',
  targetAgentIds: '',
  priority: 0,
  enabled: true,
  environmentId: null
})

const project = computed(() => store.currentProject)
const currentEnvironment = computed(() => store.currentEnvironment)
const isProduction = computed(() => store.isProduction)
const returnTo = computed(() => {
  const value = route.query.returnTo
  return typeof value === 'string' && value.startsWith('/') ? value : ''
})

const editorTitle = computed(() => {
  if (!editingId.value) return '新建方法规则'
  return isAnnotation(editingRule.value) ? '确认 / 编辑方法规则' : '编辑方法规则'
})
const editorSubtitle = computed(() => {
  const parts = []
  if (currentEnvironment.value) parts.push(`${currentEnvironment.value.name} (${currentEnvironment.value.code})`)
  parts.push(hasAgents.value ? `${onlineAgents.value.length} 个探针在线` : '当前环境未接入探针')
  return parts.join(' · ')
})
const agentExample = computed(() =>
  agentCommand({
    projectCode: project.value?.code,
    environmentCode: store.currentEnvironmentCode
  })
)
// The top switcher is the single environment scope: the list always follows it.
const filteredRules = computed(() => {
  const environmentId = store.currentEnvironmentId
  const keyword = searchKeyword.value.trim().toLowerCase()
  return rules.value.filter((rule) => {
    if (environmentId && rule.environmentId !== environmentId) return false
    if (!keyword) return true
    return `${rule.className || ''} ${rule.methodName || ''} ${rule.argMatchValue || ''}`
      .toLowerCase()
      .includes(keyword)
  })
})
// Agent applicability is per environment, not per project. A project may have an agent for
// prod while staging has none; staging rules must say "未接入", never "待验证" forever.
const environmentAgents = computed(() =>
  agents.value.filter((agent) => !store.currentEnvironmentCode || agent.environment === store.currentEnvironmentCode)
)
const onlineAgents = computed(() => environmentAgents.value.filter((agent) => agent.online))
const hasAgents = computed(() => environmentAgents.value.length > 0)
const editingRule = computed(() => rules.value.find((rule) => rule.id === editingId.value) || null)
const methodTemplates = computed(() => templates.value.filter((item) => item.resourceType === 'METHOD'))
const editingValidation = computed(() =>
  editingRule.value ? validationDescriptor(editingRule.value) : null
)

const validationCodeLabels = {
  LOADED: '已加载',
  VALID: '已加载',
  CLASS_NOT_FOUND: '类不存在',
  METHOD_NOT_FOUND: '方法不存在',
  ARG_TYPE_MISMATCH: '参数类型不匹配',
  VALIDATION_ERROR: '校验失败'
}

function validationCodeLabel(code) {
  return validationCodeLabels[code] || code || '校验失败'
}

function isAnnotation(rule) {
  return rule?.source === 'ANNOTATION'
}

function isDraft(rule) {
  return isAnnotation(rule) && !rule.annotationConfirmed
}

function sourceLabel(rule) {
  return isAnnotation(rule) ? '注解' : '手动'
}

function annotationStateLabel(state) {
  return {
    ACTIVE: '已发现',
    ORPHANED: '注解已移除',
    CONFLICT: '与手工规则冲突'
  }[state] || state
}

function annotationStateType(state) {
  return {
    ACTIVE: 'success',
    ORPHANED: 'danger',
    CONFLICT: 'warning'
  }[state] || 'info'
}

function validationDescriptor(rule) {
  if (rule.annotationState === 'ORPHANED') {
    return {
      label: '注解已移除',
      type: 'danger',
      code: 'ORPHANED',
      detail: '代码中已不再扫描到该注解；规则不会自动删除。请停用或删除，重新加注解并重启业务 JVM 可恢复。'
    }
  }
  if (isAnnotation(rule) && !rule.enabled) {
    if (!rule.annotationConfirmed) {
      return {
        label: '未确认草稿',
        type: 'warning',
        code: 'DRAFT',
        detail: '草稿默认不参与命中；请填写业务返回值并点击“确认并启用”。'
      }
    }
    return {
      label: '已确认 · 未启用',
      type: 'info',
      code: 'DISABLED',
      detail: '规则已确认但处于停用状态，不参与命中。'
    }
  }
  if (rule.annotationState === 'CONFLICT') {
    return {
      label: '手工规则优先',
      type: 'warning',
      code: 'CONFLICT',
      detail: '同一 class#method 已有手工规则，未新建注解草稿；仅关联展示，不会覆盖手工规则。'
    }
  }
  if (!hasAgents.value) {
    return {
      label: '未接入探针',
      type: 'info',
      code: 'NO_AGENT',
      detail: '当前环境没有探针心跳，规则不会被标记为待验证；启动对应环境的 javaagent 后自动校验。'
    }
  }
  if (!onlineAgents.value.length) {
    return {
      label: '探针离线',
      type: 'info',
      code: 'AGENT_OFFLINE',
      detail: '当前环境的探针心跳超时，规则保留上次结果；可在探针接入页重新校验。'
    }
  }
  if (rule.validationStatus === 'VALID') {
    return {
      label: '已加载',
      type: 'success',
      code: rule.validationCode || 'LOADED',
      detail: rule.validationMessage || '类与方法已在探针 classpath 中加载'
    }
  }
  if (rule.validationStatus === 'INVALID') {
    return {
      label: validationCodeLabel(rule.validationCode),
      type: 'danger',
      code: rule.validationCode || 'VALIDATION_ERROR',
      detail: rule.validationMessage || '探针校验失败'
    }
  }
  return {
    label: '待验证',
    type: 'warning',
    code: rule.validationCode || null,
    detail: rule.validationMessage || '等待探针校验'
  }
}

function formatTime(value) {
  return value ? new Date(value).toLocaleString() : '-'
}

function clearLiveTimer() {
  if (liveTimer) {
    clearInterval(liveTimer)
    liveTimer = null
  }
}

onUnmounted(clearLiveTimer)

watch(
  () => store.currentId,
  async (id) => {
    rules.value = []
    agents.value = []
    environments.value = []
    templates.value = []
    templateId.value = null
    clearLiveTimer()
    if (!id) return
    const envResponse = await listEnvironments(id)
    environments.value = envResponse.data || []
    await Promise.all([loadRules(), loadAgents(), loadTemplates()])
    openDeepLink()
    if (store.currentId === id) {
      liveTimer = setInterval(() => refreshLive(id), 5000)
    }
  },
  { immediate: true }
)

watch(
  () => store.currentEnvironmentId,
  async () => {
    if (!store.currentId) return
    await Promise.all([loadRules(), loadAgents()])
    openDeepLink()
  }
)

watch(
  () => route.query.editRuleId,
  () => openDeepLink()
)

watch(
  () => route.query.new,
  () => openDeepLink()
)

watch(
  () => route.query.fromLogId,
  (value) => {
    const id = Number(value)
    if (id) openFromLog(id)
    else handledFromLogId = null
  }
)

function openDeepLink() {
  if (route.query.new === '1') {
    if (handlingNewQuery) return
    handlingNewQuery = true
    const opened = openCreate()
    const templateIdFromQuery = Number(route.query.templateId)
    if (opened && templateIdFromQuery) {
      if (methodTemplates.value.some((item) => item.id === templateIdFromQuery)) {
        applyTemplate(templateIdFromQuery)
      } else {
        ElMessage.warning('模板不存在或已删除，已打开空白新建表单')
      }
    }
    const query = { ...route.query }
    delete query.new
    delete query.templateId
    router.replace({ query }).finally(() => {
      handlingNewQuery = false
    })
    return
  }
  const fromLogId = Number(route.query.fromLogId)
  if (fromLogId) {
    openFromLog(fromLogId)
    return
  }
  const id = Number(route.query.editRuleId)
  if (!id) return
  const rule = rules.value.find((item) => item.id === id)
  if (rule) openEdit(rule)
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
  if (!log || log.type !== 'METHOD') {
    ElMessage.warning('只有方法调用可以存为方法 Mock 规则')
    clearQuery()
    return
  }
  let meta = null
  try {
    meta = log.diagnostics ? JSON.parse(log.diagnostics) : null
  } catch (error) {
    meta = null
  }
  const className = meta?.className || (log.target || '').split('#')[0]
  const methodName = meta?.methodName || (log.target || '').split('#')[1]
  if (!className || !methodName) {
    ElMessage.warning('该日志缺少类名/方法名，无法预填方法规则')
    clearQuery()
    return
  }
  if (!openCreate()) {
    clearQuery()
    return
  }
  form.className = className
  form.methodName = methodName
  form.environmentId = environments.value.find((env) => env.code === log.environment)?.id
    ?? form.environmentId
  const args = log.requestBody || meta?.args || ''
  if (args) {
    form.argMatchType = 'EQUALS'
    form.argMatchValue = args
  }
  ElMessage.info(`已按日志 #${log.id} 预填，确认后可保存`)
  clearQuery()
}

async function loadAgents() {
  if (!store.currentId) return
  try {
    const { data } = await listAgents(store.currentId)
    agents.value = data || []
  } catch (error) {
    agents.value = []
  }
}

async function refreshLive(projectId) {
  if (!projectId || store.currentId !== projectId) return
  try {
    const [agentResponse, ruleResponse] = await Promise.all([
      listAgents(projectId),
      listMethodRules(projectId)
    ])
    if (store.currentId !== projectId) return
    agents.value = agentResponse.data || []
    rules.value = ruleResponse.data || []
  } catch (error) {
    // Keep the last known state; the next poll retries.
  }
}

async function loadRules() {
  if (!store.currentId) return
  loading.value = true
  loadError.value = ''
  try {
    const { data } = await listMethodRules(store.currentId)
    rules.value = data
  } catch (error) {
    loadError.value = error.response?.data?.message || error.message || '规则加载失败'
    rules.value = []
  } finally {
    loading.value = false
  }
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

function applyTemplate(id) {
  if (!id) return
  const template = methodTemplates.value.find((item) => item.id === id)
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
    className: payload.className || form.className,
    methodName: payload.methodName || form.methodName,
    argMatchType: payload.argMatchType || 'NONE',
    argMatchValue: payload.argMatchValue || '',
    returnJson: payload.returnJson || '{\n  "ok": true\n}',
    targetIps: payload.targetIps || '',
    targetAgentIds: payload.targetAgentIds || '',
    priority: payload.priority ?? 0,
    enabled: true,
    environmentId: form.environmentId
  })
  expiryMode.value = '24h'
  ElMessage.success(`已应用模板「${template.name}」`)
}

async function saveAsTemplate() {
  if (!form.className || !form.methodName) {
    ElMessage.warning('请先填写类名和方法名')
    return
  }
  try {
    JSON.parse(form.returnJson)
  } catch (error) {
    ElMessage.error('返回 JSON 不合法；返回字符串时需写成 "Hello"（带双引号）')
    return
  }
  const { value } = await ElMessageBox.prompt(
    '保存当前方法规则为项目模板，环境与有效期不会写入模板。',
    '存为模板',
    {
      inputValue: form.methodName || '常用方法规则',
      inputPattern: /\S+/,
      inputErrorMessage: '请填写模板名称',
      confirmButtonText: '保存模板'
    }
  )
  templateSaving.value = true
  try {
    const { data } = await createRuleTemplate(store.currentId, {
      name: value.trim(),
      resourceType: 'METHOD',
      payload: JSON.stringify({
        className: form.className,
        methodName: form.methodName,
        argMatchType: form.argMatchType,
        argMatchValue: form.argMatchType === 'NONE' ? null : form.argMatchValue,
        returnJson: form.returnJson,
        targetIps: (form.targetIps || '').trim() || null,
        targetAgentIds: (form.targetAgentIds || '').trim() || null,
        priority: form.priority
      })
    })
    await loadTemplates()
    templateId.value = data?.id ?? null
    ElMessage.success('模板已保存，可在新建方法规则时复用')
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

function envName(id) {
  return environments.value.find((environment) => environment.id === id)?.name || '-'
}

function envCode(id) {
  return environments.value.find((environment) => environment.id === id)?.code || ''
}

function openCreate() {
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止创建 Mock 规则')
    return false
  }
  editingId.value = null
  Object.assign(form, {
    className: 'com.example.demo.UserService',
    methodName: 'getUser',
    argMatchType: 'EQUALS',
    argMatchValue: '1',
    returnJson: '{\n  "id": "1",\n  "name": "Mocked Alice"\n}',
    targetIps: '',
    targetAgentIds: '',
    priority: 0,
    enabled: true,
    environmentId: store.currentEnvironmentId ?? environments.value[0]?.id ?? null
  })
  expiryMode.value = '24h'
  templateId.value = null
  activeTab.value = 'basic'
  clearErrors()
  dialogVisible.value = true
  return true
}

function openEdit(rule) {
  editingId.value = rule.id
  Object.assign(form, {
    className: rule.className,
    methodName: rule.methodName,
    argMatchType: isAnnotation(rule) ? 'NONE' : rule.argMatchType,
    argMatchValue: isAnnotation(rule) ? '' : (rule.argMatchValue || ''),
    returnJson: rule.returnJson,
    targetIps: rule.targetIps || '',
    targetAgentIds: rule.targetAgentIds || '',
    priority: rule.priority,
    enabled: rule.annotationState === 'ORPHANED' ? false : rule.enabled,
    environmentId: rule.environmentId
  })
  expiryMode.value = 'keep'
  templateId.value = null
  activeTab.value = 'basic'
  clearErrors()
  dialogVisible.value = true
}

function payloadFromRule(rule, overrides = {}) {
  return {
    className: rule.className,
    methodName: rule.methodName,
    argMatchType: rule.argMatchType,
    argMatchValue: rule.argMatchValue,
    returnJson: rule.returnJson,
    targetIps: rule.targetIps,
    targetAgentIds: rule.targetAgentIds,
    priority: rule.priority,
    enabled: rule.enabled,
    environmentId: rule.environmentId,
    confirmAnnotation: false,
    ...overrides
  }
}

function clearErrors() {
  errors.className = ''
  errors.methodName = ''
  errors.environmentId = ''
  errors.argMatchValue = ''
  errors.targetIps = ''
  errors.returnJson = ''
}

function ipSpecError(value) {
  const text = (value || '').trim()
  if (!text) return ''
  for (const token of text.split(/[,\s;]+/).filter(Boolean)) {
    if (!ipTokenValid(token)) {
      return `目标 IP 条件不合法：${token}（支持单个 IP 或 CIDR，多个用逗号分隔）`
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

async function validate() {
  clearErrors()
  const editing = editingRule.value
  if (!form.className.trim()) errors.className = '请填写类名'
  if (!form.methodName.trim()) errors.methodName = '请填写方法名'
  if (!form.environmentId) errors.environmentId = '请选择环境'
  if (form.argMatchType !== 'NONE' && !form.argMatchValue) {
    errors.argMatchValue = '匹配方式不是 NONE 时必须填写匹配值'
  }
  const targetIpError = ipSpecError(form.targetIps)
  if (targetIpError) errors.targetIps = targetIpError
  if (editing && isAnnotation(editing) && editing.annotationState === 'ORPHANED' && form.enabled) {
    errors.className = '注解已从代码移除，孤立规则不能启用；请停用或删除'
  }
  try {
    JSON.parse(form.returnJson)
  } catch (error) {
    errors.returnJson = '返回 JSON 不合法；返回字符串时需写成 "Hello"（带双引号）'
  }

  const basicError =
    errors.className || errors.methodName || errors.environmentId
    || errors.argMatchValue || errors.targetIps
  if (basicError || errors.returnJson) {
    activeTab.value = basicError ? 'basic' : 'content'
    if (basicError) {
      await nextTick()
      if (errors.className) classInputRef.value?.focus()
      else if (errors.methodName) methodInputRef.value?.focus()
    }
    ElMessage.warning(basicError || errors.returnJson)
    return false
  }
  return true
}

async function save(confirmAnnotation = false, force = false) {
  if (isProduction.value && (confirmAnnotation || form.enabled)) {
    ElMessage.warning('生产环境禁止启用 Mock 规则，请先关闭“启用”再保存')
    return
  }
  if (!(await validate())) return
  const enabled = confirmAnnotation ? true : form.enabled
  const payload = {
    ...form,
    ...expiryPayload(expiryMode.value),
    enabled,
    argMatchValue: form.argMatchType === 'NONE' ? null : form.argMatchValue,
    targetIps: (form.targetIps || '').trim() || null,
    targetAgentIds: (form.targetAgentIds || '').trim() || null,
    confirmAnnotation
  }
  try {
    if (editingId.value) {
      await updateMethodRule(editingId.value, payload, force)
    } else {
      await createMethodRule(store.currentId, payload, force)
    }
  } catch (error) {
    if (error.response?.status === 409) {
      conflicts.value = error.response.data?.conflicts || []
      pendingSave.value = { confirmAnnotation }
      conflictVisible.value = true
      return
    }
    ElMessage.error(error.response?.data?.message || '保存失败')
    return
  }
  dialogVisible.value = false
  await Promise.all([loadRules(), loadAgents()])
  if (form.environmentId && form.environmentId !== store.currentEnvironmentId) {
    store.selectEnvironment(form.environmentId)
  }
  ElMessage.success(confirmAnnotation ? '已确认并启用' : '保存成功')
}

async function confirmForceSave() {
  const pending = pendingSave.value
  conflictVisible.value = false
  await save(Boolean(pending?.confirmAnnotation), true)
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

function openHistory(rule) {
  historyRule.value = rule
  historyVisible.value = true
}

async function onRolledBack() {
  await Promise.all([loadRules(), loadAgents()])
  if (editingId.value) {
    const rule = rules.value.find((item) => item.id === editingId.value)
    if (rule) openEdit(rule)
  }
}

function onRowCommand(command, rule) {
  if (command === 'disable') disable(rule)
  else if (command === 'history') openHistory(rule)
  else if (command === 'delete') remove(rule)
}

async function disable(rule) {
  await updateMethodRule(rule.id, payloadFromRule(rule, { enabled: false }))
  await Promise.all([loadRules(), loadAgents()])
  notifyDisabled(rule)
}

function notifyDisabled(rule) {
  ElNotification({
    title: '已停用方法规则',
    message: `${rule.className}#${rule.methodName}：调用将走真实方法；5 秒内可撤销`,
    type: 'warning',
    duration: 5000,
    onClick: () => undoDisable(rule)
  })
}

async function undoDisable(rule) {
  try {
    await updateMethodRule(rule.id, payloadFromRule(rule, {
      enabled: true,
      confirmAnnotation: Boolean(isAnnotation(rule) && rule.annotationConfirmed)
    }))
    await Promise.all([loadRules(), loadAgents()])
    ElMessage.success('已重新启用')
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '撤销失败')
  }
}

async function remove(rule) {
  await ElMessageBox.confirm(
    `确定删除方法规则 ${rule.className}#${rule.methodName} 吗？删除后进入回收站保留 30 天。`,
    '删除规则',
    { type: 'warning' }
  )
  const { data } = await deleteMethodRule(rule.id)
  await Promise.all([loadRules(), loadAgents()])
  ElNotification({
    title: '已删除方法规则',
    message: `${rule.className}#${rule.methodName} 已移入回收站，5 秒内可撤销`,
    type: 'success',
    duration: 5000,
    onClick: () => undoDelete(rule, data?.recycleItemId)
  })
}

async function undoDelete(rule, recycleItemId) {
  if (!recycleItemId) {
    ElMessage.error('回收站记录缺失，请到回收站恢复')
    return
  }
  try {
    const { data } = await restoreRecycleItem(store.currentId, recycleItemId)
    await Promise.all([loadRules(), loadAgents()])
    const label = `${rule.className}#${rule.methodName}`
    if (data.restoredAsDisabled) {
      ElMessage.warning(`已恢复 ${label}：${data.message}`)
    } else {
      ElMessage.success(`已恢复 ${label}`)
    }
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '撤销失败，请到回收站恢复')
  }
}

async function toggleEnabled(rule) {
  if (isDraft(rule)) {
    rule.enabled = false
    ElMessage.warning('未确认草稿不能直接启用，请打开“确认/编辑”填写返回值')
    return
  }
  if (rule.annotationState === 'ORPHANED' && rule.enabled) {
    rule.enabled = false
    ElMessage.warning('注解已从代码移除，孤立规则不能启用')
    return
  }
  const next = rule.enabled
  try {
    await updateMethodRule(rule.id, payloadFromRule(rule, {
      enabled: next,
      confirmAnnotation: Boolean(isAnnotation(rule) && rule.annotationConfirmed)
    }))
    if (next) {
      ElMessage.success('规则已启用')
    } else {
      notifyDisabled(rule)
    }
    await loadRules()
  } catch (error) {
    rule.enabled = !next
    ElMessage.error(error.response?.data?.message || '切换启用状态失败')
  }
}

function onSelectionChange(rows) {
  selectedRules.value = rows
}

async function batchSetEnabled(enabled) {
  if (!selectedRules.value.length) return
  await ElMessageBox.confirm(
    `确定${enabled ? '启用' : '停用'}选中的 ${selectedRules.value.length} 条规则吗？未确认草稿会被跳过。`,
    '批量操作',
    { type: 'warning' }
  )
  let skipped = 0
  for (const rule of selectedRules.value) {
    if (isDraft(rule) || rule.annotationState === 'ORPHANED') {
      skipped += 1
      continue
    }
    if (rule.enabled === enabled) continue
    try {
      await updateMethodRule(rule.id, payloadFromRule(rule, {
        enabled,
        confirmAnnotation: Boolean(isAnnotation(rule) && rule.annotationConfirmed)
      }))
    } catch (error) {
      skipped += 1
    }
  }
  await Promise.all([loadRules(), loadAgents()])
  ElMessage.success(skipped ? `批量操作完成，跳过 ${skipped} 条不可操作规则` : '批量操作完成')
}

async function batchDelete() {
  if (!selectedRules.value.length) return
  await ElMessageBox.confirm(
    `确定删除选中的 ${selectedRules.value.length} 条方法规则吗？删除后需探针重新扫描注解才能恢复。`,
    '批量删除',
    { type: 'warning' }
  )
  for (const rule of selectedRules.value) {
    await deleteMethodRule(rule.id)
  }
  await Promise.all([loadRules(), loadAgents()])
  ElMessage.success('已批量删除')
}
</script>

<template>
  <div class="page">
    <PageHeader
      title="方法 Mock"
      :subtitle="project
        ? `Java Agent 按类名 + 方法名 + 参数匹配 · ${hasAgents ? (onlineAgents.length ? `${onlineAgents.length} 个探针在线` : '探针离线') : '当前环境未接入探针'}`
        : '通过 Java Agent 拦截方法调用并返回固定结果'"
    >
      <template #actions>
        <el-button v-if="returnTo" @click="router.push(returnTo)">返回来源</el-button>
        <el-button type="primary" :disabled="!project || isProduction" @click="openCreate">新建规则</el-button>
      </template>
    </PageHeader>

    <ProductionMockAlert :environment="currentEnvironment" />

    <EmptyState
      v-if="!project"
      title="还没有可用的项目"
      description="先创建项目与环境，再配置文件方法 Mock 规则。"
    >
      <template #actions>
        <el-button type="primary" @click="router.push('/projects')">前往项目与成员</el-button>
      </template>
    </EmptyState>

    <div v-else class="data-panel">
      <div class="panel-toolbar">
      <TableToolbar dense>
        <template #left>
          <el-input
            v-model="searchKeyword"
            placeholder="搜索类 / 方法 / 匹配值"
            clearable
            style="width: 240px"
          />
          <template v-if="selectedRules.length">
            <span class="muted">已选 {{ selectedRules.length }} 条</span>
            <el-button size="small" :disabled="isProduction" @click="batchSetEnabled(true)">批量启用</el-button>
            <el-button size="small" @click="batchSetEnabled(false)">批量停用</el-button>
            <el-button size="small" type="danger" plain @click="batchDelete">批量删除</el-button>
          </template>
        </template>
        <template #right>
          <el-popover placement="bottom-end" :width="180" trigger="click">
            <template #reference>
              <el-button size="small">列设置</el-button>
            </template>
            <div class="column-setting">
              <div class="column-setting-title">显示低频列</div>
              <el-checkbox v-model="extraColumns.env">环境</el-checkbox>
              <el-checkbox v-model="extraColumns.owner">创建人</el-checkbox>
              <el-checkbox v-model="extraColumns.expiry">有效期至</el-checkbox>
              <el-checkbox v-model="extraColumns.argMatch">参数匹配</el-checkbox>
              <el-checkbox v-model="extraColumns.returnJson">返回 JSON</el-checkbox>
              <el-checkbox v-model="extraColumns.priority">优先级</el-checkbox>
            </div>
          </el-popover>
          <el-button size="small" @click="Promise.all([loadRules(), loadAgents()])">刷新</el-button>
        </template>
      </TableToolbar>
      </div>

      <div v-if="loadError" class="panel-body">
        <ErrorState title="方法规则加载失败" :message="loadError" @retry="loadRules" />
      </div>

      <el-table
        v-else
        :data="filteredRules"
        v-loading="loading"
        @selection-change="onSelectionChange"
      >
        <el-table-column type="selection" width="44" fixed="left" />
        <el-table-column label="类 / 方法" min-width="280" fixed="left">
          <template #default="{ row }">
            <div class="rule-main">
              <span class="mono">{{ row.className }}</span>
              <StatusTag v-if="isAnnotation(row)" status="warning" label="注解" />
              <StatusTag v-if="row.targetIps || row.targetAgentIds" status="success" label="定向" />
            </div>
            <div class="mono muted">
              #{{ row.methodName }}<template v-if="row.paramTypes">({{ row.paramTypes }})</template>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="190">
          <template #default="{ row }">
            <template v-if="!row.enabled && !isAnnotation(row)">
              <StatusTag status="disabled" label="停用" />
            </template>
            <el-tooltip v-else :content="validationDescriptor(row).detail" placement="top">
              <StatusTag
                :status="validationDescriptor(row).type"
                :label="validationDescriptor(row).label"
              />
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column v-if="extraColumns.env" label="环境" width="130">
          <template #default="{ row }">
            <span class="mono muted">{{ envCode(row.environmentId) }}</span>
          </template>
        </el-table-column>
        <el-table-column v-if="extraColumns.owner" label="创建人" width="100">
          <template #default="{ row }">
            <span v-if="row.createdBy">{{ actorLabel(row.createdBy) }}</span>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column v-if="extraColumns.expiry" label="有效期至" width="170">
          <template #default="{ row }">
            <span v-if="row.expiresAt" class="mono">{{ formatExpiry(row.expiresAt) }}</span>
            <el-tag v-else size="small" type="success">永久</el-tag>
          </template>
        </el-table-column>
        <el-table-column v-if="extraColumns.argMatch" label="参数匹配" width="180">
          <template #default="{ row }">
            <el-tag size="small" :type="row.argMatchType === 'NONE' ? 'info' : 'warning'">{{ row.argMatchType }}</el-tag>
            <span v-if="row.argMatchValue" class="mono match-value">{{ row.argMatchValue }}</span>
          </template>
        </el-table-column>
        <el-table-column v-if="extraColumns.returnJson" label="返回 JSON" min-width="240">
          <template #default="{ row }">
            <span class="mono return-preview">{{ row.returnJson }}</span>
          </template>
        </el-table-column>
        <el-table-column v-if="extraColumns.priority" prop="priority" label="优先级" width="80" />
        <el-table-column label="操作" width="160" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openEdit(row)">
              {{ isAnnotation(row) ? '确认/编辑' : '编辑' }}
            </el-button>
            <el-dropdown trigger="click" @command="(command) => onRowCommand(command, row)">
              <el-button link type="primary" size="small">更多</el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item v-if="row.enabled" command="disable">停用</el-dropdown-item>
                  <el-dropdown-item command="history">版本</el-dropdown-item>
                  <el-dropdown-item command="delete" divided>删除</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </template>
        </el-table-column>
        <template #empty>
          <EmptyState
            plain
            :title="rules.length ? '没有匹配的规则' : '还没有方法 Mock 规则'"
            :description="rules.length
              ? '换个关键词，或清空搜索查看当前环境的全部规则。'
              : '新建规则后由在线探针校验类与方法；未接入探针时标记为未接入，不会停在待验证。'"
          >
            <template #actions>
              <el-button v-if="!rules.length" type="primary" :disabled="isProduction" @click="openCreate">新建规则</el-button>
              <el-button v-else @click="searchKeyword = ''">清除搜索</el-button>
            </template>
          </EmptyState>
        </template>
      </el-table>
    </div>

    <DrawerForm
      v-model="dialogVisible"
      :title="editorTitle"
      :subtitle="editorSubtitle"
      :tabs="editorTabs"
      :active-tab="activeTab"
      @update:active-tab="activeTab = $event"
    >
      <div v-show="activeTab === 'basic'" class="tab-panel">
      <el-alert
        v-if="editingValidation"
        :type="editingValidation.type"
        :closable="false"
        style="margin-bottom: 14px"
      >
        <template #title>
          校验状态：{{ editingValidation.label }}
          <span v-if="editingValidation.code" class="mono">（{{ editingValidation.code }}）</span>
        </template>
        <div>{{ editingValidation.detail }}</div>
        <div v-if="editingRule?.validatedAt" class="muted">
          最后上报：{{ formatTime(editingRule.validatedAt) }}
        </div>
        <div v-if="editingRule" class="muted mono">
          规则 #{{ editingRule.id }} · {{ editingRule.className }}#{{ editingRule.methodName }}
        </div>
        <div v-if="editingRule?.source === 'ANNOTATION'" class="muted mono">
          来源：@Mock · 探针：{{ editingRule.agentId || '-' }}
        </div>
        <div v-if="editingRule?.methodSignature" class="muted mono">
          签名：{{ editingRule.methodSignature }}
        </div>
      </el-alert>
      <el-alert
        v-else
        type="info"
        :closable="false"
        title="新建后等待探针校验；环境未接入探针时显示“未接入探针”，不会一直停在“待验证”。保存只做格式校验，在线探针刷新规则后回填校验结果。"
        style="margin-bottom: 14px"
      />
      <div class="toolbar" style="margin-bottom: 12px">
        <el-select
          v-model="templateId"
          clearable
          placeholder="从模板填充"
          style="width: 220px"
          :disabled="editingRule?.source === 'ANNOTATION'"
          @change="applyTemplate"
        >
          <el-option v-for="template in methodTemplates" :key="template.id" :label="template.name" :value="template.id" />
        </el-select>
        <el-button
          size="small"
          :loading="templateSaving"
          :disabled="editingRule?.source === 'ANNOTATION'"
          @click="saveAsTemplate"
        >
          存为模板
        </el-button>
        <el-button size="small" @click="templateManagerVisible = true">
          管理模板（{{ methodTemplates.length }}）
        </el-button>
        <span class="muted">模板为项目共享，不包含环境与有效期</span>
      </div>
      <el-form label-position="top" @submit.prevent>
        <el-form-item label="环境" required :error="errors.environmentId">
          <el-select v-model="form.environmentId" placeholder="选择环境" style="width: 100%"
                     :disabled="editingRule?.source === 'ANNOTATION'"
                     @change="errors.environmentId = ''">
            <el-option
              v-for="environment in environments"
              :key="environment.id"
              :label="`${environment.name} (${environment.code})`"
              :value="environment.id"
            />
          </el-select>
          <div class="field-hint muted">探针只加载其 environment 参数对应环境的规则；未传时使用默认环境。</div>
        </el-form-item>
        <el-form-item label="类名" required :error="errors.className">
          <el-input
            ref="classInputRef"
            v-model="form.className"
            placeholder="com.example.demo.UserService"
            :disabled="editingRule?.source === 'ANNOTATION'"
            @input="errors.className = ''"
          />
        </el-form-item>
        <el-form-item label="方法名" required :error="errors.methodName">
          <el-input
            ref="methodInputRef"
            v-model="form.methodName"
            placeholder="getUser"
            :disabled="editingRule?.source === 'ANNOTATION'"
            @input="errors.methodName = ''"
          />
          <div v-if="editingRule?.source === 'ANNOTATION'" class="field-hint muted">
            类名/方法名/重载参数由注解与扫描结果决定，不能在平台修改。
          </div>
          <div v-else class="field-hint muted">同一方法的所有重载都会被拦截，再按参数匹配筛选。新增类名后需重启被测应用。</div>
        </el-form-item>
        <el-row :gutter="12">
          <el-col :span="10">
            <el-form-item label="参数匹配">
              <el-select v-model="form.argMatchType" style="width: 100%"
                         :disabled="editingRule?.source === 'ANNOTATION'">
                <el-option label="不限制" value="NONE" />
                <el-option label="等于" value="EQUALS" />
                <el-option label="包含" value="CONTAINS" />
                <el-option label="正则" value="REGEX" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="14">
            <el-form-item label="匹配值" :error="errors.argMatchValue">
              <el-input
                v-model="form.argMatchValue"
                :disabled="form.argMatchType === 'NONE' || editingRule?.source === 'ANNOTATION'"
                placeholder="单个参数比较其字符串值，多参数比较 JSON 数组"
                @input="errors.argMatchValue = ''"
              />
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="目标 IP / CIDR" :error="errors.targetIps || ipSpecError(form.targetIps)">
              <el-input
                v-model="form.targetIps"
                class="mono"
                placeholder="留空=不限，如 127.0.0.2、10.0.0.0/8"
                @input="errors.targetIps = ''"
              />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="目标 agentId">
              <el-input
                v-model="form.targetAgentIds"
                class="mono"
                placeholder="留空=环境内全部，多个用逗号分隔"
              />
            </el-form-item>
          </el-col>
        </el-row>
        <div class="field-hint muted" style="margin: -6px 0 12px">
          定向条件按探针 TCP 来源地址与服务端记录的逻辑 agentId 过滤；同一优先级时定向规则优先下发。
        </div>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="优先级">
              <el-input-number v-model="form.priority" :min="-9999" :max="9999" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="启用">
              <el-switch v-model="form.enabled"
                         :disabled="(isProduction && !form.enabled) || editingRule?.annotationState === 'ORPHANED' || (editingRule && isDraft(editingRule))" />
              <div v-if="isProduction" class="muted">生产环境只能停用，不能启用</div>
              <div v-else-if="editingRule?.annotationState === 'ORPHANED'" class="muted">孤立规则不能启用</div>
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="有效期">
          <el-select v-model="expiryMode" style="width: 100%">
            <el-option
              v-for="option in (editingId ? EXPIRY_OPTIONS_WITH_KEEP : EXPIRY_OPTIONS)"
              :key="option.value"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
        </el-form-item>
      </el-form>
      </div>

      <div v-show="activeTab === 'content'" class="tab-panel">
        <el-form label-position="top" @submit.prevent>
          <el-form-item label="返回 JSON" required :error="errors.returnJson">
            <el-input
              v-model="form.returnJson"
              type="textarea"
              :rows="12"
              class="mono"
              @input="errors.returnJson = ''"
            />
            <div class="field-hint muted">探针用 Jackson 转为方法返回类型；返回字符串时必须带双引号，例如 "Hello"。</div>
            <el-alert
              v-if="editingRule && isDraft(editingRule)"
              type="warning"
              :closable="false"
              style="margin-top: 8px"
              title="这是未确认草稿：当前值可能是按返回类型生成的占位值，不能直接启用。请填写业务返回值后点击“确认并启用”。"
            />
          </el-form-item>
          <el-alert
            type="info"
            :closable="false"
            title="方法规则停用或到期后，探针会放行真实方法；没有规则时同样调用真实方法。删除后进入回收站保留 30 天。"
          />
        </el-form>
      </div>

      <template #footer>
        <template v-if="editingRule?.source === 'ANNOTATION' && isDraft(editingRule) && editingRule.annotationState !== 'ORPHANED'">
          <el-button @click="dialogVisible = false">取消</el-button>
          <el-button @click="save(false)">保存草稿</el-button>
          <el-button type="primary" :disabled="isProduction" @click="save(true)">确认并启用</el-button>
        </template>
        <template v-else>
          <el-button @click="dialogVisible = false">取消</el-button>
          <el-button type="primary" @click="save(false)">保存</el-button>
        </template>
      </template>
    </DrawerForm>

    <RuleTemplateManager
      v-model="templateManagerVisible"
      :project-id="store.currentId"
      :templates="methodTemplates"
      resource-type="METHOD"
      title="方法规则模板"
      hint="模板保存类名、方法名、参数匹配、返回 JSON 与优先级；应用后仍需选择环境并保存。每次修改都会保留历史版本，可导出/导入模板包。"
      @apply="(row) => { templateId = row.id; applyTemplate(row.id) }"
      @delete="removeTemplate"
      @changed="loadTemplates"
    />

    <el-dialog v-model="conflictVisible" title="与已有规则冲突" width="640px">
      <el-alert
        type="warning"
        :closable="false"
        title="同一环境下已有他人创建的相同类 + 方法 + 参数匹配规则。请先确认对方规则，再决定是否仍然创建。"
        style="margin-bottom: 12px"
      />
      <el-table :data="conflicts" border size="small">
        <el-table-column label="规则" min-width="150">
          <template #default="{ row }">#{{ row.ruleId }} {{ row.ruleName || '' }}</template>
        </el-table-column>
        <el-table-column label="创建人" width="110">
          <template #default="{ row }">{{ actorLabel(row.owner) }}</template>
        </el-table-column>
        <el-table-column label="方法" min-width="220">
          <template #default="{ row }"><span class="mono">{{ row.className }}#{{ row.methodName }}</span></template>
        </el-table-column>
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag size="small" :type="row.enabled ? 'success' : 'info'">{{ row.enabled ? '启用' : '停用' }}</el-tag>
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
        <el-button type="warning" @click="confirmForceSave">仍然创建</el-button>
      </template>
    </el-dialog>

    <RuleHistoryDrawer
      v-if="historyRule"
      v-model="historyVisible"
      :project-id="store.currentId"
      resource-type="METHOD"
      :rule-id="historyRule.id"
      :rule-label="`${historyRule.className}#${historyRule.methodName}`"
      @rolled-back="onRolledBack"
    />
  </div>
</template>

<style scoped>
.rule-main {
  display: flex;
  align-items: center;
  gap: var(--mp-space-2);
  min-width: 0;
}

.match-value {
  margin-left: var(--mp-space-1);
  display: inline-block;
  max-width: 100px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  vertical-align: bottom;
}

.return-preview {
  display: block;
  max-height: 40px;
  overflow: hidden;
}

.column-setting {
  display: flex;
  flex-direction: column;
  gap: var(--mp-space-1);
}

.column-setting-title {
  margin-bottom: var(--mp-space-1);
  font-size: var(--mp-font-xs);
  color: var(--mp-text-secondary);
}

.tab-panel {
  max-width: 100%;
}

.field-hint {
  margin-top: var(--mp-space-1);
  line-height: var(--mp-line-xs);
}
</style>
