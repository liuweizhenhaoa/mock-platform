<script setup>
import { computed, onUnmounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useAuthStore } from '../store/auth'
import { useProjectStore } from '../store/project'
import { dryRunImport, executeImport, exportProject as exportProjectConfig } from '../api/portability'
import { agentCommand, backendBaseUrl, environmentHint, mockBaseUrl as buildMockBaseUrl } from '../utils/endpoint'
import {
  createEnvironment,
  createProject,
  deleteEnvironment,
  deleteProject,
  disableAgentToken,
  enableAgentToken,
  getProjectTokens,
  getStats,
  listAgents,
  listEnvironments,
  rotateAgentToken,
  setDefaultEnvironment,
  updateEnvironment,
  updateProject
} from '../api/projects'
import { listMethodRules } from '../api/methodRules'
import { updateWebhook } from '../api/collaboration'

const store = useProjectStore()
const auth = useAuthStore()
const router = useRouter()
const isAdmin = computed(() => (auth.user?.roles || []).includes('ROLE_ADMIN'))
const stats = ref(null)
const agents = ref([])
const methodRules = ref([])
const failureKeyword = ref('')
let agentTimer = null

const projectDialog = ref(false)
const editingProject = ref(null)
const projectForm = reactive({ code: '', name: '', description: '', webhookUrl: '' })

const envDialog = ref(false)
const envProject = ref(null)
const environments = ref([])
const envForm = reactive({ code: '', name: '', description: '' })
const envEditDialog = ref(false)
const envEditing = ref(null)
const envEditForm = reactive({ name: '', description: '' })

const tokenDialog = ref(false)
const tokenProject = ref(null)
const tokenSecrets = ref(null)
const tokenLoading = ref(false)
const tokenRemaining = ref(0)
let tokenTimer = null

const importDialog = ref(false)
const importStep = ref(0)
const importFile = ref(null)
const importPreview = ref(null)
const importMode = ref('merge')
const importResult = ref(null)
const importErrors = ref([])
const importLoading = ref(false)
const importFileName = ref('')

const IMPORT_CATEGORY_LABELS = {
  environments: '环境',
  httpRules: 'HTTP 规则',
  methodRules: '方法规则',
  mqTopics: 'MQ Topic',
  mqRules: 'MQ 回复规则'
}
const importCategories = computed(() => {
  const counts = importResult.value?.counts || importPreview.value?.counts || {}
  return Object.entries(IMPORT_CATEGORY_LABELS)
    .filter(([key]) => counts[key])
    .map(([key, label]) => ({ key, label, ...counts[key] }))
})

const projects = computed(() => store.projects)

function clearTokenTimer() {
  if (tokenTimer) {
    clearInterval(tokenTimer)
    tokenTimer = null
  }
}

function hideTokenSecrets() {
  clearTokenTimer()
  tokenSecrets.value = null
  tokenRemaining.value = 0
}

function scheduleTokenHide() {
  clearTokenTimer()
  tokenRemaining.value = 30
  tokenTimer = setInterval(() => {
    tokenRemaining.value -= 1
    if (tokenRemaining.value <= 0) {
      hideTokenSecrets()
    }
  }, 1000)
}

async function loadTokenSecrets(project) {
  if (!project) return
  tokenLoading.value = true
  try {
    const { data } = await getProjectTokens(project.id)
    tokenSecrets.value = data
    scheduleTokenHide()
  } catch (error) {
    hideTokenSecrets()
    ElMessage.error(error.response?.data?.message || '获取 Token 失败')
  } finally {
    tokenLoading.value = false
  }
}

watch(tokenDialog, (open) => {
  if (!open) {
    hideTokenSecrets()
  }
})

function clearAgentTimer() {
  if (agentTimer) {
    clearInterval(agentTimer)
    agentTimer = null
  }
}

onUnmounted(() => {
  hideTokenSecrets()
  clearAgentTimer()
})

