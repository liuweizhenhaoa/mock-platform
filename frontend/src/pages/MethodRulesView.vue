<script setup>
import { computed, onUnmounted, reactive, ref, watch } from 'vue'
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
let liveTimer = null
let handledFromLogId = null

const form = reactive({
  className: '',
  methodName: '',
  argMatchType: 'NONE',
  argMatchValue: '',
  returnJson: '{\n  "ok": true\n}',
  priority: 0,
  enabled: true,
  environmentId: null
})

const project = computed(() => store.currentProject)
const currentEnvironment = computed(() => store.currentEnvironment)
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
      label: '未接入 Agent',
      type: 'info',
      code: 'NO_AGENT',
      detail: '当前环境没有 Agent 心跳，规则不会被标记为待验证；启动对应环境的 javaagent 后自动校验。'
    }
  }
  if (!onlineAgents.value.length) {
    return {
      label: 'Agent 离线',
      type: 'info',
      code: 'AGENT_OFFLINE',
      detail: '当前环境的 Agent 心跳超时，规则保留上次结果；可在 Agent 页重新校验。'
    }
  }
  if (rule.validationStatus === 'VALID') {
    return {
      label: '已加载',
      type: 'success',
      code: rule.validationCode || 'LOADED',
      detail: rule.validationMessage || '类与方法已在 Agent classpath 中加载'
    }
  }
  if (rule.validationStatus === 'INVALID') {
    return {
      label: validationCodeLabel(rule.validationCode),
      type: 'danger',
      code: rule.validationCode || 'VALIDATION_ERROR',
      detail: rule.validationMessage || 'Agent 校验失败'
    }
  }
  return {
    label: '待验证',
    type: 'warning',
    code: rule.validationCode || null,
    detail: rule.validationMessage || '等待 Agent 校验'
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
  () => route.query.fromLogId,
  (value) => {
    const id = Number(value)
    if (id) openFromLog(id)
    else handledFromLogId = null
  }
)

