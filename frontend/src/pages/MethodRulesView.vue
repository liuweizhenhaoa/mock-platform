<script setup>
import { computed, onUnmounted, reactive, ref, watch } from 'vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox, ElNotification } from '../element'
import { useProjectStore } from '../store/project'
import {
  cloneMethodRule,
  createMethodRule,
  deleteMethodRule,
  evaluateMethodRule,
  listMethodRules,
  updateMethodRule
} from '../api/methodRules'
import { restoreRecycleItem } from '../api/collaboration'
import { createRuleTemplate, deleteRuleTemplate, listRuleTemplates } from '../api/templates'
import { listAgents, listEnvironments } from '../api/projects'
import { getLog } from '../api/logs'
import { EXPIRY_OPTIONS, EXPIRY_OPTIONS_WITH_KEEP, expiryPayload, formatExpiry } from '../utils/expiry'
import { registerDraftGuard } from '../utils/draftGuard'
import { agentCommand } from '../utils/endpoint'
import { actorLabel } from '../utils/actor'
import { confirmAction, promptAction } from '../utils/confirm'
import RuleHistoryDrawer from '../components/RuleHistoryDrawer.vue'
import RuleTemplateManager from '../components/RuleTemplateManager.vue'
import PageHeader from '../components/ui/PageHeader.vue'
import PtBadge from '../components/ui/PtBadge.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import StatusTag from '../components/ui/StatusTag.vue'
import DrawerForm from '../components/ui/DrawerForm.vue'
import ProductionMockAlert from '../components/ui/ProductionMockAlert.vue'
import PtIcon from '../components/ui/PtIcon.vue'
import { useListSelection } from '../composables/useListSelection'
import { useJsonFormat } from '../composables/useJsonFormat'
import { formatDateTime } from '../utils/time'
import { envSwitchTarget } from '../utils/envRoute'
import { describeReplayRow } from '../utils/logReplay'
import { evaluateEnvironmentOrder, evaluatePrefill } from '../utils/methodEvaluate'

const store = useProjectStore()
const route = useRoute()
const router = useRouter()
const rules = ref([])
const agents = ref([])
const environments = ref([])
const loading = ref(false)
const dialogVisible = ref(false)
const editingId = ref(null)
const initialSearchKeyword = Array.isArray(route.query.q) ? route.query.q[0] : route.query.q
const searchKeyword = ref(typeof initialSearchKeyword === 'string' ? initialSearchKeyword : '')
const selectedRules = ref([])
const expiryMode = ref('24h')
const conflicts = ref([])
const conflictVisible = ref(false)
const pendingSave = ref(null)
const historyVisible = ref(false)
const historyRule = ref(null)
const cloneVisible = ref(false)
const cloneLoading = ref(false)
const cloneSource = ref(null)
const templates = ref([])
const templateId = ref(null)
const templateSaving = ref(false)

// —— 试推演（R16）：把一次「假想调用」按当前环境已保存规则跑一遍，不需要已有日志 ——
const evaluateVisible = ref(false)
const evaluateLoading = ref(false)
const evaluateResult = ref(null)
const evaluateHint = ref('')
const evaluateForm = reactive({ className: '', methodName: '', args: '[]', environment: '' })
const evaluateView = computed(() => (evaluateResult.value ? describeReplayRow(evaluateResult.value) : null))
const evaluateEnvs = computed(() => evaluateEnvironmentOrder(environments.value, evaluateForm.environment))
const EVALUATE_TONES = { success: 'ok', warning: 'warn', danger: 'danger', info: 'neutral' }

function openEvaluate(rule) {
  if (!rule?.id) return
  const prefill = evaluatePrefill(rule)
  Object.assign(evaluateForm, {
    className: rule.className || '',
    methodName: rule.methodName || '',
    args: prefill.args,
    environment: envCode(rule.environmentId) || ''
  })
  evaluateHint.value = prefill.hint
  evaluateResult.value = null
  evaluateVisible.value = true
}

async function runEvaluate() {
  if (!store.currentId) return
  evaluateLoading.value = true
  try {
    const { data } = await evaluateMethodRule(store.currentId, {
      className: evaluateForm.className,
      methodName: evaluateForm.methodName,
      args: evaluateForm.args,
      environment: evaluateForm.environment || undefined
    })
    evaluateResult.value = data
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '试推演没有完成，请稍后重试')
  } finally {
    evaluateLoading.value = false
  }
}
const templateManagerVisible = ref(false)
const advancedOpen = ref([])
const savedBanner = ref(null)
const loadError = ref('')
const signatureError = ref('')
const saveFailure = ref('')
const errors = reactive({
  className: '',
  methodName: '',
  environmentId: '',
  argMatchValue: '',
  targetIps: '',
  returnJson: ''
})

const editorSnapshot = ref('')
const editorFormRef = ref(null)
let liveTimer = null
let searchTimer = null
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

const jsonFormat = useJsonFormat()
const returnJsonJson = jsonFormat.bind(
  () => form.returnJson,
  (text) => { form.returnJson = text },
  '返回 JSON'
)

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

