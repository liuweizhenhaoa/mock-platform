<script setup>
import { computed, onUnmounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useAuthStore } from '../store/auth'
import { useProjectStore } from '../store/project'
import { dryRunImport, executeImport, exportProject as exportProjectConfig } from '../api/portability'
import { agentCommand, backendBaseUrl, environmentHint, mockBaseUrl as buildMockBaseUrl } from '../utils/endpoint'
import {
  addEnvironmentMember,
  addProjectMember,
  createEnvironment,
  createProject,
  deleteEnvironment,
  deleteProject,
  disableAgentToken,
  enableAgentToken,
  ensurePersonalEnvironment,
  getEnvironmentAgentToken,
  getEnvironmentMockToken,
  getProjectTokens,
  getStats,
  listEnvironmentMembers,
  listEnvironments,
  listProjectMembers,
  removeEnvironmentMember,
  removeProjectMember,
  revokeEnvironmentAgentToken,
  revokeEnvironmentMockToken,
  rotateAgentToken,
  rotateEnvironmentAgentToken,
  rotateEnvironmentMockToken,
  setDefaultEnvironment,
  updateEnvironment,
  updateEnvironmentMember,
  updateProject,
  updateProjectMember
} from '../api/projects'
import { listActivity, updateWebhook } from '../api/collaboration'
import { describeApiError } from '../api/client'
import PageHeader from '../components/ui/PageHeader.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'

const store = useProjectStore()
const auth = useAuthStore()
const router = useRouter()
const isAdmin = computed(() => (auth.user?.roles || []).includes('ROLE_ADMIN'))
const projectKeyword = ref('')
const projectError = ref('')
const projectMeta = reactive({})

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

const memberDialog = ref(false)
const memberProject = ref(null)
const members = ref([])
const memberForm = reactive({ username: '', role: 'EDITOR' })

const grantDialog = ref(false)
const grantProject = ref(null)
const grantEnvironment = ref(null)
const envGrants = ref([])
const grantForm = reactive({ username: '', permission: 'VIEW' })

const canManageProject = (project) => ['OWNER', 'ADMIN'].includes(project?.access)
const isPersonalEnvironment = (environment) => Boolean(environment?.personal)
const accessLabel = (access) =>
  ({ MANAGE: '管理', EDIT: '可写', VIEW: '只读' }[access] || access || '-')
const projectRoleLabel = (project) =>
  canManageProject(project)
    ? (project.access === 'ADMIN' ? 'ADMIN' : '我的')
    : `共享·${project.access || 'MEMBER'}`

const tokenDialog = ref(false)
const tokenProject = ref(null)
const tokenSecrets = ref(null)
const tokenLoading = ref(false)
const tokenRemaining = ref(0)
let tokenTimer = null

const envTokenDialog = ref(false)
const envTokenProject = ref(null)
const envTokenEnvironment = ref(null)
const envTokenSecret = ref(null)
const envTokenLoading = ref(false)
const envTokenRemaining = ref(0)
let envTokenTimer = null
const envAgentTokenSecret = ref(null)
const envAgentTokenLoading = ref(false)
const envAgentTokenRemaining = ref(0)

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
const filteredProjects = computed(() => {
  const keyword = projectKeyword.value.trim().toLowerCase()
  if (!keyword) return projects.value
  return projects.value.filter((project) =>
    [project.name, project.code, project.description].some((value) =>
      String(value || '').toLowerCase().includes(keyword)
    )
  )
})

async function refreshProjects() {
  projectError.value = ''
  try {
    await store.loadProjects()
    await loadProjectMeta()
  } catch (error) {
    projectError.value = describeApiError(error, '项目列表加载失败')
  }
}

async function loadProjectMeta() {
  const list = [...projects.value]
  const ids = new Set(list.map((project) => project.id))
  for (const key of Object.keys(projectMeta)) {
    if (!ids.has(Number(key))) delete projectMeta[key]
  }
  await Promise.all(
    list.map(async (project) => {
      if (!projectMeta[project.id]) {
        projectMeta[project.id] = {
          environments: [],
          stats: null,
          activityAt: '',
          loading: true,
          error: ''
        }
      }
      const entry = projectMeta[project.id]
      entry.loading = true
      entry.error = ''
      const [envResult, statsResult, activityResult] = await Promise.allSettled([
        listEnvironments(project.id),
        getStats(project.id),
        listActivity(project.id, { page: 0, size: 1 })
      ])
      entry.environments = envResult.status === 'fulfilled' ? envResult.value.data || [] : []
      entry.stats = statsResult.status === 'fulfilled' ? statsResult.value.data : null
      const activity = activityResult.status === 'fulfilled' ? activityResult.value.data?.content || [] : []
      entry.activityAt = activity[0]?.createdAt || project.updatedAt || ''
      entry.loading = false
      entry.error = [envResult, statsResult, activityResult].every((result) => result.status === 'rejected')
        ? '概况加载失败'
        : ''
    })
  )
}

watch(
  () => projects.value.map((project) => project.id).join(','),
  () => loadProjectMeta(),
  { immediate: true }
)