function openDeepLink() {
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
  openCreate()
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
  try {
    const { data } = await listMethodRules(store.currentId)
    rules.value = data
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
  editingId.value = null
  Object.assign(form, {
    className: 'com.example.demo.UserService',
    methodName: 'getUser',
    argMatchType: 'EQUALS',
    argMatchValue: '1',
    returnJson: '{\n  "id": "1",\n  "name": "Mocked Alice"\n}',
    priority: 0,
    enabled: true,
    environmentId: store.currentEnvironmentId ?? environments.value[0]?.id ?? null
  })
  expiryMode.value = '24h'
  templateId.value = null
  dialogVisible.value = true
}

function openEdit(rule) {
  editingId.value = rule.id
  Object.assign(form, {
    className: rule.className,
    methodName: rule.methodName,
    argMatchType: isAnnotation(rule) ? 'NONE' : rule.argMatchType,
    argMatchValue: isAnnotation(rule) ? '' : (rule.argMatchValue || ''),
    returnJson: rule.returnJson,
    priority: rule.priority,
    enabled: rule.annotationState === 'ORPHANED' ? false : rule.enabled,
    environmentId: rule.environmentId
  })
  expiryMode.value = 'keep'
  templateId.value = null
  dialogVisible.value = true
}

function payloadFromRule(rule, overrides = {}) {
  return {
    className: rule.className,
    methodName: rule.methodName,
    argMatchType: rule.argMatchType,
    argMatchValue: rule.argMatchValue,
    returnJson: rule.returnJson,
    priority: rule.priority,
    enabled: rule.enabled,
    environmentId: rule.environmentId,
    confirmAnnotation: false,
    ...overrides
  }
}

async function save(confirmAnnotation = false, force = false) {
  const editing = editingRule.value
  if (!form.className || !form.methodName) {
    ElMessage.warning('请填写类名和方法名')
    return
  }
  if (form.argMatchType !== 'NONE' && !form.argMatchValue) {
    ElMessage.warning('匹配方式不是 NONE 时必须填写匹配值')
    return
  }
  if (!form.environmentId) {
    ElMessage.warning('请选择环境；规则必须且只能属于一个环境')
    return
  }
  if (editing && isAnnotation(editing) && editing.annotationState === 'ORPHANED' && form.enabled) {
    ElMessage.warning('注解已从代码移除，孤立规则不能启用；请停用或删除')
    return
  }
  try {
    JSON.parse(form.returnJson)
  } catch (error) {
    ElMessage.error('返回 JSON 不合法；返回字符串时需写成 "Hello"（带双引号）')
    return
  }
  const enabled = confirmAnnotation ? true : form.enabled
  const payload = {
    ...form,
    ...expiryPayload(expiryMode.value),
    enabled,
    argMatchValue: form.argMatchType === 'NONE' ? null : form.argMatchValue,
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
    `确定删除选中的 ${selectedRules.value.length} 条方法规则吗？删除后需 Agent 重新扫描注解才能恢复。`,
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
    <div class="page-head">
      <h2 class="page-title">
        方法 Mock
        <small v-if="project">
          {{ project.name }} ({{ project.code }})
          <template v-if="currentEnvironment">/ {{ currentEnvironment.name }} ({{ currentEnvironment.code }})</template>
          · Java Agent 按类名 + 方法名 + 参数匹配
        </small>
      </h2>
      <div class="toolbar">
        <el-input v-model="searchKeyword" placeholder="搜索类 / 方法 / 匹配值" clearable style="width: 210px" />
        <el-button @click="Promise.all([loadRules(), loadAgents()])">刷新</el-button>
        <el-button type="primary" :disabled="!project" @click="openCreate">新建规则</el-button>
      </div>
    </div>

    <el-alert
      v-if="!project"
      type="info"
      :closable="false"
      title="请先在「项目 / 环境」中选择或创建项目"
      style="margin-bottom: 16px"
    />
    <el-alert
      v-else
      type="info"
      :closable="false"
      :title="`Agent 启动参数示例：${agentExample}；environment 省略时使用项目默认环境（Token 在「项目 / 环境」页查看）`"
      style="margin-bottom: 16px"
    />
    <el-alert
      v-if="project"
      type="info"
      :closable="false"
      title="保存只做格式校验；类/方法是否存在由在线 Agent 校验。Agent 未接入或离线时显示“无法校验”，不会显示为已加载。"
      style="margin-bottom: 16px"
    />
    <el-alert
      v-if="project"
      type="success"
      :closable="false"
      title="@Mock 注解：Agent 启动扫描后生成未启用的草稿规则；请填写返回值并点击“确认并启用”，草稿不会自动命中。"
      style="margin-bottom: 16px"
    />

    <div v-if="project" class="batch-bar">
      <span class="muted">已选 {{ selectedRules.length }} 条</span>
      <el-button size="small" :disabled="!selectedRules.length" @click="batchSetEnabled(true)">批量启用</el-button>
      <el-button size="small" :disabled="!selectedRules.length" @click="batchSetEnabled(false)">批量停用</el-button>
      <el-button size="small" type="danger" plain :disabled="!selectedRules.length" @click="batchDelete">批量删除</el-button>
      <span class="muted">未确认草稿与孤立规则不会被批量启用。</span>
    </div>

    <el-table v-if="project" :data="filteredRules" v-loading="loading" border @selection-change="onSelectionChange">
      <el-table-column type="selection" width="44" fixed="left" />
      <el-table-column label="规则 ID" width="90" fixed="left">
        <template #default="{ row }"><span class="mono">#{{ row.id }}</span></template>
      </el-table-column>
      <el-table-column label="环境" width="130">
        <template #default="{ row }">
          <el-tag size="small" type="info">{{ envName(row.environmentId) }}</el-tag>
          <div class="muted mono">{{ envCode(row.environmentId) }}</div>
        </template>
      </el-table-column>
      <el-table-column label="来源" width="130">
        <template #default="{ row }">
          <el-tag size="small" :type="isAnnotation(row) ? 'warning' : 'info'">{{ sourceLabel(row) }}</el-tag>
          <div v-if="row.annotationState">
            <el-tag size="small" :type="annotationStateType(row.annotationState)" style="margin-top: 4px">
              {{ annotationStateLabel(row.annotationState) }}
            </el-tag>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="Owner" width="100">
        <template #default="{ row }">
          <el-tag v-if="row.createdBy" size="small" type="info">{{ actorLabel(row.createdBy) }}</el-tag>
          <span v-else class="muted">-</span>
        </template>
      </el-table-column>
      <el-table-column label="有效期至" width="170">
        <template #default="{ row }">
          <span v-if="row.expiresAt" class="mono">{{ formatExpiry(row.expiresAt) }}</span>
          <el-tag v-else size="small" type="success">永久</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="类名" min-width="220">
        <template #default="{ row }"><span class="mono">{{ row.className }}</span></template>
      </el-table-column>
      <el-table-column label="方法名" min-width="150">
        <template #default="{ row }">
          <span class="mono">{{ row.methodName }}</span>
          <div v-if="row.paramTypes" class="muted mono">({{ row.paramTypes }})</div>
        </template>
      </el-table-column>
      <el-table-column label="参数匹配" width="180">
        <template #default="{ row }">
          <el-tag size="small" :type="row.argMatchType === 'NONE' ? 'info' : 'warning'">{{ row.argMatchType }}</el-tag>
          <span v-if="row.argMatchValue" class="mono" style="margin-left: 6px">{{ row.argMatchValue }}</span>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="170">
        <template #default="{ row }">
          <el-tooltip :content="validationDescriptor(row).detail" placement="top">
            <el-tag :type="validationDescriptor(row).type" size="small">
              {{ validationDescriptor(row).label }}
            </el-tag>
          </el-tooltip>
          <div class="muted mono">{{ validationDescriptor(row).code }}</div>
        </template>
      </el-table-column>
      <el-table-column label="返回 JSON" min-width="240">
        <template #default="{ row }">
          <span class="mono" style="display: block; max-height: 44px; overflow: hidden">{{ row.returnJson }}</span>
          <div v-if="isDraft(row)" class="muted">未确认，禁止直接启用</div>
        </template>
      </el-table-column>
      <el-table-column prop="priority" label="优先级" width="80" />
      <el-table-column label="启用" width="80">
        <template #default="{ row }">
          <el-switch
            v-model="row.enabled"
            size="small"
            :disabled="isDraft(row) || row.annotationState === 'ORPHANED'"
            @change="toggleEnabled(row)"
          />
        </template>
      </el-table-column>
      <el-table-column label="操作" width="320" fixed="right">
        <template #default="{ row }">
          <el-button size="small" type="primary" plain @click="openEdit(row)">
            {{ isAnnotation(row) ? '确认/编辑' : '编辑' }}
          </el-button>
          <el-button v-if="row.enabled" size="small" @click="disable(row)">停用</el-button>
          <el-button size="small" plain @click="openHistory(row)">版本</el-button>
          <el-button size="small" type="danger" plain @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog
      v-model="dialogVisible"
      :title="`${editingId ? '编辑' : '新建'}方法规则 · ${project?.name || ''} / ${currentEnvironment?.name || ''} (${currentEnvironment?.code || '-'})`"
      width="760px"
      top="5vh"
      class="rule-dialog"
    >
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
          来源：@Mock · Agent：{{ editingRule.agentId || '-' }}
        </div>
        <div v-if="editingRule?.methodSignature" class="muted mono">
          签名：{{ editingRule.methodSignature }}
        </div>
      </el-alert>
      <el-alert
        v-else
        type="info"
        :closable="false"
        title="新建后等待 Agent 校验；环境未接入 Agent 时显示“未接入 Agent”，不会一直停在“待验证”。保存只做格式校验，在线 Agent 刷新规则后回填校验结果。"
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
      <el-form label-width="110px">
        <el-form-item label="环境" required>
          <el-select v-model="form.environmentId" placeholder="选择环境" style="width: 100%"
                     :disabled="editingRule?.source === 'ANNOTATION'">
            <el-option
              v-for="environment in environments"
              :key="environment.id"
              :label="`${environment.name} (${environment.code})`"
              :value="environment.id"
            />
          </el-select>
          <div class="muted">Agent 只加载其 environment 参数对应环境的规则；未传时使用默认环境。</div>
        </el-form-item>
        <el-form-item label="类名" required>
          <el-input v-model="form.className" placeholder="com.example.demo.UserService"
                    :disabled="editingRule?.source === 'ANNOTATION'" />
        </el-form-item>
        <el-form-item label="方法名" required>
          <el-input v-model="form.methodName" placeholder="getUser"
                    :disabled="editingRule?.source === 'ANNOTATION'" />
          <div v-if="editingRule?.source === 'ANNOTATION'" class="muted">
            类名/方法名/重载参数由注解与扫描结果决定，不能在平台修改。
          </div>
          <div v-else class="muted">同一方法的所有重载都会被拦截，再按参数匹配筛选。新增类名后需重启被测应用。</div>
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
            <el-form-item label="匹配值">
              <el-input v-model="form.argMatchValue" :disabled="form.argMatchType === 'NONE' || editingRule?.source === 'ANNOTATION'" placeholder="单个参数比较其字符串值，多参数比较 JSON 数组" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="返回 JSON" required>
          <el-input v-model="form.returnJson" type="textarea" :rows="7" class="mono" />
          <div class="muted">Agent 用 Jackson 转为方法返回类型；返回字符串时必须带双引号，例如 "Hello"。</div>
          <el-alert
            v-if="editingRule && isDraft(editingRule)"
            type="warning"
            :closable="false"
            style="margin-top: 8px"
            title="这是未确认草稿：当前值可能是按返回类型生成的占位值，不能直接启用。请填写业务返回值后点击“确认并启用”。"
          />
        </el-form-item>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="优先级">
              <el-input-number v-model="form.priority" :min="-9999" :max="9999" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="启用">
              <el-switch v-model="form.enabled"
                         :disabled="editingRule?.annotationState === 'ORPHANED' || (editingRule && isDraft(editingRule))" />
              <div v-if="editingRule?.annotationState === 'ORPHANED'" class="muted">孤立规则不能启用</div>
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
        <el-alert
          type="info"
          :closable="false"
          title="方法规则停用或到期后，Agent 会放行真实方法；没有规则时同样调用真实方法。删除后进入回收站保留 30 天。"
          style="margin-bottom: 8px"
        />
      </el-form>
      <template #footer>
        <template v-if="editingRule?.source === 'ANNOTATION' && isDraft(editingRule) && editingRule.annotationState !== 'ORPHANED'">
          <el-button @click="dialogVisible = false">取消</el-button>
          <el-button @click="save(false)">保存草稿</el-button>
          <el-button type="primary" @click="save(true)">确认并启用</el-button>
        </template>
        <template v-else>
          <el-button @click="dialogVisible = false">取消</el-button>
          <el-button type="primary" @click="save(false)">保存</el-button>
        </template>
      </template>
    </el-dialog>

    <el-dialog v-model="templateManagerVisible" title="方法规则模板" width="640px">
      <el-alert
        type="info"
        :closable="false"
        title="模板保存类名、方法名、参数匹配、返回 JSON 与优先级；应用后仍需选择环境并保存，有效期按新建默认 24 小时。"
        style="margin-bottom: 12px"
      />
      <el-table :data="methodTemplates" border size="small" max-height="360">
        <el-table-column prop="name" label="模板名称" min-width="180" show-overflow-tooltip />
        <el-table-column prop="createdBy" label="创建人" width="110">
          <template #default="{ row }">{{ actorLabel(row.createdBy) }}</template>
        </el-table-column>
        <el-table-column label="创建时间" width="170">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="120">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="templateId = row.id; applyTemplate(row.id)">应用</el-button>
            <el-button link type="danger" size="small" @click="removeTemplate(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-if="!methodTemplates.length" description="还没有模板，可在新建方法规则时点“存为模板”" :image-size="60" />
    </el-dialog>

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
        <el-table-column label="Owner" width="110">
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
.batch-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}

:global(.rule-dialog .el-dialog__body) {
  max-height: calc(85vh - 140px);
  overflow-y: auto;
}
</style>