const hasSearchKeyword = computed(() => Boolean(searchKeyword.value.trim()))
const emptyEnvironmentSuggestion = computed(() => {
  const currentId = store.currentEnvironmentId
  if (!currentId || loading.value) return null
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
const emptyListTitle = computed(() => {
  if (hasSearchKeyword.value) return '没有匹配的规则'
  if (rules.value.length) return '当前环境没有方法规则'
  return '还没有方法 Mock 规则'
})
const emptyListDescription = computed(() => {
  if (hasSearchKeyword.value) return '换个关键词，或清空搜索查看当前环境的全部规则。'
  if (rules.value.length) {
    return `其他环境有 ${rules.value.length} 条规则，切换顶部环境后查看。`
  }
  return '新建规则后由在线探针校验类与方法；未接入探针时标记为未接入，不会停在待验证。'
})
function switchToSuggestedEnvironment() {
  const suggestion = emptyEnvironmentSuggestion.value
  if (!suggestion || !project.value) return
  store.selectEnvironment(suggestion.environment.id)
  // The store only remembers the choice; rewrite the shareable URL so a refresh does not fall
  // back to the environment encoded in the address bar.
  const target = envSwitchTarget(route, project.value.code, suggestion.environment.code)
  if (target) router.replace(target).catch(() => {})
  ElMessage.success(`已切到 ${suggestion.environment.name}（${suggestion.environment.code}）`)
}

const selection = useListSelection({
  items: filteredRules,
  getId: (rule) => rule.id,
  param: 'id',
  fallback: false,
  onSelect: (rule) => openEdit(rule),
  onClear: () => {
    editingId.value = null
    dialogVisible.value = false
  }
})
const inlineEditor = computed(() => Boolean(editingId.value) && dialogVisible.value)
const editorDirty = computed(() => {
  if (!dialogVisible.value || !editorSnapshot.value) return false
  return JSON.stringify({
    ...form,
    expiryMode: expiryMode.value,
    templateId: templateId.value
  }) !== editorSnapshot.value
})

async function confirmDiscard(
  message = '当前方法规则有未保存的修改，离开后将丢失这些内容。'
) {
  if (!editorDirty.value) return true
  try {
    await ElMessageBox.confirm(message, '未保存的修改', {
      type: 'warning',
      confirmButtonText: '放弃修改',
      cancelButtonText: '继续编辑'
    })
    return true
  } catch (error) {
    return false
  }
}

function handleBeforeUnload(event) {
  if (!editorDirty.value) return
  event.preventDefault()
  event.returnValue = ''
}

if (typeof window !== 'undefined') {
  window.addEventListener('beforeunload', handleBeforeUnload)
}

onBeforeRouteLeave(async () => confirmDiscard())
const allVisibleSelected = computed(() =>
  filteredRules.value.length > 0
  && filteredRules.value.every((rule) => isRuleSelected(rule))
)
const someVisibleSelected = computed(() =>
  filteredRules.value.some((rule) => isRuleSelected(rule))
)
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

const isDraftAnnotation = computed(() =>
  Boolean(editingRule.value && isDraft(editingRule.value) && editingRule.value.annotationState !== 'ORPHANED')
)

const argMatchSummary = computed(() => {
  if (form.argMatchType === 'NONE') return '不限制参数：同一方法的所有重载调用都会命中'
  const label = { EQUALS: '等于', CONTAINS: '包含', REGEX: '正则' }[form.argMatchType] || form.argMatchType
  return `${label} ${form.argMatchValue ? `“${form.argMatchValue}”` : '（尚未填写匹配值）'}`
})

const returnPreview = computed(() => {
  const raw = (form.returnJson || '').trim()
  if (!raw) {
    return { invalid: true, label: '待填写', error: '返回内容不能为空', text: '' }
  }
  try {
    const value = JSON.parse(raw)
    const kind = Array.isArray(value)
      ? '数组'
      : value === null
        ? 'null'
        : ({ object: '对象', string: '字符串', number: '数字', boolean: '布尔' }[typeof value] || 'JSON')
    return {
      invalid: false,
      label: kind,
      text: JSON.stringify(value, null, 2),
      bytes: new TextEncoder().encode(raw).length
    }
  } catch (error) {
    return { invalid: true, label: 'JSON 语法错误', error: error.message, text: raw }
  }
})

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
  return value ? formatDateTime(value) : '-'
}

function clearLiveTimer() {
  if (liveTimer) {
    clearInterval(liveTimer)
    liveTimer = null
  }
}

onUnmounted(() => {
  clearLiveTimer()
  if (searchTimer) {
    clearTimeout(searchTimer)
    searchTimer = null
  }
  if (typeof window !== 'undefined') {
    window.removeEventListener('beforeunload', handleBeforeUnload)
  }
})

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

function routeSearchKeyword() {
  const raw = Array.isArray(route.query.q) ? route.query.q[0] : route.query.q
  return typeof raw === 'string' ? raw : ''
}

function commitSearchToUrl() {
  if (searchTimer) {
    clearTimeout(searchTimer)
    searchTimer = null
  }
  const keyword = searchKeyword.value.trim()
  if (keyword === routeSearchKeyword()) return
  const query = { ...route.query }
  if (keyword) query.q = keyword
  else delete query.q
  router.replace({ query, hash: route.hash }).catch(() => {})
}

function scheduleSearchCommit() {
  if (searchTimer) clearTimeout(searchTimer)
  searchTimer = setTimeout(() => {
    searchTimer = null
    commitSearchToUrl()
  }, 300)
}

watch(searchKeyword, (value) => {
  if (value.trim() === routeSearchKeyword()) return
  scheduleSearchCommit()
})

watch(
  () => route.query.q,
  () => {
    const next = routeSearchKeyword()
    if (next !== searchKeyword.value.trim()) searchKeyword.value = next
  }
)

watch(dialogVisible, (visible) => {
  if (!visible && editingId.value) {
    editingId.value = null
    selection.clear({ notify: false })
  }
})

watch(
  () => route.query.fromLogId,
  (value) => {
    const id = Number(value)
    if (id) openFromLog(id)
    else handledFromLogId = null
  }
)

async function openDeepLink() {
  if (route.query.new === '1') {
    if (handlingNewQuery) return
    handlingNewQuery = true
    try {
      const opened = await openCreate()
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
      await router.replace({ query }).catch(() => {})
    } finally {
      handlingNewQuery = false
    }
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
  if (rule) revealRule(rule, { history: 'replace' })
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
  if (!(await openCreate())) {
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
  const value = await promptAction(
    '保存当前方法规则为项目模板，环境与有效期不会写入模板。',
    '存为模板',
    {
      inputValue: form.methodName || '常用方法规则',
      inputPattern: /\S+/,
      inputErrorMessage: '请填写模板名称',
      confirmButtonText: '保存模板'
    }
  )
  if (value === null) return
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

function envName(id) {
  return environments.value.find((environment) => environment.id === id)?.name || '-'
}

function envCode(id) {
  return environments.value.find((environment) => environment.id === id)?.code || ''
}

function takeEditorSnapshot() {
  editorSnapshot.value = JSON.stringify({
    ...form,
    expiryMode: expiryMode.value,
    templateId: templateId.value
  })
}

function revealRule(rule, { history = 'push', force = false } = {}) {
  if (!rule) return
  const changed = String(selection.selectedId.value) !== String(rule.id)
  if (changed || force) {
    selection.select(rule, { history })
  } else {
    openEdit(rule)
  }
}

async function chooseRule(rule) {
  if (!rule || rule.id === editingId.value) return
  if (!(await confirmDiscard('当前修改尚未保存，切换规则会放弃修改。'))) return
  selection.select(rule)
}

function closeDetail() {
  if (inlineEditor.value) {
    editorFormRef.value?.requestClose?.()
    return
  }
  selection.clear()
}

function cancelEditor() {
  editorFormRef.value?.requestClose?.()
}

function handleKeydown(event) {
  if (event.key === 'Escape' && inlineEditor.value) {
    event.preventDefault()
    closeDetail()
    return
  }
  if (inlineEditor.value && (event.key === 'ArrowUp' || event.key === 'ArrowDown') && editorDirty.value) {
    return
  }
  if (dialogVisible.value && !editingId.value) return
  selection.onKeydown(event)
}

async function openCreate() {
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止创建 Mock 规则')
    return false
  }
  if (!(await confirmDiscard('当前方法规则有未保存的修改，新建规则将放弃这些内容。'))) {
    return false
  }
  selection.clear()
  editingId.value = null
  Object.assign(form, {
    className: '',
    methodName: '',
    argMatchType: 'NONE',
    argMatchValue: '',
    returnJson: '{\n  "id": "1",\n  "name": "Mocked Alice"\n}',
    targetIps: '',
    targetAgentIds: '',
    priority: 0,
    enabled: true,
    environmentId: store.currentEnvironmentId ?? environments.value[0]?.id ?? null
  })
  expiryMode.value = 'permanent'
  templateId.value = null
  clearErrors()
  dialogVisible.value = true
  takeEditorSnapshot()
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
  clearErrors()
  dialogVisible.value = true
  takeEditorSnapshot()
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
  signatureError.value = ''
  saveFailure.value = ''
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
    ElMessage.warning(basicError || errors.returnJson)
    return false
  }
  return true
}

async function save(confirmAnnotation = false, force = false, options = {}) {
  const fromGuard = options.fromGuard === true
  if (isProduction.value && (confirmAnnotation || form.enabled)) {
    ElMessage.warning('生产环境禁止启用 Mock 规则，请先关闭“启用”再保存')
    return false
  }
  saveFailure.value = ''
  if (!(await validate())) return false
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
  let savedRuleId = editingId.value
  const wasNew = !editingId.value
  const previousExpiresAt = editingRule.value?.expiresAt || null
  try {
    if (editingId.value) {
      await updateMethodRule(editingId.value, payload, force)
    } else {
      const { data } = await createMethodRule(store.currentId, payload, force)
      savedRuleId = data?.id ?? null
    }
  } catch (error) {
    if (error.response?.status === 409) {
      conflicts.value = error.response.data?.conflicts || []
      pendingSave.value = { confirmAnnotation }
      conflictVisible.value = true
      return false
    }
    saveFailure.value = error.response?.data?.message || '保存失败'
    ElMessage.error(saveFailure.value)
    return false
  }
  saveFailure.value = ''
  dialogVisible.value = false
  editingId.value = null
  selection.clear({ notify: false })
  await Promise.all([loadRules(), loadAgents()])
  if (!fromGuard && form.environmentId && form.environmentId !== store.currentEnvironmentId) {
    const targetEnvironment = environments.value.find((item) => item.id === form.environmentId)
    store.selectEnvironment(form.environmentId)
    if (targetEnvironment && route.meta.scoped && route.params.envCode !== targetEnvironment.code) {
      // Keep the address bar in sync with the environment the rule was actually saved into.
      router.replace({
        name: route.name,
        params: { ...route.params, envCode: targetEnvironment.code },
        query: route.query,
        hash: route.hash
      })
    }
  }
  const confirmed = Boolean(confirmAnnotation || wasNew)
  const online = onlineAgents.value.length
  savedBanner.value = {
    id: savedRuleId,
    className: form.className,
    methodName: form.methodName,
    environmentName: envName(form.environmentId),
    environmentCode: envCode(form.environmentId),
    enabled,
    argSummary: argMatchSummary.value,
    expiresAt: expiryMode.value === 'keep'
      ? previousExpiresAt
      : expiryPayload(expiryMode.value).expiresAt || null,
    title: !enabled
      ? '方法规则已保存（停用）'
      : online
        ? '方法规则已保存并生效'
        : '方法规则已保存，等待探针接入',
    note: !enabled
      ? '停用规则不参与命中'
      : online
        ? `${online} 个探针在线，下一次方法调用即生效`
        : '接入探针后自动加载'
  }
  const savedRule = savedRuleId ? rules.value.find((rule) => rule.id === savedRuleId) : null
  if (savedRule) {
    selection.select(savedRule, { history: 'replace' })
  }
  ElMessage.success(confirmAnnotation ? '已确认并启用' : (enabled ? '已保存并生效' : '已保存，规则处于停用状态'))
  return true
}

const unregisterDraftGuard = registerDraftGuard({
  isDirty: () => editorDirty.value,
  save: () => save(false, false, { fromGuard: true }),
  discard: () => {
    selection.clear({ notify: false })
    editingId.value = null
    dialogVisible.value = false
    takeEditorSnapshot()
  }
})
onUnmounted(unregisterDraftGuard)

function goLogs() {
  router.push({
    path: route.meta.scoped
      ? `/p/${route.params.projectCode}/e/${route.params.envCode}/logs`
      : '/logs',
    query: { type: 'METHOD', returnTo: route.path }
  })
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
    revealRule(rule, { history: 'replace' })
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
  if (command === 'evaluate') openEvaluate(rule)
  else if (command === 'disable') disable(rule)
  else if (command === 'history') openHistory(rule)
  else if (command === 'clone') cloneRule(rule)
  else if (command === 'delete') remove(rule)
}

function cloneRule(rule) {
  if (!rule?.id) return
  cloneSource.value = rule
  cloneVisible.value = true
}

async function submitClone(enable = false) {
  const source = cloneSource.value
  if (!source?.id) return
  cloneLoading.value = true
  try {
    const { data } = await cloneMethodRule(source.id, {
      enabled: enable && !isProduction.value
    })
    cloneVisible.value = false
    await Promise.all([loadRules(), loadAgents()])
    const created = rules.value.find((item) => item.id === data.id)
    if (created) openEdit(created)
    ElMessage.success(data.enabled
      ? `已复制并启用 ${data.className}#${data.methodName}`
      : `已复制为停用规则 ${data.className}#${data.methodName}`)
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '复制规则失败')
  } finally {
    cloneLoading.value = false
  }
}

async function disable(rule) {
  await updateMethodRule(rule.id, payloadFromRule(rule, { enabled: false }))
  await Promise.all([loadRules(), loadAgents()])
  if (editingId.value === rule.id) {
    const refreshed = rules.value.find((item) => item.id === rule.id)
    if (refreshed) openEdit(refreshed)
  }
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
  if (!(await confirmAction(
    `确定删除方法规则 ${rule.className}#${rule.methodName} 吗？删除后进入回收站保留 30 天。`,
    '删除规则',
    { type: 'warning' }
  ))) return
  const wasEditing = editingId.value === rule.id
  if (wasEditing) {
    editingId.value = null
    dialogVisible.value = false
    selection.clear({ notify: false })
  }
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

function isRuleSelected(rule) {
  return selectedRules.value.some((item) => item.id === rule.id)
}

function toggleRuleSelection(rule, checked) {
  if (checked) {
    if (!isRuleSelected(rule)) selectedRules.value = [...selectedRules.value, rule]
  } else {
    selectedRules.value = selectedRules.value.filter((item) => item.id !== rule.id)
  }
}

function toggleSelectAll(checked) {
  if (checked) {
    selectedRules.value = [...filteredRules.value]
  } else {
    selectedRules.value = []
  }
}

async function batchSetEnabled(enabled) {
  if (!selectedRules.value.length) return
  if (!(await confirmAction(
    `确定${enabled ? '启用' : '停用'}选中的 ${selectedRules.value.length} 条规则吗？未确认草稿会被跳过。`,
    '批量操作',
    { type: 'warning' }
  ))) return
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
  if (!(await confirmAction(
    `确定删除选中的 ${selectedRules.value.length} 条方法规则吗？删除后需探针重新扫描注解才能恢复。`,
    '批量删除',
    { type: 'warning' }
  ))) return
  const editingDeleted = selectedRules.value.some((rule) => rule.id === editingId.value)
  for (const rule of selectedRules.value) {
    await deleteMethodRule(rule.id)
  }
  selectedRules.value = []
  if (editingDeleted) {
    editingId.value = null
    dialogVisible.value = false
    selection.clear({ notify: false })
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
        <el-button title="打开调用日志，并选中一条记录带入规则编辑器" @click="goLogs">从调用日志生成规则</el-button>
        <el-button :type="inlineEditor ? 'default' : 'primary'" :disabled="!project || isProduction" @click="openCreate">新建规则</el-button>
      </template>
    </PageHeader>

    <ProductionMockAlert :environment="currentEnvironment" />

    <el-alert
      v-if="emptyEnvironmentSuggestion"
      class="empty-environment-alert"
      type="warning"
      show-icon
      :closable="false"
      title="当前环境还没有方法规则"
    >
      <template #default>
        <span>
          方法规则按环境隔离，不会在其他环境下生效。项目的
          <b>{{ emptyEnvironmentSuggestion.environment.name }}</b>
          <code class="mono">{{ emptyEnvironmentSuggestion.environment.code }}</code>
          有 {{ emptyEnvironmentSuggestion.count }} 条方法规则。
        </span>
        <el-button size="small" type="warning" plain class="empty-environment-switch" @click="switchToSuggestedEnvironment">
          切到 {{ emptyEnvironmentSuggestion.environment.code }}
        </el-button>
      </template>
    </el-alert>

    <div v-if="savedBanner" class="saved-banner" :class="{ 'is-off': !savedBanner.enabled }">
      <div class="saved-main">
        <span class="saved-dot" aria-hidden="true" />
        <div class="saved-copy">
          <div class="saved-title">
            {{ savedBanner.title }}
            <span class="muted">{{ savedBanner.environmentName }} · {{ savedBanner.note }}</span>
          </div>
          <div class="saved-url mono">
            {{ savedBanner.className }}#{{ savedBanner.methodName }} · {{ savedBanner.argSummary }}
            <template v-if="savedBanner.expiresAt"> · {{ formatExpiry(savedBanner.expiresAt) }} 到期</template>
          </div>
        </div>
      </div>
      <div class="saved-actions">
        <el-button size="small" @click="goLogs">查看调用日志</el-button>
        <el-button size="small" text @click="savedBanner = null">收起</el-button>
      </div>
    </div>

    <EmptyState
      v-if="!project"
      title="还没有可用的项目"
      description="先创建项目与环境，再配置文件方法 Mock 规则。"
    >
      <template #actions>
        <el-button type="primary" @click="router.push('/projects')">前往项目与成员</el-button>
      </template>
    </EmptyState>

    <div
      v-else
      class="md-layout method-workspace"
      :class="{ 'has-selection': inlineEditor }"
      @keydown="handleKeydown"
    >
      <aside class="md-list-panel">
        <div class="md-list-head">
          <div class="md-list-title">
            <span>方法规则</span>
            <small>{{ filteredRules.length }}<template v-if="filteredRules.length !== rules.length"> / {{ rules.length }}</template></small>
          </div>
          <el-input
            v-model="searchKeyword"
            class="md-list-search"
            placeholder="搜索类 / 方法 / 匹配值"
            clearable
            @keyup.enter="commitSearchToUrl"
            @clear="commitSearchToUrl"
          />
          <div class="method-list-actions">
            <el-button size="small" text @click="Promise.all([loadRules(), loadAgents()])">刷新</el-button>
            <el-button size="small" plain :disabled="isProduction" @click="openCreate">新建</el-button>
          </div>
          <div class="method-batch-head">
            <el-checkbox
              :model-value="allVisibleSelected"
              :indeterminate="someVisibleSelected && !allVisibleSelected"
              @change="toggleSelectAll"
            >
              全选
            </el-checkbox>
            <span v-if="selectedRules.length" class="muted">已选 {{ selectedRules.length }} 条</span>
          </div>
          <div v-if="selectedRules.length" class="method-batch-actions">
            <span class="method-batch-count">已选 {{ selectedRules.length }} 条</span>
            <el-button size="small" :disabled="isProduction" @click="batchSetEnabled(true)">批量启用</el-button>
            <el-button size="small" @click="batchSetEnabled(false)">批量停用</el-button>
            <el-button size="small" type="danger" plain @click="batchDelete">批量删除</el-button>
            <el-button size="small" text class="method-batch-clear" @click="selectedRules = []">取消选择</el-button>
          </div>
        </div>

        <div class="md-list-scroll" v-loading="loading">
          <ErrorState v-if="loadError" title="方法规则加载失败" :message="loadError" @retry="loadRules" />
          <EmptyState
            v-else-if="!filteredRules.length && !loading"
            plain
            :title="emptyListTitle"
            :description="emptyListDescription"
          >
            <template #actions>
              <el-button v-if="hasSearchKeyword" @click="searchKeyword = ''">清除搜索</el-button>
              <el-button
                v-else-if="emptyEnvironmentSuggestion"
                type="warning"
                plain
                @click="switchToSuggestedEnvironment"
              >
                切到 {{ emptyEnvironmentSuggestion.environment.code }}
              </el-button>
              <el-button v-else-if="!rules.length" :disabled="isProduction" @click="openCreate">新建规则</el-button>
            </template>
          </EmptyState>

          <template v-else>
            <div
              v-for="rule in filteredRules"
              :key="rule.id"
              class="md-item method-item"
              :class="{ 'is-active': editingId === rule.id }"
              :title="`${rule.className}#${rule.methodName} · ${envCode(rule.environmentId) || '当前环境'}`"
              role="button"
              tabindex="0"
              @click="chooseRule(rule)"
              @keydown.enter.self="chooseRule(rule)"
            >
              <el-checkbox
                class="method-item-check"
                :model-value="isRuleSelected(rule)"
                @click.stop
                @change="(checked) => toggleRuleSelection(rule, checked)"
              />
              <span class="method-item-main">
                <span
                  class="method-item-signature mono"
                  :title="`${rule.className}#${rule.methodName}${rule.paramTypes ? `(${rule.paramTypes})` : ''}`"
                >{{ rule.className }}#{{ rule.methodName }}<template v-if="rule.paramTypes">({{ rule.paramTypes }})</template></span>
                <span class="method-item-meta muted">
                  {{ envCode(rule.environmentId) || '当前环境' }} · {{ rule.expiresAt ? formatExpiry(rule.expiresAt) : '永久' }}
                </span>
              </span>
              <span class="method-item-flags">
                <StatusTag v-if="isAnnotation(rule)" status="warning" label="注解" />
                <StatusTag v-if="rule.targetIps || rule.targetAgentIds" status="success" label="定向" />
                <template v-if="!rule.enabled && !isAnnotation(rule)">
                  <StatusTag status="disabled" label="停用" />
                </template>
                <el-tooltip v-else :content="validationDescriptor(rule).detail" placement="top">
                  <StatusTag :status="validationDescriptor(rule).type" :label="validationDescriptor(rule).label" />
                </el-tooltip>
              </span>
            </div>
          </template>
        </div>

        <div class="md-list-foot">
          <div class="md-kbd-hint">
            <kbd>↑</kbd><kbd>↓</kbd> 切换规则
            <span class="muted">·</span>
            <kbd>Esc</kbd> 取消选中
          </div>
        </div>
      </aside>

      <section class="md-detail-panel" :class="{ 'is-editor': inlineEditor }">
        <DrawerForm
          ref="editorFormRef"
          v-model="dialogVisible"
          :inline="inlineEditor"
          :dirty="editorDirty"
          :title="editorTitle"
          :subtitle="editorSubtitle"
          size="900px"
        >
      <template #title>
        <div class="method-signature-fields">
          <label class="method-signature-field">
            <span>类名</span>
            <el-input
              v-model="form.className"
              class="mono"
              placeholder="com.example.demo.UserService"
              :disabled="editingRule?.source === 'ANNOTATION'"
              :class="{ 'is-invalid': Boolean(errors.className) }"
              @input="errors.className = ''; signatureError = ''"
            />
          </label>
          <label class="method-signature-field is-method">
            <span>方法名</span>
            <el-input
              v-model="form.methodName"
              class="mono"
              placeholder="getUser"
              :disabled="editingRule?.source === 'ANNOTATION'"
              :class="{ 'is-invalid': Boolean(errors.methodName) }"
              @input="errors.methodName = ''; signatureError = ''"
            />
          </label>
        </div>
        <p v-if="signatureError || errors.className || errors.methodName" class="title-field-error">
          {{ signatureError || errors.className || errors.methodName }}
        </p>
      </template>
      <template #actions>
        <div class="drawer-enable">
          <el-switch
            v-model="form.enabled"
            size="small"
            :disabled="(isProduction && !form.enabled) || editingRule?.annotationState === 'ORPHANED' || (editingRule && isDraft(editingRule))"
          />
          <span>{{ form.enabled ? '启用' : '停用' }}</span>
        </div>
      </template>
      <div class="method-form">
        <el-alert
          v-if="saveFailure"
          class="form-save-error"
          type="error"
          show-icon
          :closable="true"
          title="规则没有保存"
          :description="saveFailure"
          @close="saveFailure = ''"
        />
        <div v-if="editingValidation" class="editor-status" :class="`is-${editingValidation.type}`">
          <div class="status-copy">
            <div class="status-title">
              探针状态 · {{ editingValidation.label }}
              <span v-if="editingValidation.code" class="mono">（{{ editingValidation.code }}）</span>
            </div>
            <p class="status-detail">{{ editingValidation.detail }}</p>
            <div v-if="editingRule" class="status-meta mono">
              #{{ editingRule.id }} · {{ editingRule.className }}#{{ editingRule.methodName }}
              <template v-if="editingRule.validatedAt"> · 最后上报 {{ formatTime(editingRule.validatedAt) }}</template>
            </div>
            <div v-if="editingRule?.methodSignature" class="status-meta mono">签名：{{ editingRule.methodSignature }}</div>
          </div>
          <div class="method-status-actions">
            <el-button size="small" @click="openHistory(editingRule)">版本历史</el-button>
            <el-dropdown v-if="editingRule" trigger="click" @command="(command) => onRowCommand(command, editingRule)">
              <el-button size="small">更多</el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item command="evaluate">试推演</el-dropdown-item>
                  <el-dropdown-item command="clone">复制</el-dropdown-item>
                  <el-dropdown-item v-if="editingRule.enabled" command="disable">停用</el-dropdown-item>
                  <el-dropdown-item command="delete" divided>删除</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </div>
        </div>
        <div v-else class="editor-status is-info">
          <div class="status-copy">
            <div class="status-title">新建后由探针校验</div>
            <p class="status-detail">保存只做格式校验；在线探针刷新规则后回填类与方法校验结果。</p>
          </div>
        </div>

        <section class="form-card">
          <header class="form-card-head">
            <span class="step-no">01</span>
            <div class="form-card-title">
              <h3>拦截目标</h3>
              <p>探针在方法入口拦截，命中后跳过真实方法</p>
            </div>
            <PtBadge :tone="hasAgents ? 'ok' : 'neutral'">
              {{ hasAgents ? `${onlineAgents.length}/${environmentAgents.length} 探针在线` : '未接入探针' }}
            </PtBadge>
          </header>
          <el-form label-position="top" @submit.prevent>
            <div class="target-grid">
              <el-form-item label="环境" required :error="errors.environmentId">
                <el-select
                  v-model="form.environmentId"
                  placeholder="选择环境"
                  style="width: 100%"
                  :disabled="editingRule?.source === 'ANNOTATION'"
                  @change="errors.environmentId = ''"
                >
                  <el-option
                    v-for="environment in environments"
                    :key="environment.id"
                    :label="`${environment.name} (${environment.code})`"
                    :value="environment.id"
                  />
                </el-select>
              </el-form-item>
            </div>
            <div class="signature-preview">
              <PtIcon name="target" :size="14" />
              <span class="mono">{{ form.className || 'com.example.Class' }}#{{ form.methodName || 'method' }}()</span>
              <span class="muted">同一方法的所有重载都会被拦截</span>
            </div>
            <div v-if="editingRule?.source === 'ANNOTATION'" class="field-hint muted">
              类名/方法名/重载参数由注解与扫描结果决定，不能在平台修改。
            </div>
          </el-form>
        </section>

        <section class="form-card">
          <header class="form-card-head">
            <span class="step-no">02</span>
            <div class="form-card-title">
              <h3>匹配与返回</h3>
              <p>先按参数筛选中这次调用，再返回固定结果</p>
            </div>
          </header>
          <el-form label-position="top" @submit.prevent>
            <div class="match-grid">
              <el-form-item label="参数匹配">
                <el-select
                  v-model="form.argMatchType"
                  style="width: 100%"
                  :disabled="editingRule?.source === 'ANNOTATION'"
                >
                  <el-option label="不限制" value="NONE" />
                  <el-option label="等于" value="EQUALS" />
                  <el-option label="包含" value="CONTAINS" />
                  <el-option label="正则" value="REGEX" />
                </el-select>
              </el-form-item>
              <el-form-item label="匹配值" :error="errors.argMatchValue">
                <el-input
                  v-model="form.argMatchValue"
                  :disabled="form.argMatchType === 'NONE' || editingRule?.source === 'ANNOTATION'"
                  placeholder="单参数比较字符串值；多参数比较 JSON 数组"
                  @input="errors.argMatchValue = ''"
                />
              </el-form-item>
            </div>
            <div class="match-summary">
              <PtIcon name="activity" :size="14" />
              <span>{{ argMatchSummary }}</span>
            </div>

            <el-form-item label="返回 JSON" required :error="errors.returnJson" class="return-item">
              <div class="json-format-tools">
                <el-button
                  size="small"
                  link
                  title="格式化为 2 空格缩进；失焦或粘贴时也会自动格式化"
                  @mousedown.prevent
                  @click="returnJsonJson.format"
                >格式化</el-button>
              </div>
              <el-input
                v-model="form.returnJson"
                type="textarea"
                :rows="10"
                class="mono"
                @input="errors.returnJson = ''"
                @blur="returnJsonJson.onBlur"
                @paste="returnJsonJson.onPaste"
              />
              <div class="field-hint muted">探针用 Jackson 转为方法返回类型；返回字符串时必须带双引号，例如 "Hello"。</div>
            </el-form-item>

            <div class="return-preview" :class="{ 'is-error': returnPreview.invalid }">
              <div class="preview-head">
                <span class="preview-label">探针将返回</span>
                <PtBadge :tone="returnPreview.invalid ? 'warn' : 'ok'">{{ returnPreview.label }}</PtBadge>
                <span v-if="!returnPreview.invalid" class="muted">{{ returnPreview.bytes }} B</span>
              </div>
              <pre v-if="!returnPreview.invalid" class="preview-body mono">{{ returnPreview.text }}</pre>
              <div v-else class="preview-error">
                <PtIcon name="alert" :size="14" />
                <span>{{ returnPreview.error }}</span>
              </div>
              <div class="preview-foot muted">命中后直接返回上面的值，不再执行真实方法。</div>
            </div>
          </el-form>
        </section>

        <el-collapse v-model="advancedOpen" class="more-settings">
          <el-collapse-item name="advanced" title="更多设置：定向、优先级、有效期与模板">
            <el-form label-position="top" @submit.prevent>
              <div class="adv-grid">
                <el-form-item label="目标 IP / CIDR" :error="errors.targetIps || ipSpecError(form.targetIps)">
                  <el-input
                    v-model="form.targetIps"
                    class="mono"
                    placeholder="留空=不限，如 127.0.0.2、10.0.0.0/8"
                    @input="errors.targetIps = ''"
                  />
                </el-form-item>
                <el-form-item label="目标 agentId">
                  <el-input
                    v-model="form.targetAgentIds"
                    class="mono"
                    placeholder="留空=环境内全部，多个用逗号分隔"
                  />
                </el-form-item>
                <el-form-item label="优先级">
                  <el-input-number v-model="form.priority" :min="-9999" :max="9999" style="width: 100%" />
                </el-form-item>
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
              </div>
              <div class="field-hint muted">
                定向条件按探针 TCP 来源地址与服务端记录的逻辑 agentId 过滤；同一优先级时定向规则优先下发。
              </div>
              <div class="template-bar">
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
            </el-form>
          </el-collapse-item>
        </el-collapse>

        <el-alert
          v-if="editingRule && isDraft(editingRule)"
          type="warning"
          :closable="false"
          title="这是未确认草稿：当前返回值可能是按返回类型生成的占位值，不能直接启用。请填写业务返回值后点击“确认并启用”。"
        />
      </div>

      <template #footer>
        <div class="drawer-footer-note muted">
          <template v-if="isProduction">生产环境只能保存停用规则</template>
          <template v-else-if="form.enabled">
            {{ hasAgents ? '保存后探针约 5 秒内加载，下一次调用即生效' : '保存成功；接入探针后自动加载' }}
          </template>
          <template v-else>保存为停用规则，不参与命中</template>
        </div>
        <el-button @click="cancelEditor">取消</el-button>
        <template v-if="isDraftAnnotation">
          <el-button @click="save(false)">保存草稿</el-button>
          <el-button type="primary" :disabled="isProduction" @click="save(true)">确认并启用</el-button>
        </template>
        <el-button v-else type="primary" @click="save(false)">保存并生效</el-button>
      </template>
    </DrawerForm>

        <div v-if="!inlineEditor" class="md-empty">
          <div class="md-empty-icon"><PtIcon name="edit" :size="20" /></div>
          <h3>选择一条方法规则</h3>
          <p>点左侧任意规则即可在右侧直接编辑拦截目标、参数匹配与返回内容；保存与启用状态都在右侧完成，不再打开抽屉。</p>
          <div class="md-empty-actions">
            <el-button :disabled="isProduction" @click="openCreate">新建规则</el-button>
          </div>
          <div class="md-kbd-hint">
            <kbd>↑</kbd><kbd>↓</kbd> 切换规则
            <span class="muted">·</span>
            <kbd>Esc</kbd> 取消选中
          </div>
        </div>
      </section>

      <div v-if="inlineEditor" class="md-scrim" @click="closeDetail" />
    </div>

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
        <el-button type="warning" @click="confirmForceSave">仍然创建</el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="cloneVisible"
      title="复制方法规则"
      width="520px"
      append-to-body
      :close-on-click-modal="!cloneLoading"
      @closed="cloneSource = null"
    >
      <p class="clone-hint">副本默认停用，不会开始拦截调用。方法规则没有独立名称，副本沿用相同的类名、方法名与参数匹配条件，以规则 ID 区分。</p>
      <p v-if="cloneSource" class="clone-source muted">
        复制自：<span class="mono">{{ cloneSource.className }}#{{ cloneSource.methodName }}</span>
        <template v-if="cloneSource.argMatchValue"> · {{ cloneSource.argMatchType }} {{ cloneSource.argMatchValue }}</template>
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

    <el-dialog
      v-model="evaluateVisible"
      title="方法试推演 · 现在调用会命中吗"
      width="680px"
      append-to-body
      data-testid="me-dialog"
      :close-on-click-modal="!evaluateLoading"
      @closed="evaluateResult = null"
    >
      <p class="evaluate-note">
        按所选环境<strong>当前已保存</strong>的规则推演：不真实调用、不产生调用日志，未保存的编辑不参与。
        要复盘已经发生过的调用，请到「调用日志」用「重新推演」。
      </p>
      <div class="evaluate-form">
        <label class="evaluate-field">
          <span>类名</span>
          <el-input v-model="evaluateForm.className" class="mono" placeholder="com.example.demo.UserService" />
        </label>
        <label class="evaluate-field">
          <span>方法名</span>
          <el-input v-model="evaluateForm.methodName" class="mono" placeholder="getUser" />
        </label>
        <label class="evaluate-field">
          <span>环境</span>
          <el-select v-model="evaluateForm.environment">
            <el-option
              v-for="env in evaluateEnvs"
              :key="env.code"
              :label="`${env.name}（${env.code}）`"
              :value="env.code"
            />
          </el-select>
        </label>
        <label class="evaluate-field">
          <span>参数文本</span>
          <el-input
            v-model="evaluateForm.args"
            type="textarea"
            :rows="3"
            class="mono"
            placeholder='["order-1001"]'
          />
        </label>
        <p class="evaluate-hint">{{ evaluateHint }}</p>
      </div>
      <div v-if="evaluateView" class="evaluate-result">
        <div class="evaluate-row" :class="`is-${evaluateView.tone}`">
          <div class="evaluate-row-head">
            <PtBadge :tone="EVALUATE_TONES[evaluateView.tone] || 'neutral'">METHOD</PtBadge>
            <strong class="evaluate-row-title">{{ evaluateView.title }}</strong>
            <span class="mono evaluate-row-target">{{ evaluateResult.target }}</span>
          </div>
          <dl class="evaluate-lines">
            <div v-for="(entry, i) in evaluateView.lines" :key="i" class="evaluate-line">
              <dt>{{ entry.label }}</dt>
              <dd class="mono">{{ entry.value }}</dd>
            </div>
          </dl>
          <div v-if="evaluateView.candidates && evaluateView.candidates.length" class="evaluate-candidates">
            <div
              v-for="candidate in evaluateView.candidates"
              :key="candidate.ruleId"
              class="evaluate-candidate"
              :class="{ 'is-matched': candidate.matched }"
            >
              <span class="mono">#{{ candidate.ruleId }}</span>
              <span>{{ candidate.ruleName }}</span>
              <PtBadge :tone="candidate.matched ? 'ok' : 'danger'">
                {{ candidate.matched ? '将命中' : '不命中' }}
              </PtBadge>
              <span v-if="candidate.failedConditions && candidate.failedConditions.length" class="evaluate-candidate-reason">
                {{ candidate.failedConditions[0].message }}
              </span>
            </div>
          </div>
        </div>
      </div>
      <template #footer>
        <el-button size="small" @click="evaluateVisible = false">关闭</el-button>
        <el-button size="small" type="primary" :loading="evaluateLoading" @click="runEvaluate">
          {{ evaluateResult ? '再推演一次' : '推演' }}
        </el-button>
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
.empty-environment-alert {
  margin-bottom: var(--pt-space-3);
}

.empty-environment-switch {
  margin-left: 8px;
  vertical-align: middle;
}

.rule-main {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  min-width: 0;
}

.match-value {
  margin-left: var(--pt-space-1);
  display: inline-block;
  max-width: 100px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  vertical-align: bottom;
}

.return-preview-cell {
  display: block;
  max-height: 40px;
  overflow: hidden;
}

.column-setting {
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-1);
}

.column-setting-title {
  margin-bottom: var(--pt-space-1);
  font-size: var(--pt-font-xs);
  color: var(--pt-muted);
}

/* ---------- saved banner ---------- */
.saved-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-3);
  flex-wrap: wrap;
  margin-top: 12px;
  padding: 10px 12px;
  border: 1px solid var(--pt-ok-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-ok-soft);
  font-size: var(--pt-font-xs);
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
  box-shadow: 0 0 0 3px var(--pt-panel-2);
}

.saved-copy {
  min-width: 0;
}

.saved-title {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-wrap: wrap;
  font-weight: 650;
  color: var(--pt-text);
}

.saved-title .muted {
  font-weight: 400;
}

.saved-url {
  margin-top: 2px;
  font-size: 11px;
  line-height: 16px;
  color: var(--pt-muted);
  word-break: break-all;
}

.saved-actions {
  display: flex;
  align-items: center;
  gap: 4px;
}

/* ---------- drawer form ---------- */
.method-form {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.title-field-error {
  margin: 6px 0 0;
  color: var(--pt-danger);
  font-size: var(--pt-font-xs);
  line-height: 1.5;
}

.editor-status {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 11px 13px;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel-2);
}

.editor-status.is-success {
  border-color: var(--pt-ok-line);
  background: var(--pt-ok-soft);
}

.editor-status.is-warning {
  border-color: var(--pt-warn-line);
  background: var(--pt-warn-soft);
}

.editor-status.is-danger {
  border-color: var(--pt-danger-outline);
  background: var(--pt-p0-soft);
}

.status-copy {
  min-width: 0;
}

.status-title {
  font-size: 12.5px;
  font-weight: 650;
  color: var(--pt-text);
}

.status-detail {
  margin: 3px 0 0;
  font-size: 11.5px;
  line-height: 1.55;
  color: var(--pt-muted);
}

.status-meta {
  margin-top: 4px;
  font-size: 10.5px;
  color: var(--pt-faint);
  word-break: break-all;
}

.form-card {
  padding: 15px 16px 13px;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-lg);
  background: var(--pt-panel);
}