async function enterProject(project) {
  try {
    if (project.id !== store.currentId) {
      await store.selectProject(project.id)
    }
  } catch (error) {
    ElMessage.error(describeApiError(error, '切换项目失败'))
    return
  }
  const environment =
    store.currentEnvironment ||
    store.environments.find((item) => item.isDefault) ||
    store.environments[0] ||
    null
  if (!environment) {
    ElMessage.warning('该项目还没有环境，请先创建环境')
    openEnvironments(project)
    return
  }
  store.selectEnvironment(environment.id)
  await router.push(`/p/${project.code}/e/${environment.code}/overview`)
}

function metaOf(project) {
  return projectMeta[project.id] || { environments: [], stats: null, activityAt: '', loading: true, error: '' }
}

function ruleTotal(project) {
  const meta = metaOf(project)
  if (!meta.stats) return null
  return (meta.stats.httpRules || 0) + (meta.stats.methodRules || 0)
}

function ruleBreakdown(project) {
  const meta = metaOf(project)
  if (!meta.stats) return '规则统计不可用'
  return `HTTP ${meta.stats.httpRules || 0} 条 · 方法 ${meta.stats.methodRules || 0} 条`
}

function relativeTime(value) {
  if (!value) return '暂无活动'
  const time = new Date(value).getTime()
  if (!Number.isFinite(time)) return '暂无活动'
  const diff = Date.now() - time
  if (diff < 60 * 1000) return '刚刚'
  if (diff < 60 * 60 * 1000) return `${Math.floor(diff / (60 * 1000))} 分钟前`
  if (diff < 24 * 60 * 60 * 1000) return `${Math.floor(diff / (60 * 60 * 1000))} 小时前`
  if (diff < 7 * 24 * 60 * 60 * 1000) return `${Math.floor(diff / (24 * 60 * 60 * 1000))} 天前`
  return new Date(value).toLocaleDateString()
}

function fullTime(value) {
  return value ? new Date(value).toLocaleString() : '暂无活动'
}

function onProjectCommand(command, row) {
  if (command === 'environments') openEnvironments(row)
  if (command === 'members') openMembers(row)
  if (command === 'token') handleTokenCommand('view', row)
  if (command === 'export') downloadExport(row)
  if (command === 'edit') openEdit(row)
  if (command === 'delete') removeProject(row)
}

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

function clearEnvTokenTimer() {
  if (envTokenTimer) {
    clearInterval(envTokenTimer)
    envTokenTimer = null
  }
}

function hideEnvTokenSecret() {
  clearEnvTokenTimer()
  envTokenSecret.value = null
  envTokenRemaining.value = 0
  envAgentTokenSecret.value = null
  envAgentTokenRemaining.value = 0
}

function scheduleEnvTokenHide() {
  clearEnvTokenTimer()
  envTokenRemaining.value = 30
  envAgentTokenRemaining.value = 30
  envTokenTimer = setInterval(() => {
    envTokenRemaining.value -= 1
    envAgentTokenRemaining.value -= 1
    if (envTokenRemaining.value <= 0 && envAgentTokenRemaining.value <= 0) {
      hideEnvTokenSecret()
    }
  }, 1000)
}

async function openEnvironmentToken(environment) {
  if (!envProject.value || !canManageProject(envProject.value)) return
  envTokenProject.value = envProject.value
  envTokenEnvironment.value = environment
  envTokenDialog.value = true
  await Promise.all([loadEnvironmentToken(), loadEnvironmentAgentToken()])
}

async function loadEnvironmentToken() {
  if (!envTokenProject.value || !envTokenEnvironment.value) return
  envTokenLoading.value = true
  try {
    const { data } = await getEnvironmentMockToken(
      envTokenProject.value.id,
      envTokenEnvironment.value.id
    )
    envTokenSecret.value = data
    scheduleEnvTokenHide()
  } catch (error) {
    hideEnvTokenSecret()
    ElMessage.error(error.response?.data?.message || '获取环境 Token 失败')
  } finally {
    envTokenLoading.value = false
  }
}

async function loadEnvironmentAgentToken() {
  if (!envTokenProject.value || !envTokenEnvironment.value) return
  envAgentTokenLoading.value = true
  try {
    const { data } = await getEnvironmentAgentToken(
      envTokenProject.value.id,
      envTokenEnvironment.value.id
    )
    envAgentTokenSecret.value = data
    scheduleEnvTokenHide()
  } catch (error) {
    envAgentTokenSecret.value = null
    ElMessage.error(error.response?.data?.message || '获取环境 Agent Token 失败')
  } finally {
    envAgentTokenLoading.value = false
  }
}

async function rotateEnvAgentToken() {
  if (!envTokenProject.value || !envTokenEnvironment.value) return
  try {
    await ElMessageBox.confirm(
      `轮换后环境 ${envTokenEnvironment.value.code} 的旧 Agent Token 立即失效；请同步更新该环境的 Agent 配置。确定轮换吗？`,
      '轮换环境 Agent Token',
      { type: 'warning', confirmButtonText: '轮换', cancelButtonText: '取消' }
    )
  } catch (error) {
    return
  }
  try {
    const { data } = await rotateEnvironmentAgentToken(
      envTokenProject.value.id,
      envTokenEnvironment.value.id
    )
    envAgentTokenSecret.value = data
    scheduleEnvTokenHide()
    await loadEnvironments()
    syncEnvTokenEnvironment()
    ElMessage.success('环境 Agent Token 已轮换，旧值立即失效')
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '轮换环境 Agent Token 失败')
  }
}