const onlineAgents = computed(() => agents.value.filter((agent) => agent.online))
const displayAgent = computed(() => onlineAgents.value[0] || agents.value[0] || null)
const agentState = computed(() => {
  if (!store.currentId) {
    return { label: '未选择项目', type: 'info', detail: '' }
  }
  if (!agents.value.length) {
    return { label: '未接入', type: 'info', detail: '从未上报心跳' }
  }
  if (onlineAgents.value.length) {
    return { label: '在线', type: 'success', detail: `${onlineAgents.value.length} 个 Agent 在线` }
  }
  return { label: '离线', type: 'danger', detail: '心跳超时' }
})
const failedRules = computed(() =>
  methodRules.value.filter((rule) => rule.validationStatus === 'INVALID')
)
const filteredFailedRules = computed(() => {
  const keyword = failureKeyword.value.trim().toLowerCase()
  if (!keyword) return failedRules.value
  return failedRules.value.filter((rule) =>
    [rule.id, rule.className, rule.methodName, rule.validationCode, rule.validationMessage]
      .filter(Boolean)
      .some((value) => String(value).toLowerCase().includes(keyword))
  )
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
  return validationCodeLabels[code] || '校验失败'
}

function formatTime(value) {
  return value ? new Date(value).toLocaleString() : '-'
}

async function loadAgentData(projectId) {
  if (!projectId) {
    agents.value = []
    methodRules.value = []
    return
  }
  try {
    const [agentResponse, ruleResponse] = await Promise.all([
      listAgents(projectId),
      listMethodRules(projectId)
    ])
    if (store.currentId !== projectId) return
    agents.value = agentResponse.data || []
    methodRules.value = ruleResponse.data || []
  } catch (error) {
    if (store.currentId === projectId) {
      agents.value = []
      methodRules.value = []
    }
  }
}

async function refreshAgentData() {
  if (!store.currentId) return
  await loadAgentData(store.currentId)
}

async function loadStats() {
  const id = store.currentId
  if (!id) {
    stats.value = null
    return
  }
  const code = store.currentEnvironmentCode
  try {
    const { data } = await getStats(id, code ? { environment: code } : undefined)
    if (store.currentId === id) stats.value = data
  } catch (error) {
    if (store.currentId === id) stats.value = null
  }
}

watch(
  () => [store.currentId, store.currentEnvironmentId],
  loadStats,
  { immediate: true }
)

watch(
  () => store.currentId,
  async (id) => {
    agents.value = []
    methodRules.value = []
    failureKeyword.value = ''
    clearAgentTimer()
    if (!id) return
    await loadAgentData(id)
    if (store.currentId === id) {
      agentTimer = setInterval(() => loadAgentData(id), 5000)
    }
  },
  { immediate: true }
)

function openCreate() {
  editingProject.value = null
  projectForm.code = ''
  projectForm.name = ''
  projectForm.description = ''
  projectForm.webhookUrl = ''
  projectDialog.value = true
}

function openEdit(project) {
  editingProject.value = project
  projectForm.code = project.code
  projectForm.name = project.name
  projectForm.description = project.description || ''
  projectForm.webhookUrl = project.webhookUrl || ''
  projectDialog.value = true
}

async function saveProject() {
  if (!projectForm.code || !projectForm.name) {
    ElMessage.warning('请填写项目编码和名称')
    return
  }
  let created = null
  const { webhookUrl, ...projectPayload } = projectForm
  if (editingProject.value) {
    await updateProject(editingProject.value.id, projectPayload)
    await updateWebhook(editingProject.value.id, webhookUrl || '')
  } else {
    const { data } = await createProject(projectPayload)
    created = data
    if (created?.id && webhookUrl) {
      await updateWebhook(created.id, webhookUrl)
    }
  }
  projectDialog.value = false
  await store.loadProjects()
  if (created?.id) {
    store.selectProject(created.id)
    await router.replace('/')
  }
  ElMessage.success('保存成功')
}

function resetImport() {
  importStep.value = 0
  importFile.value = null
  importPreview.value = null
  importResult.value = null
  importErrors.value = []
  importMode.value = 'merge'
  importFileName.value = ''
  importLoading.value = false
}

function openImport() {
  resetImport()
  importDialog.value = true
}

function pickImportFile() {
  importInput.value?.click()
}

async function onImportFileChange(event) {
  const file = event.target.files?.[0]
  event.target.value = ''
  if (!file) return
  if (file.size > 20 * 1024 * 1024) {
    importErrors.value = [{ file: 'file', rule: null, field: 'size', message: '文件超过 20MB 限制' }]
    importStep.value = 0
    return
  }
  importFile.value = file
  importFileName.value = `${file.name}（${(file.size / 1024).toFixed(1)} KB）`
  importErrors.value = []
  importLoading.value = true
  try {
    const { data } = await dryRunImport(file)
    importPreview.value = data
    importMode.value = data.projectExists ? 'merge' : 'copy'
    importStep.value = 1
  } catch (error) {
    importPreview.value = null
    importErrors.value = error.response?.data?.errors || []
    importStep.value = 0
  } finally {
    importLoading.value = false
  }
}

async function runImport() {
  if (!importFile.value || !importPreview.value) return
  importLoading.value = true
  importErrors.value = []
  try {
    const mode = importPreview.value.projectExists ? importMode.value : 'copy'
    const { data } = await executeImport(importFile.value, mode)
    importResult.value = data
    importStep.value = 2
    await store.loadProjects()
    store.selectProject(data.projectId)
  } catch (error) {
    importErrors.value = error.response?.data?.errors || []
    importStep.value = importPreview.value ? 1 : 0
  } finally {
    importLoading.value = false
  }
}

async function finishImport() {
  importDialog.value = false
  const projectId = importResult.value?.projectId
  const row = store.projects.find((item) => item.id === projectId)
  if (row) {
    openToken(row)
  }
}

async function downloadExport(project) {
  if (!project) return
  try {
    const { data } = await exportProjectConfig(project.id)
    const blob = data instanceof Blob ? data : new Blob([data], { type: 'application/json' })
    const url = URL.createObjectURL(blob)
    const anchor = document.createElement('a')
    anchor.href = url
    anchor.download = `mock-config-${project.code}.json`
    document.body.appendChild(anchor)
    anchor.click()
    anchor.remove()
    URL.revokeObjectURL(url)
    ElMessage.success('配置已导出（不含 Token 与账号信息）')
  } catch (error) {
    // The shared axios interceptor already shows the server message.
  }
}

const importInput = ref(null)
const importProjectRow = computed(() =>
  store.projects.find((item) => item.id === store.currentId) || null
)

async function removeProject(project) {
  let impact = null
  try {
    const { data } = await getStats(project.id)
    impact = data
  } catch (error) {
    impact = null
  }
  const counts = impact
    ? `HTTP 规则 ${impact.httpRules} 条 · 方法规则 ${impact.methodRules} 条 · 消息 Topic ${impact.mqTopics} 个 · 缓存 Key ${impact.cacheEntries} 个 · 调用日志 ${impact.logs} 条`
    : '影响范围统计暂不可用'
  const { value } = await ElMessageBox.prompt(
    `将永久删除项目「${project.name} (${project.code})」，并级联删除：\n${counts}\n\n此操作不可恢复。请输入项目编码 ${project.code} 确认。`,
    '删除项目',
    {
      type: 'warning',
      confirmButtonText: '永久删除',
      cancelButtonText: '取消',
      inputPlaceholder: project.code,
      inputValidator: (input) => input === project.code || `请输入完整项目编码 ${project.code}`
    }
  ).catch(() => ({ value: null }))
  if (value !== project.code) return
  const deletingCurrent = store.currentId === project.id
  await deleteProject(project.id)
  await store.loadProjects()
  if (deletingCurrent && !store.currentId) {
    router.push('/')
  }
  ElMessage.success('已删除项目')
}

async function openEnvironments(project) {
  envProject.value = project
  envForm.code = ''
  envForm.name = ''
  envForm.description = ''
  envDialog.value = true
  await loadEnvironments()
}

async function loadEnvironments() {
  if (!envProject.value) return
  const { data } = await listEnvironments(envProject.value.id)
  environments.value = data
  if (store.currentId === envProject.value.id) {
    await store.loadEnvironments(envProject.value.id)
  }
}

async function addEnvironment() {
  if (!envForm.code || !envForm.name) {
    ElMessage.warning('请填写环境编码和名称')
    return
  }
  try {
    await createEnvironment(envProject.value.id, { ...envForm })
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '创建环境失败')
    return
  }
  envForm.code = ''
  envForm.name = ''
  envForm.description = ''
  await loadEnvironments()
  ElMessage.success('环境已创建')
}