.form-card-head {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  margin-bottom: 13px;
}

.step-no {
  flex: none;
  display: grid;
  place-items: center;
  width: 24px;
  height: 24px;
  border-radius: 8px;
  background: var(--pt-primary-soft);
  color: var(--pt-accent-text);
  font-family: var(--pt-mono);
  font-size: 10px;
  font-weight: 700;
}

.form-card-title {
  flex: 1;
  min-width: 0;
}

.form-card-title h3 {
  margin: 0;
  font-size: 14px;
  line-height: 20px;
  font-weight: 700;
  color: var(--pt-text);
}

.form-card-title p {
  margin: 2px 0 0;
  font-size: 11.5px;
  line-height: 17px;
  color: var(--pt-muted);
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

.target-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 0 12px;
}

.method-signature-fields {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(180px, 260px);
  gap: 8px;
  width: min(720px, 100%);
}

.method-signature-field {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}

.method-signature-field > span {
  font-size: 10.5px;
  font-weight: 600;
  color: var(--pt-muted);
}

.method-signature-field .is-invalid :deep(.el-input__wrapper) {
  box-shadow: 0 0 0 1px var(--pt-danger) inset;
}

.drawer-enable {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 2px 8px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 6px;
  font-size: 11.5px;
  color: var(--pt-muted);
}