async function revokeEnvAgentToken() {
  if (!envTokenProject.value || !envTokenEnvironment.value) return
  try {
    await ElMessageBox.confirm(
      `吊销后环境 ${envTokenEnvironment.value.code} 的 Agent Token 立即失效；需要恢复时请轮换出新 Token。确定吊销吗？`,
      '吊销环境 Agent Token',
      { type: 'warning', confirmButtonText: '吊销', cancelButtonText: '取消' }
    )
  } catch (error) {
    return
  }
  try {
    const { data } = await revokeEnvironmentAgentToken(
      envTokenProject.value.id,
      envTokenEnvironment.value.id
    )
    envAgentTokenSecret.value = data
    scheduleEnvTokenHide()
    await loadEnvironments()
    syncEnvTokenEnvironment()
    ElMessage.success('环境 Agent Token 已吊销')
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '吊销环境 Agent Token 失败')
  }
}

async function rotateEnvironmentToken() {
  if (!envTokenProject.value || !envTokenEnvironment.value) return
  try {
    await ElMessageBox.confirm(
      `轮换后环境 ${envTokenEnvironment.value.code} 的旧 Token 立即失效；请同步更新调用方。确定轮换吗？`,
      '轮换环境 Token',
      { type: 'warning', confirmButtonText: '轮换', cancelButtonText: '取消' }
    )
  } catch (error) {
    return
  }
  try {
    const { data } = await rotateEnvironmentMockToken(
      envTokenProject.value.id,
      envTokenEnvironment.value.id
    )
    envTokenSecret.value = data
    scheduleEnvTokenHide()
    await loadEnvironments()
    syncEnvTokenEnvironment()
    ElMessage.success('环境 Token 已轮换，旧值立即失效')
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '轮换环境 Token 失败')
  }
}

async function revokeEnvironmentToken() {
  if (!envTokenProject.value || !envTokenEnvironment.value) return
  try {
    await ElMessageBox.confirm(
      `吊销后环境 ${envTokenEnvironment.value.code} 的 Token 立即失效；需要恢复时请轮换出新 Token。确定吊销吗？`,
      '吊销环境 Token',
      { type: 'warning', confirmButtonText: '吊销', cancelButtonText: '取消' }
    )
  } catch (error) {
    return
  }
  try {
    const { data } = await revokeEnvironmentMockToken(
      envTokenProject.value.id,
      envTokenEnvironment.value.id
    )
    envTokenSecret.value = data
    scheduleEnvTokenHide()
    await loadEnvironments()
    syncEnvTokenEnvironment()
    ElMessage.success('环境 Token 已吊销')
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '吊销环境 Token 失败')
  }
}

function syncEnvTokenEnvironment() {
  if (!envTokenEnvironment.value) return
  const row = environments.value.find((item) => item.id === envTokenEnvironment.value.id)
  if (row) envTokenEnvironment.value = row
}

async function copyEnvToken() {
  const ok = await copyText(envTokenSecret.value?.token, '环境 Token ')
  if (ok) scheduleEnvTokenHide()
}

async function copyEnvAgentToken() {
  const ok = await copyText(envAgentTokenSecret.value?.token, '环境 Agent Token ')
  if (ok) scheduleEnvTokenHide()
}

watch(envTokenDialog, (open) => {
  if (!open) {
    hideEnvTokenSecret()
  }
})

onUnmounted(() => {
  hideTokenSecrets()
  hideEnvTokenSecret()
})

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

async function createPersonalEnvironment() {
  if (!envProject.value) return
  try {
    await ensurePersonalEnvironment(envProject.value.id)
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '创建个人环境失败')
    return
  }
  await loadEnvironments()
  ElMessage.success('个人环境已就绪；只有你与项目 owner 可见')
}

async function openMembers(project) {
  memberProject.value = project
  memberForm.username = ''
  memberForm.role = 'EDITOR'
  memberDialog.value = true
  await loadMembers()
}

async function loadMembers() {
  if (!memberProject.value) return
  const { data } = await listProjectMembers(memberProject.value.id)
  members.value = data || []
}

async function addMember() {
  if (!memberForm.username.trim()) {
    ElMessage.warning('请填写登录用户名')
    return
  }
  try {
    await addProjectMember(memberProject.value.id, {
      username: memberForm.username.trim(),
      role: memberForm.role
    })
  } catch (error) {
    return
  }
  memberForm.username = ''
  await loadMembers()
  ElMessage.success('成员已添加')
}

async function changeMemberRole(member, role) {
  try {
    await updateProjectMember(memberProject.value.id, member.username, {
      username: member.username,
      role
    })
  } catch (error) {
    await loadMembers()
    return
  }
  await loadMembers()
  ElMessage.success('成员角色已更新')
}