function editEnvironment(environment) {
  envEditing.value = environment
  envEditForm.name = environment.name
  envEditForm.description = environment.description || ''
  envEditDialog.value = true
}

async function saveEnvironment() {
  if (!envEditForm.name) {
    ElMessage.warning('请填写环境名称')
    return
  }
  try {
    await updateEnvironment(envEditing.value.id, { ...envEditForm })
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '保存环境失败')
    return
  }
  envEditDialog.value = false
  await loadEnvironments()
  ElMessage.success('环境已更新；编码保持不变，引用不会中断')
}

async function makeDefault(environment) {
  await ElMessageBox.confirm(
    `将环境 ${environment.name} (${environment.code}) 设为默认？未携带 X-Mock-Env 的请求会使用它。`,
    '设为默认环境',
    { type: 'warning' }
  )
  await setDefaultEnvironment(environment.id)
  await loadEnvironments()
  ElMessage.success('默认环境已切换')
}

async function removeEnvironment(environment) {
  await ElMessageBox.confirm(`确定删除环境 ${environment.name} (${environment.code}) 吗？`, '删除环境', { type: 'warning' })
  try {
    await deleteEnvironment(environment.id)
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '删除环境失败')
    return
  }
  await loadEnvironments()
  ElMessage.success('环境已删除')
}

function openToken(project) {
  tokenProject.value = project
  tokenDialog.value = true
  hideTokenSecrets()
  loadTokenSecrets(project)
}

async function copyText(text, label) {
  if (!text) return false
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(`${label}已复制`)
    return true
  } catch (error) {
    ElMessage.warning('浏览器阻止了剪贴板，请手动选中复制')
    return false
  }
}