.signature-preview,
.match-summary {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
  padding: 7px 10px;
  margin: -2px 0 12px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 7px;
  background: var(--pt-panel-2);
  font-size: 11px;
  color: var(--pt-muted);
}

.signature-preview .mono {
  color: var(--pt-text);
  font-size: 11.5px;
}

.signature-preview .muted {
  margin-left: auto;
  font-size: 10.5px;
  color: var(--pt-faint);
}

.match-grid {
  display: grid;
  grid-template-columns: 190px minmax(0, 1fr);
  gap: 0 12px;
}

.match-summary {
  margin-top: -4px;
}

.return-item {
  margin-bottom: 8px !important;
}

.field-hint {
  margin-top: 3px;
  font-size: 11px;
  line-height: var(--pt-lh-xs);
  color: var(--pt-faint);
}

.return-preview {
  padding: 11px 12px;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel-2);
}

.return-preview.is-error {
  border-color: var(--pt-danger-outline);
}

.preview-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.preview-label {
  font-size: 11.5px;
  font-weight: 650;
  color: var(--pt-text);
}

.preview-head .muted {
  margin-left: auto;
  font-size: 10.5px;
}

.preview-body {
  margin: 8px 0 0;
  padding: 10px 11px;
  max-height: 220px;
  overflow: auto;
  border: 1px solid var(--pt-code-line);
  border-radius: 7px;
  background: var(--pt-code-bg);
  color: var(--pt-code-text);
  font-size: 10.5px;
  line-height: 1.65;
  white-space: pre-wrap;
  word-break: break-all;
}