async function removeMember(member) {
  await ElMessageBox.confirm(
    `移除成员 ${member.username}？其项目角色与全部环境授权会一并删除。`,
    '移除成员',
    { type: 'warning' }
  )
  try {
    await removeProjectMember(memberProject.value.id, member.username)
  } catch (error) {
    return
  }
  await loadMembers()
  if (grantDialog.value) await loadGrants()
  ElMessage.success('成员已移除')
}

async function openGrants(environment) {
  grantProject.value = envProject.value
  grantEnvironment.value = environment
  grantForm.username = ''
  grantForm.permission = 'VIEW'
  grantDialog.value = true
  await loadGrants()
}

async function loadGrants() {
  if (!grantProject.value || !grantEnvironment.value) return
  const { data } = await listEnvironmentMembers(
    grantProject.value.id,
    grantEnvironment.value.id
  )
  envGrants.value = data || []
}

async function addGrant() {
  if (!grantForm.username.trim()) {
    ElMessage.warning('请填写项目成员的用户名')
    return
  }
  try {
    await addEnvironmentMember(grantProject.value.id, grantEnvironment.value.id, {
      username: grantForm.username.trim(),
      permission: grantForm.permission
    })
  } catch (error) {
    return
  }
  grantForm.username = ''
  await loadGrants()
  ElMessage.success('环境授权已添加')
}

async function changeGrant(member, permission) {
  try {
    await updateEnvironmentMember(
      grantProject.value.id,
      grantEnvironment.value.id,
      member.username,
      { username: member.username, permission }
    )
  } catch (error) {
    await loadGrants()
    return
  }
  await loadGrants()
  ElMessage.success('授权已更新')
}

async function removeGrant(member) {
  await ElMessageBox.confirm(`撤销 ${member.username} 对该环境的授权？`, '撤销授权', {
    type: 'warning'
  })
  try {
    await removeEnvironmentMember(
      grantProject.value.id,
      grantEnvironment.value.id,
      member.username
    )
  } catch (error) {
    return
  }
  await loadGrants()
  ElMessage.success('授权已撤销')
}