async function copyToken() {
  const ok = await copyText(tokenSecrets.value?.agentToken, 'Agent Token ')
  if (ok) scheduleTokenHide()
}

async function copyMockToken() {
  const ok = await copyText(tokenSecrets.value?.mockToken, 'Mock Token ')
  if (ok) scheduleTokenHide()
}

function copyMockBaseUrl() {
  copyText(mockBaseUrl.value, 'Mock Base URL ')
}

const mockBaseUrl = computed(() => buildMockBaseUrl(tokenProject.value?.code))
const serverBase = backendBaseUrl
const tokenEnvironmentCode = computed(() =>
  tokenProject.value?.id === store.currentId ? store.currentEnvironmentCode : ''
)
const tokenEnvironmentText = computed(() => environmentHint(tokenEnvironmentCode.value))
const tokenAgentCommand = computed(() =>
  agentCommand({ projectCode: tokenProject.value?.code, environmentCode: tokenEnvironmentCode.value })
)

async function refreshTokenProject(projectId) {
  const row = store.projects.find((item) => item.id === projectId) || null
  if (tokenProject.value?.id === projectId) {
    tokenProject.value = row
  }
  if (tokenDialog.value && row) {
    await loadTokenSecrets(row)
  }
}

async function handleTokenCommand(command, project) {
  if (!project) return
  if (command === 'view') {
    openToken(project)
    return
  }
  try {
    if (command === 'rotate') {
      await ElMessageBox.confirm(
        `轮换后 ${project.name} 的旧 Agent Token 会立即失效，所有 Agent 需更新配置。确定轮换吗？`,
        '轮换 Agent Token',
        { type: 'warning', confirmButtonText: '轮换', cancelButtonText: '取消' }
      )
    } else if (command === 'disable') {
      await ElMessageBox.confirm(
        `吊销后 ${project.name} 的 Java Agent 将无法拉取规则或上报命中。确定吊销吗？`,
        '吊销 Agent Token',
        { type: 'warning', confirmButtonText: '吊销', cancelButtonText: '取消' }
      )
    } else if (command === 'enable') {
      await ElMessageBox.confirm(
        `启用后 ${project.name} 当前 Agent Token 立即恢复可用。确定启用吗？`,
        '启用 Agent Token',
        { type: 'info', confirmButtonText: '启用', cancelButtonText: '取消' }
      )
    } else {
      return
    }
  } catch (error) {
    return
  }

  if (command === 'rotate') {
    await rotateAgentToken(project.id)
  } else if (command === 'disable') {
    await disableAgentToken(project.id)
  } else if (command === 'enable') {
    await enableAgentToken(project.id)
  }
  await store.loadProjects()
  await refreshTokenProject(project.id)
  ElMessage.success('Token 状态已更新')
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <h2 class="page-title">项目 / 环境</h2>
      <div class="toolbar">
        <el-button v-if="isAdmin && store.currentId" :disabled="!importProjectRow" @click="downloadExport(importProjectRow)">
          导出当前项目
        </el-button>
        <el-button v-if="isAdmin" @click="openImport">导入配置</el-button>
        <el-button @click="store.loadProjects()">刷新</el-button>
        <el-button type="primary" @click="openCreate">新建项目</el-button>
      </div>
    </div>

    <div v-if="store.currentId" class="muted" style="margin-bottom: 8px">
      统计环境：
      <b v-if="store.currentEnvironment">{{ store.currentEnvironment.name }} ({{ store.currentEnvironment.code }})</b>
      <b v-else>全部环境</b>
      ；MQ 与缓存为项目级，环境不生效。
    </div>

    <el-row v-if="stats" :gutter="12" class="stat-card">
      <el-col :span="4"><el-card shadow="never"><div class="muted">HTTP 规则</div><b>{{ stats.httpRules }}</b></el-card></el-col>
      <el-col :span="4"><el-card shadow="never"><div class="muted">方法规则</div><b>{{ stats.methodRules }}</b></el-card></el-col>
      <el-col :span="4"><el-card shadow="never"><div class="muted">MQ Topic</div><b>{{ stats.mqTopics }}</b></el-card></el-col>
      <el-col :span="4"><el-card shadow="never"><div class="muted">缓存 Key</div><b>{{ stats.cacheEntries }}</b></el-card></el-col>
      <el-col :span="4"><el-card shadow="never"><div class="muted">日志总数</div><b>{{ stats.logs }}</b></el-card></el-col>
      <el-col :span="4"><el-card shadow="never"><div class="muted">命中日志</div><b>{{ stats.matchedLogs }}</b></el-card></el-col>
    </el-row>

    <el-card v-if="store.currentId" class="agent-card" shadow="never">
      <div class="agent-head">
        <div>
          <b>Agent 状态</b>
          <span class="muted">
            最后心跳超过 TTL 判离线；默认 TTL = 3 × heartbeatSeconds，未上报时显示未接入。
          </span>
        </div>
        <div class="toolbar">
          <el-tag :type="agentState.type">{{ agentState.label }}</el-tag>
          <span class="muted">{{ agentState.detail }}</span>
          <el-button size="small" text @click="refreshAgentData">刷新</el-button>
        </div>
      </div>

      <el-alert
        v-if="!agents.length"
        type="info"
        :closable="false"
        title="未接入：从未收到该项目的 Agent 心跳"
        style="margin-top: 10px"
      />
      <template v-else>
        <el-row :gutter="12" class="agent-grid">
          <el-col :span="4">
            <div class="muted">最后心跳</div>
            <b>{{ formatTime(displayAgent.lastHeartbeatAt) }}</b>
            <div class="muted">{{ displayAgent.lastHeartbeatAgeSeconds }} 秒前 / TTL {{ displayAgent.ttlSeconds }} 秒</div>
          </el-col>
          <el-col :span="4">
            <div class="muted">PID / 主机</div>
            <b class="mono">{{ displayAgent.pid ?? '-' }}</b>
            <div class="mono muted">{{ displayAgent.host || '-' }}</div>
          </el-col>
          <el-col :span="4">
            <div class="muted">加载规则数</div>
            <b>{{ displayAgent.loadedRules ?? 0 }}</b>
            <div class="muted">已织入类 {{ displayAgent.instrumentedClasses ?? 0 }}</div>
          </el-col>
          <el-col :span="4">
            <div class="muted">版本 / 环境</div>
            <b class="mono">{{ displayAgent.version || '-' }}</b>
            <div class="muted">环境：{{ displayAgent.environment || '默认' }}</div>
          </el-col>
          <el-col :span="4">
            <div class="muted">最近规则刷新</div>
            <b>{{ formatTime(displayAgent.lastRefreshAt) }}</b>
          </el-col>
          <el-col :span="4">
            <div class="muted">校验失败规则</div>
            <b :class="{ 'danger-text': failedRules.length }">{{ failedRules.length }}</b>
            <div class="muted">{{ agents.length }} 个 Agent 记录</div>
          </el-col>
        </el-row>
        <div v-if="!displayAgent.online" class="agent-offline-reason">
          离线原因：{{ displayAgent.offlineReason === 'NEVER_REPORTED' ? '从未上报' : '心跳超时' }}；
          最后心跳 {{ formatTime(displayAgent.lastHeartbeatAt) }}，超过 {{ displayAgent.ttlSeconds }} 秒未上报。
        </div>
      </template>
    </el-card>

    <el-card v-if="store.currentId" class="agent-card" shadow="never">
      <div class="agent-head">
        <div>
          <b>规则校验失败清单</b>
          <span class="muted">按当前项目过滤；类名与方法来自规则，原因和最后上报来自 Agent。</span>
        </div>
        <el-input
          v-model="failureKeyword"
          placeholder="搜索类名 / 方法 / 原因"
          clearable
          style="width: 280px"
        />
      </div>

      <el-alert
        v-if="!agents.length"
        type="info"
        :closable="false"
        title="Agent 未接入，无法校验；保存规则不受影响，接入后由 Agent 回填结果。"
        style="margin: 10px 0"
      />
      <el-alert
        v-else-if="!onlineAgents.length"
        type="warning"
        :closable="false"
        title="Agent 离线，无法校验；下表仅代表最后一次上报结果，不视为当前通过。"
        style="margin: 10px 0"
      />

      <el-table
        :data="filteredFailedRules"
        border
        size="small"
        empty-text="暂无校验失败规则"
      >
        <el-table-column label="规则 ID" width="90">
          <template #default="{ row }"><span class="mono">#{{ row.id }}</span></template>
        </el-table-column>
        <el-table-column label="类名" min-width="240">
          <template #default="{ row }"><span class="mono">{{ row.className }}</span></template>
        </el-table-column>
        <el-table-column label="方法" width="160">
          <template #default="{ row }"><span class="mono">{{ row.methodName }}</span></template>
        </el-table-column>
        <el-table-column label="原因" min-width="280">
          <template #default="{ row }">
            <el-tag type="danger" size="small">{{ validationCodeLabel(row.validationCode) }}</el-tag>
            <span class="muted" style="margin-left: 8px">{{ row.validationCode }}</span>
            <div class="muted">{{ row.validationMessage }}</div>
          </template>
        </el-table-column>
        <el-table-column label="最后上报" width="190">
          <template #default="{ row }">{{ formatTime(row.validatedAt) }}</template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-table :data="projects" v-loading="store.loading" border>
      <el-table-column label="项目" min-width="200">
        <template #default="{ row }">
          <div>
            <b>{{ row.name }}</b>
            <el-tag v-if="row.id === store.currentId" size="small" type="success" style="margin-left: 8px">当前</el-tag>
          </div>
          <span class="muted mono">{{ row.code }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="description" label="描述" min-width="220" show-overflow-tooltip />
      <el-table-column label="Agent Token" width="200">
        <template #default="{ row }">
          <span class="mono muted">{{ row.agentTokenMasked || '未生成' }}</span>
          <el-tag v-if="!row.agentTokenEnabled" size="small" type="danger" style="margin-left: 6px">已吊销</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="创建时间" width="180">
        <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="520" fixed="right">
        <template #default="{ row }">
          <el-button size="small" type="primary" plain @click="store.selectProject(row.id)">切换</el-button>
          <el-button size="small" @click="openEnvironments(row)">环境</el-button>
          <el-button v-if="isAdmin" size="small" @click="downloadExport(row)">导出</el-button>
          <el-dropdown trigger="click" @command="(command) => handleTokenCommand(command, row)">
            <el-button size="small">Token</el-button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item command="view">查看 / 复制 Token</el-dropdown-item>
                <el-dropdown-item command="rotate">轮换 Agent Token</el-dropdown-item>
                <el-dropdown-item v-if="row.agentTokenDisabled" command="enable">启用 Agent Token</el-dropdown-item>
                <el-dropdown-item v-else command="disable">吊销 Agent Token</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
          <el-button size="small" @click="openEdit(row)">编辑</el-button>
          <el-button size="small" type="danger" plain @click="removeProject(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="projectDialog" :title="editingProject ? '编辑项目' : '新建项目'" width="520px">
      <el-form label-width="90px">
        <el-form-item label="项目编码" required>
          <el-input v-model="projectForm.code" placeholder="DEMO" :disabled="!!editingProject" />
          <div class="muted">用于 Mock 地址 /mock/{项目编码}/**，仅字母数字下划线短横线</div>
        </el-form-item>
        <el-form-item label="项目名称" required>
          <el-input v-model="projectForm.name" placeholder="演示项目" />
        </el-form-item>
        <el-form-item label="描述">
          <el-input v-model="projectForm.description" type="textarea" :rows="2" />
        </el-form-item>
        <el-form-item label="Webhook">
          <el-input v-model="projectForm.webhookUrl" placeholder="https://example.com/hooks/mock" />
          <div class="muted">规则新增/修改/停用/删除时 POST 事件；留空表示不通知。仅 http/https。</div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="projectDialog = false">取消</el-button>
        <el-button type="primary" @click="saveProject">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="envDialog" :title="`环境管理 - ${envProject?.name || ''}`" width="760px">
      <el-alert
        type="info"
        :closable="false"
        title="环境编码创建后不可修改，X-Mock-Env 只识别编码；显示名可随时改名且不影响引用。默认环境不可删除。"
        style="margin-bottom: 12px"
      />
      <el-form :inline="true">
        <el-form-item label="编码">
          <el-input v-model="envForm.code" placeholder="dev" style="width: 120px" />
        </el-form-item>
        <el-form-item label="名称">
          <el-input v-model="envForm.name" placeholder="开发环境" style="width: 150px" />
        </el-form-item>
        <el-form-item label="描述">
          <el-input v-model="envForm.description" placeholder="可选" style="width: 180px" />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" @click="addEnvironment">添加</el-button>
        </el-form-item>
      </el-form>
      <el-table :data="environments" border size="small">
        <el-table-column prop="code" label="编码（不可改）" width="140">
          <template #default="{ row }"><span class="mono">{{ row.code }}</span></template>
        </el-table-column>
        <el-table-column prop="name" label="显示名" width="150" />
        <el-table-column prop="description" label="描述" min-width="180" show-overflow-tooltip />
        <el-table-column label="默认" width="80">
          <template #default="{ row }">
            <el-tag v-if="row.isDefault" size="small" type="success">默认</el-tag>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="更新时间" width="170">
          <template #default="{ row }">{{ formatTime(row.updatedAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="220">
          <template #default="{ row }">
            <el-button size="small" link type="primary" @click="editEnvironment(row)">编辑</el-button>
            <el-button
              v-if="!row.isDefault"
              size="small"
              link
              type="warning"
              @click="makeDefault(row)"
            >设为默认</el-button>
            <el-button
              size="small"
              link
              type="danger"
              :disabled="row.isDefault"
              @click="removeEnvironment(row)"
            >删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-dialog>

    <el-dialog v-model="envEditDialog" :title="`编辑环境 - ${envEditing?.code || ''}`" width="480px">
      <el-alert
        v-if="envEditing"
        type="info"
        :closable="false"
        :title="`编码 ${envEditing.code} 不可修改，改名不会影响 X-Mock-Env 引用。`"
        style="margin-bottom: 12px"
      />
      <el-form label-width="80px">
        <el-form-item label="显示名" required>
          <el-input v-model="envEditForm.name" />
        </el-form-item>
        <el-form-item label="描述">
          <el-input v-model="envEditForm.description" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="envEditDialog = false">取消</el-button>
        <el-button type="primary" @click="saveEnvironment">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="tokenDialog" :title="`Token 管理 - ${tokenProject?.name || ''}`" width="680px">
      <div class="token-block">
        <div class="token-title">
          <span>Agent Token</span>
          <el-tag v-if="tokenProject" :type="tokenProject.agentTokenEnabled ? 'success' : 'danger'" size="small">
            {{ tokenProject.agentTokenEnabled ? '有效' : '已吊销' }}
          </el-tag>
          <span v-if="tokenSecrets && tokenRemaining > 0" class="muted">
            完整 Token {{ tokenRemaining }} 秒后隐藏
          </span>
        </div>
        <p class="muted">
          Java Agent 通过参数 <span class="mono">token=...</span> 传入，请求头 <span class="mono">X-Agent-Token</span>。
        </p>
        <div class="token-row">
          <el-input
            :model-value="tokenSecrets?.agentToken || ''"
            :placeholder="tokenLoading ? '正在获取...' : '已隐藏，点击下方重新获取'"
            readonly
            class="mono"
          />
          <el-button :disabled="!tokenSecrets" @click="copyToken">复制</el-button>
          <el-button :loading="tokenLoading" @click="loadTokenSecrets(tokenProject)">重新获取</el-button>
        </div>
        <div class="token-actions">
          <el-button size="small" type="warning" plain @click="handleTokenCommand('rotate', tokenProject)">轮换</el-button>
          <el-button
            v-if="tokenProject && !tokenProject.agentTokenEnabled"
            size="small"
            type="success"
            plain
            @click="handleTokenCommand('enable', tokenProject)"
          >启用</el-button>
          <el-button
            v-else
            size="small"
            type="danger"
            plain
            @click="handleTokenCommand('disable', tokenProject)"
          >吊销</el-button>
        </div>
      </div>

      <el-divider />

      <div class="token-block">
        <div class="token-title"><span>Mock Token</span></div>
        <p class="muted">
          仅当平台监听非 127.0.0.1（或设置 <span class="mono">mock.require-token=true</span>）时生效；
          请求需带 <span class="mono">X-Mock-Token</span> 或 <span class="mono">?token=</span>。
        </p>
        <div class="token-row">
          <el-input
            :model-value="tokenSecrets?.mockToken || ''"
            :placeholder="tokenLoading ? '正在获取...' : '已隐藏，点击下方重新获取'"
            readonly
            class="mono"
          />
          <el-button :disabled="!tokenSecrets" @click="copyMockToken">复制</el-button>
        </div>
        <div class="token-row" style="margin-top: 8px">
          <el-input :model-value="mockBaseUrl" readonly class="mono" />
          <el-button @click="copyMockBaseUrl">复制地址</el-button>
        </div>
        <p class="muted" style="margin: 8px 0 0">
          接入环境：<span class="mono">{{ tokenEnvironmentText }}</span>；真实后端 <span class="mono">{{ serverBase }}</span>，
          非 loopback 时还需带 <span class="mono">X-Mock-Token</span>。
        </p>
      </div>

      <div class="muted" style="margin-top: 12px">
        Agent 示例：<span class="mono">{{ tokenAgentCommand }}</span>
        （Token 点上方「复制」获取）
      </div>
      <template #footer>
        <el-button @click="tokenDialog = false">关闭</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="importDialog" title="导入配置" width="820px" @closed="resetImport">
      <el-steps :active="importStep" finish-status="success" simple style="margin-bottom: 16px">
        <el-step title="上传文件" />
        <el-step title="预览与冲突处理" />
        <el-step title="导入结果" />
      </el-steps>

      <template v-if="importStep === 0">
        <el-alert
          type="info"
          :closable="false"
          title="仅支持 schemaVersion 1 的 JSON，最大 20MB；只导入项目/环境/规则/Topic 配置，不含 Token、缓存、消息与日志。"
        />
        <el-alert
          type="warning"
          :closable="false"
          style="margin-top: 10px"
          title="导入只会新增或覆盖文件里出现的配置，绝不会删除项目里不在文件中的规则或 Topic；不存在双向同步。"
        />
        <div style="margin-top: 14px">
          <input
            ref="importInput"
            type="file"
            accept=".json,application/json"
            style="display: none"
            @change="onImportFileChange"
          />
          <el-button type="primary" :loading="importLoading" @click="pickImportFile">选择 JSON 文件</el-button>
          <span v-if="importFileName" class="muted" style="margin-left: 10px">{{ importFileName }}</span>
        </div>
        <el-table
          v-if="importErrors.length"
          :data="importErrors"
          border
          size="small"
          empty-text="无错误"
          style="margin-top: 12px"
        >
          <el-table-column prop="file" label="文件" width="150" />
          <el-table-column prop="rule" label="规则" min-width="150" />
          <el-table-column prop="field" label="字段" width="150" />
          <el-table-column prop="message" label="错误" min-width="240" />
        </el-table>
      </template>

      <template v-else-if="importStep === 1 && importPreview">
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="项目编码">
            <span class="mono">{{ importPreview.projectCode }}</span>
            <el-tag v-if="importPreview.projectExists" type="warning" size="small" style="margin-left: 8px">已存在</el-tag>
            <el-tag v-else type="success" size="small" style="margin-left: 8px">新建</el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="项目名称">{{ importPreview.projectName }}</el-descriptions-item>
        </el-descriptions>

        <el-table :data="importCategories" border size="small" style="margin-top: 12px" empty-text="没有可导入的配置">
          <el-table-column prop="label" label="类别" min-width="160" />
          <el-table-column prop="create" label="新增" width="110" />
          <el-table-column prop="update" label="覆盖" width="110" />
          <el-table-column prop="skip" label="跳过" width="110" />
        </el-table>

        <el-alert
          v-if="importPreview.conflicts?.length"
          type="warning"
          :closable="false"
          style="margin-top: 12px"
          title="冲突明细"
        >
          <div v-for="(item, index) in importPreview.conflicts" :key="index">{{ item }}</div>
        </el-alert>

        <div v-if="importPreview.projectExists" style="margin-top: 14px">
          <div style="margin-bottom: 6px"><b>同名项目处理方式</b></div>
          <el-radio-group v-model="importMode">
            <el-radio value="merge">合并到已有项目</el-radio>
            <el-radio value="copy">新建副本（编码 {{ importPreview.suggestedCopyCode }}）</el-radio>
          </el-radio-group>
          <div class="muted" style="margin-top: 6px">
            合并按「环境 code + 规则 name + method/path」匹配；同名环境按 code 合并；默认环境只保留一个，冲突时保留现有默认并在结果中注明。
            合并只新增/覆盖文件内配置，不会删除项目中文件外的规则；如需清理请手动删除。
          </div>
        </div>
        <div v-else class="muted" style="margin-top: 12px">将新建项目 {{ importPreview.projectCode }}，并重新生成 Agent Token。</div>

        <el-table
          v-if="importErrors.length"
          :data="importErrors"
          border
          size="small"
          empty-text="无错误"
          style="margin-top: 12px"
        >
          <el-table-column prop="file" label="文件" width="150" />
          <el-table-column prop="rule" label="规则" min-width="150" />
          <el-table-column prop="field" label="字段" width="150" />
          <el-table-column prop="message" label="错误" min-width="240" />
        </el-table>
      </template>

      <template v-else-if="importStep === 2 && importResult">
        <el-result icon="success" :title="`导入完成：${importResult.projectName} (${importResult.projectCode})`">
          <template #sub-title>
            <span>方式：{{ importResult.mode === 'merge' ? '合并到已有项目' : '新建副本' }}</span>
          </template>
        </el-result>
        <el-table :data="importCategories" border size="small" empty-text="无统计">
          <el-table-column prop="label" label="类别" min-width="160" />
          <el-table-column prop="create" label="新增" width="110" />
          <el-table-column prop="update" label="覆盖" width="110" />
          <el-table-column prop="skip" label="跳过" width="110" />
        </el-table>
        <el-alert
          v-if="importResult.notes?.length"
          type="info"
          :closable="false"
          style="margin-top: 12px"
          title="说明"
        >
          <div v-for="(item, index) in importResult.notes" :key="index">{{ item }}</div>
        </el-alert>
        <el-alert
          v-if="importResult.requiresAgentReattach"
          type="warning"
          :closable="false"
          style="margin-top: 12px"
          title="已重新生成 Agent Token，旧 Token 已失效；请使用新 Token 重新接入 Agent。"
        />
      </template>

      <template #footer>
        <template v-if="importStep === 0">
          <el-button @click="importDialog = false">取消</el-button>
        </template>
        <template v-else-if="importStep === 1">
          <el-button @click="resetImport">重新选择</el-button>
          <el-button type="primary" :loading="importLoading" :disabled="!importPreview?.canImport" @click="runImport">
            开始导入
          </el-button>
        </template>
        <template v-else>
          <el-button type="primary" @click="finishImport">完成并查看新 Token</el-button>
        </template>
      </template>
    </el-dialog>
  </div>
</template>