.preview-error {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  margin-top: 8px;
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--pt-p0-soft);
  font-size: 10.5px;
  line-height: 15px;
  color: var(--pt-danger);
}

.preview-foot {
  margin-top: 7px;
  font-size: 10.5px;
}

.more-settings {
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-lg);
  overflow: hidden;
  background: var(--pt-panel);
}

.more-settings :deep(.el-collapse-item__header) {
  padding: 0 15px;
  height: 46px;
  border-bottom: none;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--pt-text);
  background: var(--pt-panel);
}

.more-settings :deep(.el-collapse-item__wrap) {
  border-bottom: none;
  background: var(--pt-panel);
}

.more-settings :deep(.el-collapse-item__content) {
  padding: 0 15px 15px;
}

.adv-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0 12px;
}

.template-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: 8px;
  padding-top: 12px;
  border-top: 1px dashed var(--pt-line-soft);
}

.template-bar .muted {
  font-size: 10.5px;
}

.drawer-footer-note {
  margin-right: auto;
  font-size: 11px;
  line-height: 16px;
}

.method-workspace {
  margin-top: 12px;
  grid-template-columns: clamp(380px, 30vw, 480px) minmax(0, 1fr);
}

.method-list-actions,
.method-batch-actions,
.method-status-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.method-list-actions {
  justify-content: flex-end;
  margin-top: 8px;
}