function openToken(project) {
  if (!canManageProject(project)) return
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
    <PageHeader title="项目与成员" subtitle="进入项目，管理环境、成员与访问凭证">
      <template #actions>
        <el-button v-if="isAdmin" @click="openImport">导入配置</el-button>
        <el-button :loading="store.loading" @click="refreshProjects">刷新</el-button>
        <el-button type="primary" @click="openCreate">新建项目</el-button>
      </template>
    </PageHeader>

    <ErrorState v-if="projectError" title="项目列表加载失败" :message="projectError" @retry="refreshProjects" />

    <div v-if="projects.length" class="projects-toolbar">
      <el-input
        v-model="projectKeyword"
        placeholder="搜索项目名称、编码或描述"
        clearable
        class="project-search"
      />
      <span class="muted">{{ filteredProjects.length }} / {{ projects.length }} 个项目</span>
    </div>

    <LoadingSkeleton v-if="store.loading && !projects.length" :rows="5" />
    <EmptyState
      v-else-if="!projects.length"
      title="还没有项目"
      description="创建第一个项目，配置 Mock 规则、环境与成员；已有配置也可以直接导入。"
    >
      <template #actions>
        <el-button type="primary" @click="openCreate">新建项目</el-button>
        <el-button v-if="isAdmin" @click="openImport">导入配置</el-button>
      </template>
    </EmptyState>
    <EmptyState
      v-else-if="!filteredProjects.length"
      title="没有匹配的项目"
      description="换个关键词，或清空搜索条件。"
    >
      <template #actions>
        <el-button @click="projectKeyword = ''">清空搜索</el-button>
      </template>
    </EmptyState>
    <div v-else class="project-grid">
      <article
        v-for="project in filteredProjects"
        :key="project.id"
        class="project-card"
        :class="{ current: project.id === store.currentId }"
      >
        <header class="card-head">
          <div class="card-title">
            <div class="name-line">
              <h3>{{ project.name }}</h3>
              <el-tag v-if="project.id === store.currentId" size="small" type="success" effect="light">当前</el-tag>
            </div>
            <span class="mono code">{{ project.code }}</span>
          </div>
          <div class="card-head-right">
            <el-tag size="small" :type="canManageProject(project) ? 'success' : 'info'" effect="plain">
              {{ projectRoleLabel(project) }}
            </el-tag>
            <el-dropdown trigger="click" @command="(command) => onProjectCommand(command, project)">
              <button type="button" class="more-btn" aria-label="项目操作">···</button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item command="environments">环境管理</el-dropdown-item>
                  <el-dropdown-item v-if="canManageProject(project)" command="members">成员</el-dropdown-item>
                  <el-dropdown-item v-if="canManageProject(project)" command="token">Token</el-dropdown-item>
                  <el-dropdown-item v-if="isAdmin" command="export">导出配置</el-dropdown-item>
                  <el-dropdown-item v-if="canManageProject(project)" command="edit">编辑项目</el-dropdown-item>
                  <el-dropdown-item v-if="canManageProject(project)" command="delete" divided>删除项目</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </div>
        </header>

        <p class="card-desc">{{ project.description || '暂无描述' }}</p>

        <div class="env-chips">
          <template v-if="metaOf(project).loading">
            <span class="env-chip loading">加载中</span>
          </template>
          <template v-else-if="metaOf(project).environments.length">
            <span
              v-for="env in metaOf(project).environments.slice(0, 3)"
              :key="env.id"
              class="env-chip"
              :class="{ default: env.isDefault, personal: env.personal }"
              :title="`${env.name} (${env.code})`"
            >
              {{ env.code }}<span v-if="env.isDefault" class="chip-note">默认</span>
            </span>
            <span v-if="metaOf(project).environments.length > 3" class="env-chip more">
              +{{ metaOf(project).environments.length - 3 }}
            </span>
          </template>
          <span v-else class="env-empty">暂无环境</span>
        </div>

        <div class="card-meta">
          <div class="meta-item">
            <span class="meta-label">规则数</span>
            <span class="meta-value">
              {{ metaOf(project).stats ? ruleTotal(project) : (metaOf(project).loading ? '…' : '—') }}
            </span>
            <span class="meta-sub">
              {{ metaOf(project).stats ? ruleBreakdown(project) : (metaOf(project).error || '统计不可用') }}
            </span>
          </div>
          <div class="meta-item meta-right">
            <span class="meta-label">最近活动</span>
            <span class="meta-value small">
              {{ metaOf(project).loading ? '…' : relativeTime(metaOf(project).activityAt) }}
            </span>
            <span class="meta-sub">
              {{ metaOf(project).activityAt ? fullTime(metaOf(project).activityAt) : '暂无活动记录' }}
            </span>
          </div>
        </div>

        <footer class="card-foot">
          <el-button type="primary" plain @click="enterProject(project)">进入项目</el-button>
          <el-button text @click="openEnvironments(project)">环境</el-button>
          <el-button v-if="canManageProject(project)" text @click="openMembers(project)">成员</el-button>
        </footer>
      </article>
    </div>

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

    <el-dialog
      v-model="envDialog"
      :title="`环境管理 - ${envProject?.name || ''}`"
      width="min(1320px, 96vw)"
    >
      <el-alert
        type="info"
        :closable="false"
        title="环境编码创建后不可修改，X-Mock-Env 只识别编码。共享环境由项目成员按角色访问；个人环境只有你与项目 owner 可见。默认环境不可删除。每个环境有独立 Mock Token，只能用于本环境。"
        style="margin-bottom: 12px"
      />
      <el-form v-if="canManageProject(envProject)" :inline="true">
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
          <el-button type="primary" @click="addEnvironment">添加共享环境</el-button>
        </el-form-item>
      </el-form>
      <div v-else class="muted" style="margin-bottom: 12px">
        共享环境由项目 owner 创建；你可以创建自己的个人环境用于调试。
      </div>
      <el-button
        v-if="!auth.isLocal"
        size="small"
        type="primary"
        plain
        style="margin-bottom: 12px"
        @click="createPersonalEnvironment"
      >创建我的个人环境</el-button>
      <el-table :data="environments" border size="small">
        <el-table-column prop="code" label="编码（不可改）" width="130">
          <template #default="{ row }"><span class="mono">{{ row.code }}</span></template>
        </el-table-column>
        <el-table-column prop="name" label="显示名" width="130" />
        <el-table-column label="类型" width="90">
          <template #default="{ row }">
            <el-tag size="small" :type="isPersonalEnvironment(row) ? 'warning' : 'info'" effect="plain">
              {{ isPersonalEnvironment(row) ? '个人' : '共享' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="Owner" width="110">
          <template #default="{ row }">
            <span class="mono">{{ row.owner || '项目 owner' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="我的权限" width="90">
          <template #default="{ row }">
            <el-tag size="small" :type="row.access === 'MANAGE' ? 'success' : 'info'">
              {{ accessLabel(row.access) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="默认" width="70">
          <template #default="{ row }">
            <el-tag v-if="row.isDefault" size="small" type="success">默认</el-tag>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="Mock Token" width="170">
          <template #default="{ row }">
            <template v-if="canManageProject(envProject)">
              <span class="mono muted">{{ row.mockTokenMasked || '未生成' }}</span>
              <el-tag v-if="row.mockTokenEnabled" size="small" type="success" style="margin-left: 6px">有效</el-tag>
              <el-tag v-else-if="row.mockTokenMasked" size="small" type="danger" style="margin-left: 6px">已吊销</el-tag>
            </template>
            <span v-else class="muted">仅项目 owner 可见</span>
          </template>
        </el-table-column>
        <el-table-column label="Agent Token" width="170">
          <template #default="{ row }">
            <template v-if="canManageProject(envProject)">
              <span class="mono muted">{{ row.agentTokenMasked || '未生成' }}</span>
              <el-tag v-if="row.agentTokenEnabled" size="small" type="success" style="margin-left: 6px">有效</el-tag>
              <el-tag v-else-if="row.agentTokenMasked" size="small" type="danger" style="margin-left: 6px">已吊销</el-tag>
            </template>
            <span v-else class="muted">仅项目 owner 可见</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="300">
          <template #default="{ row }">
            <el-button
              v-if="row.access === 'MANAGE'"
              size="small"
              link
              type="primary"
              @click="editEnvironment(row)"
            >编辑</el-button>
            <el-button
              v-if="canManageProject(envProject)"
              size="small"
              link
              type="primary"
              @click="openEnvironmentToken(row)"
            >Token</el-button>
            <el-button
              v-if="!isPersonalEnvironment(row) && canManageProject(envProject)"
              size="small"
              link
              type="primary"
              @click="openGrants(row)"
            >授权</el-button>
            <el-button
              v-if="!row.isDefault && canManageProject(envProject)"
              size="small"
              link
              type="warning"
              @click="makeDefault(row)"
            >设为默认</el-button>
            <el-button
              v-if="row.access === 'MANAGE'"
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

    <el-dialog v-model="memberDialog" :title="`项目成员 - ${memberProject?.name || ''}`" width="640px">
      <el-alert
        type="info"
        :closable="false"
        title="项目 EDITOR 默认可写全部共享环境，VIEWER 只读；个人环境仅本人与项目 owner 可见。"
        style="margin-bottom: 12px"
      />
      <el-form :inline="true">
        <el-form-item label="用户名">
          <el-input v-model="memberForm.username" placeholder="登录用户名" style="width: 180px" />
        </el-form-item>
        <el-form-item label="角色">
          <el-select v-model="memberForm.role" style="width: 120px">
            <el-option label="EDITOR" value="EDITOR" />
            <el-option label="VIEWER" value="VIEWER" />
          </el-select>
        </el-form-item>
        <el-form-item>
          <el-button type="primary" @click="addMember">添加成员</el-button>
        </el-form-item>
      </el-form>
      <el-table :data="members" border size="small">
        <el-table-column prop="username" label="用户名" min-width="180">
          <template #default="{ row }"><span class="mono">{{ row.username }}</span></template>
        </el-table-column>
        <el-table-column label="角色" width="150">
          <template #default="{ row }">
            <el-select
              v-if="row.role !== 'OWNER'"
              :model-value="row.role"
              size="small"
              @change="(role) => changeMemberRole(row, role)"
            >
              <el-option label="EDITOR" value="EDITOR" />
              <el-option label="VIEWER" value="VIEWER" />
            </el-select>
            <el-tag v-else size="small" type="success">OWNER</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="100">
          <template #default="{ row }">
            <el-button
              v-if="row.role !== 'OWNER'"
              size="small"
              link
              type="danger"
              @click="removeMember(row)"
            >移除</el-button>
            <span v-else class="muted">不可移除</span>
          </template>
        </el-table-column>
      </el-table>
    </el-dialog>

    <el-dialog
      v-model="grantDialog"
      :title="`环境授权 - ${grantEnvironment?.name || ''} (${grantEnvironment?.code || ''})`"
      width="640px"
    >
      <el-alert
        type="info"
        :closable="false"
        title="只对共享环境生效，授权对象必须是项目成员。VIEW 只读，EDIT 可写；授权可覆盖项目角色的默认权限。"
        style="margin-bottom: 12px"
      />
      <el-form :inline="true">
        <el-form-item label="用户名">
          <el-input v-model="grantForm.username" placeholder="项目成员用户名" style="width: 180px" />
        </el-form-item>
        <el-form-item label="权限">
          <el-select v-model="grantForm.permission" style="width: 120px">
            <el-option label="VIEW（只读）" value="VIEW" />
            <el-option label="EDIT（可写）" value="EDIT" />
          </el-select>
        </el-form-item>
        <el-form-item>
          <el-button type="primary" @click="addGrant">添加授权</el-button>
        </el-form-item>
      </el-form>
      <el-table :data="envGrants" border size="small">
        <el-table-column prop="username" label="用户名" min-width="180">
          <template #default="{ row }"><span class="mono">{{ row.username }}</span></template>
        </el-table-column>
        <el-table-column label="权限" width="150">
          <template #default="{ row }">
            <el-select
              :model-value="row.permission"
              size="small"
              @change="(permission) => changeGrant(row, permission)"
            >
              <el-option label="VIEW" value="VIEW" />
              <el-option label="EDIT" value="EDIT" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="100">
          <template #default="{ row }">
            <el-button size="small" link type="danger" @click="removeGrant(row)">撤销</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-dialog>

    <el-dialog
      v-model="envTokenDialog"
      :title="`环境 Token - ${envTokenEnvironment?.code || ''}`"
      width="640px"
    >
      <el-alert
        v-if="envTokenEnvironment?.isDefault"
        type="warning"
        :closable="false"
        title="兼容期内旧项目 Token 仍可使用：Mock 旧 Token 只映射默认环境，Agent 旧 Token 可写全部环境。新接入请使用下面的环境 Token。"
        style="margin-bottom: 12px"
      />
      <el-descriptions :column="2" border size="small" style="margin-bottom: 12px">
        <el-descriptions-item label="环境">
          <span class="mono">{{ envTokenEnvironment?.code }}</span>
          <span class="muted" style="margin-left: 6px">{{ envTokenEnvironment?.name }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="归属">
          <span class="mono">{{ envTokenEnvironment?.owner || '项目 owner' }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="类型">
          {{ isPersonalEnvironment(envTokenEnvironment) ? '个人环境' : '共享环境' }}
        </el-descriptions-item>
        <el-descriptions-item label="Mock Token 状态">
          <el-tag v-if="envTokenSecret?.enabled" size="small" type="success">有效</el-tag>
          <el-tag v-else-if="envTokenSecret" size="small" type="danger">已吊销</el-tag>
          <span v-else class="muted">加载中</span>
        </el-descriptions-item>
        <el-descriptions-item label="Agent Token 状态">
          <el-tag v-if="envAgentTokenSecret?.enabled" size="small" type="success">有效</el-tag>
          <el-tag v-else-if="envAgentTokenSecret" size="small" type="danger">已吊销</el-tag>
          <span v-else class="muted">加载中</span>
        </el-descriptions-item>
      </el-descriptions>

      <div class="token-block">
        <div class="token-title">
          <span>环境 Mock Token</span>
          <span v-if="envTokenSecret && envTokenRemaining > 0" class="muted">
            完整 Token {{ envTokenRemaining }} 秒后隐藏
          </span>
        </div>
        <p class="muted">
          仅接受本环境：请求头 <span class="mono">X-Mock-Token</span> 或 <span class="mono">?token=</span>，
          非默认环境还需带 <span class="mono">X-Mock-Env: {{ envTokenEnvironment?.code }}</span>。
          跨环境使用会返回 401。
        </p>
        <div class="token-row">
          <el-input
            :model-value="envTokenSecret?.token || ''"
            :placeholder="envTokenLoading ? '正在获取...' : '已隐藏，点击重新获取'"
            readonly
            class="mono"
          />
          <el-button :disabled="!envTokenSecret" @click="copyEnvToken">复制</el-button>
          <el-button :loading="envTokenLoading" @click="loadEnvironmentToken">重新获取</el-button>
        </div>
        <div class="token-actions">
          <el-button size="small" type="warning" plain @click="rotateEnvironmentToken">轮换</el-button>
          <el-button
            size="small"
            type="danger"
            plain
            :disabled="!envTokenSecret?.enabled"
            @click="revokeEnvironmentToken"
          >吊销</el-button>
        </div>
      </div>

      <div class="token-block" style="margin-top: 16px">
        <div class="token-title">
          <span>环境 Agent Token</span>
          <span v-if="envAgentTokenSecret && envAgentTokenRemaining > 0" class="muted">
            完整 Token {{ envAgentTokenRemaining }} 秒后隐藏
          </span>
        </div>
        <p class="muted">
          Java Agent 用该环境的 Token 上报：<span class="mono">X-Agent-Token</span> 或 <span class="mono">?token=</span>，
          上报体/查询参数中的 <span class="mono">environment</span> 必须指向本环境，跨环境上报返回 401。
        </p>
        <div class="token-row">
          <el-input
            :model-value="envAgentTokenSecret?.token || ''"
            :placeholder="envAgentTokenLoading ? '正在获取...' : '已隐藏，点击重新获取'"
            readonly
            class="mono"
          />
          <el-button :disabled="!envAgentTokenSecret" @click="copyEnvAgentToken">复制</el-button>
          <el-button :loading="envAgentTokenLoading" @click="loadEnvironmentAgentToken">重新获取</el-button>
        </div>
        <div class="token-actions">
          <el-button size="small" type="warning" plain @click="rotateEnvAgentToken">轮换</el-button>
          <el-button
            size="small"
            type="danger"
            plain
            :disabled="!envAgentTokenSecret?.enabled"
            @click="revokeEnvAgentToken"
          >吊销</el-button>
        </div>
      </div>
      <p class="muted" style="margin-top: 12px">
        轮换后旧值立即失效并生成新 Token；吊销后该环境必须轮换才能恢复访问。Agent 旧项目 Token 兼容至 2027-06-30（可写全部环境）。
      </p>
      <template #footer>
        <el-button @click="envTokenDialog = false">关闭</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="tokenDialog" :title="`Token 管理 - ${tokenProject?.name || ''}`" width="680px">
      <div class="token-block">
        <div class="token-title">
          <span>项目 Agent Token</span>
          <el-tag v-if="tokenSecrets?.agentTokenDeprecated" size="small" type="warning">Deprecated · 兼容期</el-tag>
          <el-tag v-if="tokenProject" :type="tokenProject.agentTokenEnabled ? 'success' : 'danger'" size="small">
            {{ tokenProject.agentTokenEnabled ? '有效' : '已吊销' }}
          </el-tag>
          <span v-if="tokenSecrets && tokenRemaining > 0" class="muted">
            完整 Token {{ tokenRemaining }} 秒后隐藏
          </span>
        </div>
        <p class="muted">
          Java Agent 通过参数 <span class="mono">token=...</span> 传入，请求头 <span class="mono">X-Agent-Token</span>。
          兼容期内该旧 Token 仍可写本项目的全部环境；新接入请使用「环境管理」中各环境的独立 Agent Token。
          使用旧 Token 时响应带 <span class="mono">X-Agent-Token-Mode: LEGACY_PROJECT_ALL_ENV</span> 和
          <span class="mono">X-Agent-Token-Deprecated: true</span>。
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
        <div class="token-title">
          <span>项目 Mock Token</span>
          <el-tag v-if="tokenSecrets?.mockTokenDeprecated" size="small" type="warning">Deprecated · 兼容期</el-tag>
        </div>
        <p class="muted">
          旧项目级凭证：仅当平台监听非 127.0.0.1（或设置
          <span class="mono">mock.require-token=true</span>）时生效，且只映射到默认环境。
          新接入请使用「环境管理」中每个环境的独立 Token。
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
          使用旧项目 Token 时响应会带 <span class="mono">X-Mock-Token-Mode: LEGACY_PROJECT_DEFAULT_ENV</span>，
          调用日志诊断也标记 <span class="mono">tokenDeprecated=true</span>。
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

<style scoped>
.projects-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--mp-space-3);
  margin-bottom: var(--mp-space-3);
}

.project-search {
  width: 320px;
  max-width: 100%;
}

.project-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(340px, 1fr));
  gap: var(--mp-space-4);
}

.project-card {
  display: flex;
  flex-direction: column;
  min-height: 248px;
  padding: var(--mp-space-4);
  background: var(--mp-surface);
  border: 1px solid var(--mp-border-light);
  border-radius: var(--mp-radius-lg);
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
}

.project-card:hover {
  border-color: var(--mp-border);
  box-shadow: var(--mp-shadow-popover);
}

.project-card.current {
  border-color: var(--mp-primary);
}

.card-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--mp-space-2);
}

.card-title {
  min-width: 0;
}

.name-line {
  display: flex;
  align-items: center;
  gap: var(--mp-space-2);
  min-width: 0;
}

.name-line h3 {
  margin: 0;
  font-size: var(--mp-font-md);
  line-height: var(--mp-line-md);
  font-weight: 600;
  color: var(--mp-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.code {
  display: inline-block;
  margin-top: 2px;
  font-size: var(--mp-font-xs);
  line-height: var(--mp-line-xs);
  color: var(--mp-text-tertiary);
}

.card-head-right {
  display: flex;
  align-items: center;
  gap: var(--mp-space-1);
  flex: none;
}

.more-btn {
  padding: 2px 6px;
  border: none;
  border-radius: var(--mp-radius-sm);
  background: none;
  color: var(--mp-text-tertiary);
  font-size: var(--mp-font-md);
  line-height: 1;
  cursor: pointer;
}

.more-btn:hover {
  background: var(--mp-surface-hover);
  color: var(--mp-text);
}

.card-desc {
  margin: var(--mp-space-2) 0 0;
  min-height: 40px;
  font-size: var(--mp-font-sm);
  line-height: var(--mp-line-sm);
  color: var(--mp-text-secondary);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.env-chips {
  display: flex;
  flex-wrap: wrap;
  gap: var(--mp-space-1);
  margin-top: var(--mp-space-3);
  min-height: 24px;
}

.env-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 1px 8px;
  border: 1px solid var(--mp-border-light);
  border-radius: 999px;
  background: var(--mp-surface-hover);
  font-family: var(--mp-font-mono);
  font-size: var(--mp-font-xs);
  line-height: 18px;
  color: var(--mp-text-secondary);
}

.env-chip.default {
  background: var(--mp-primary-soft);
  border-color: var(--mp-primary-soft);
  color: var(--mp-primary);
}

.env-chip.personal {
  background: var(--mp-warning-soft);
  border-color: var(--mp-warning-soft);
  color: var(--mp-warning);
}

.env-chip.loading {
  background: transparent;
  border-style: dashed;
  color: var(--mp-text-tertiary);
}

.chip-note {
  font-family: var(--mp-font-family);
  font-size: 10px;
}

.env-empty {
  font-size: var(--mp-font-xs);
  color: var(--mp-text-tertiary);
}

.card-meta {
  display: flex;
  justify-content: space-between;
  gap: var(--mp-space-3);
  margin-top: var(--mp-space-4);
  padding-top: var(--mp-space-3);
  border-top: 1px dashed var(--mp-border-light);
}

.meta-item {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.meta-right {
  align-items: flex-end;
  text-align: right;
}

.meta-label {
  font-size: var(--mp-font-xs);
  line-height: var(--mp-line-xs);
  color: var(--mp-text-tertiary);
}

.meta-value {
  font-family: var(--mp-font-mono);
  font-size: var(--mp-font-lg);
  line-height: var(--mp-line-lg);
  font-weight: 600;
  color: var(--mp-text);
}

.meta-value.small {
  font-family: var(--mp-font-family);
  font-size: var(--mp-font-sm);
  line-height: var(--mp-line-sm);
}

.meta-sub {
  max-width: 220px;
  font-size: var(--mp-font-xs);
  line-height: var(--mp-line-xs);
  color: var(--mp-text-tertiary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.card-foot {
  display: flex;
  align-items: center;
  gap: var(--mp-space-1);
  margin-top: var(--mp-space-4);
}

.card-foot .el-button + .el-button {
  margin-left: 0;
}

.muted {
  color: var(--mp-text-tertiary);
}

.mono {
  font-family: var(--mp-font-mono);
}
</style>