.method-batch-head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px dashed var(--pt-line-soft);
}

.method-batch-actions {
  margin-top: 6px;
}

/* The selected-count and dismiss button only matter once the bar floats. */
.method-batch-count,
.method-batch-clear {
  display: none;
}

.method-batch-count {
  margin-right: auto;
  font-size: 11px;
  color: var(--pt-muted);
  font-variant-numeric: tabular-nums;
}

.method-item {
  align-items: center;
  gap: 6px;
  height: 32px;
  padding: 0 7px;
  overflow: hidden;
}

.method-item-check {
  flex: none;
  height: 18px;
  margin-right: 0;
}

.method-item-main {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 8px;
}

.method-item-signature {
  flex: 0 1 auto;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12px;
  font-weight: 550;
  color: var(--pt-text);
}

.method-item-meta {
  flex: none;
  font-size: 10.5px;
  white-space: nowrap;
}

.method-item-flags {
  flex: none;
  display: flex;
  align-items: center;
  gap: 4px;
}

.md-list-panel :deep(.el-empty) {
  padding: 24px 0;
}

@media (max-width: 1100px) {
  .method-workspace {
    margin-top: 0;
  }

  .md-detail-panel.is-editor {
    border: none;
    border-radius: 0;
  }

  /* Keep batch actions out of the list header: float them over the bottom edge
     so checking rows never shrinks the visible list. Below the drawer scrim
     (2099) on purpose, so an open editor covers them instead of stacking. */
  .method-batch-actions {
    position: fixed;
    left: 12px;
    right: 12px;
    bottom: 12px;
    z-index: 2060;
    margin: 0;
    padding: 8px 10px;
    border: 1px solid var(--pt-line);
    border-radius: var(--pt-r-md);
    background: var(--pt-panel);
    box-shadow: var(--pt-shadow);
    justify-content: flex-end;
  }

  .method-batch-count {
    display: inline;
  }

  .method-batch-clear {
    display: inline-flex;
  }
}

@media (max-width: 760px) {
  .target-grid,
  .match-grid,
  .adv-grid {
    grid-template-columns: minmax(0, 1fr);
  }

  .signature-preview .muted {
    margin-left: 0;
  }
}

.clone-hint {
  margin: 0 0 8px;
  font-size: 12px;
  line-height: 18px;
  color: var(--pt-faint);
}

.clone-source {
  margin: 0;
  font-size: 12px;
}

.evaluate-note {
  margin: 0 0 var(--pt-space-3);
  font-size: var(--pt-font-xs);
  color: var(--pt-faint);
  line-height: 1.6;
}

.evaluate-note strong {
  color: var(--pt-text, inherit);
}

.evaluate-form {
  display: grid;
  gap: var(--pt-space-2);
}

.evaluate-field {
  display: grid;
  grid-template-columns: 96px 1fr;
  align-items: center;
  gap: var(--pt-space-2);
  font-size: var(--pt-font-xs);
  color: var(--pt-faint);
}

.evaluate-field .el-select {
  width: 100%;
}

.evaluate-hint {
  margin: 2px 0 0;
  font-size: var(--pt-font-xs);
  color: var(--pt-faint);
}

.evaluate-result {
  margin-top: var(--pt-space-3);
}

.evaluate-row {
  border: 1px solid var(--pt-border, rgba(15, 23, 42, 0.1));
  border-radius: var(--pt-radius-md, 10px);
  padding: var(--pt-space-3);
  background: var(--pt-surface, transparent);
}

.evaluate-row.is-success {
  border-color: rgba(22, 163, 74, 0.35);
}

.evaluate-row.is-warning {
  border-color: rgba(217, 119, 6, 0.4);
}

.evaluate-row-head {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  flex-wrap: wrap;
  margin-bottom: var(--pt-space-2);
}

.evaluate-row-title {
  font-size: var(--pt-font-sm, 13px);
}

.evaluate-row-target {
  margin-left: auto;
  font-size: var(--pt-font-xs);
  color: var(--pt-faint);
  max-width: 46%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.evaluate-lines {
  margin: 0;
  display: grid;
  gap: 4px;
}

.evaluate-line {
  display: grid;
  grid-template-columns: 96px 1fr;
  gap: var(--pt-space-2);
  font-size: var(--pt-font-xs);
}

.evaluate-line dt {
  color: var(--pt-faint);
}

.evaluate-line dd {
  margin: 0;
  word-break: break-all;
  white-space: pre-wrap;
}

.evaluate-candidates {
  margin-top: var(--pt-space-2);
  display: grid;
  gap: 6px;
}

.evaluate-candidate {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  font-size: var(--pt-font-xs);
  padding: 4px 8px;
  border-radius: 8px;
  background: var(--pt-bg-soft, rgba(15, 23, 42, 0.04));
}

.evaluate-candidate.is-matched {
  background: rgba(22, 163, 74, 0.08);
}

.evaluate-candidate-reason {
  color: var(--pt-faint);
}
</style>
