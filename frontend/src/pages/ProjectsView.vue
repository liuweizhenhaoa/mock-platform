<script setup>
import { computed, nextTick, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from '../element'
import { useAuthStore } from '../store/auth'
import { useProjectStore } from '../store/project'
import { dryRunImport, executeImport, exportProject as exportProjectConfig } from '../api/portability'
import {
  addEnvironmentMember,
  addProjectMember,
  cloneEnvironment,
  cloneProject,
  createEnvironment,
  createProject,
  deleteEnvironment,
  deleteProject,
  ensurePersonalEnvironment,
  getStats,
  listEnvironmentMembers,
  listEnvironments,
  listProjectMembers,
  removeEnvironmentMember,
  removeProjectMember,
  setDefaultEnvironment,
  updateEnvironment,
  updateEnvironmentMember,
  updateProject,
  updateProjectMember
} from '../api/projects'
import { listActivity, updateWebhook } from '../api/collaboration'
import { describeApiError } from '../api/client'
import { formatDate, formatDateTime } from '../utils/time'
import PageHeader from '../components/ui/PageHeader.vue'
import PtBadge from '../components/ui/PtBadge.vue'
import PtIcon from '../components/ui/PtIcon.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'
import { actorLabel } from '../utils/actor'
import { confirmAction, promptAction } from '../utils/confirm'

const store = useProjectStore()
const auth = useAuthStore()
const route = useRoute()
const router = useRouter()
const isAdmin = computed(() => (auth.user?.roles || []).includes('ROLE_ADMIN'))
const projectKeyword = ref('')
const projectError = ref('')
const projectMeta = reactive({})

const projectDialog = ref(false)
const editingProject = ref(null)
const projectForm = reactive({ code: '', name: '', description: '', webhookUrl: '' })
const createStarterEnvironments = ref(false)
const projectSaving = ref(false)
const projectFormErrors = reactive({ code: '', name: '', description: '', webhookUrl: '' })
const codeInputRef = ref(null)
const nameInputRef = ref(null)
const webhookInputRef = ref(null)
// Set when the project row was created but the Webhook write failed. The project
// already exists, so the banner reopens edit mode instead of a second create.
const webhookNotice = ref(null)

const envDialog = ref(false)
const envProject = ref(null)
const environments = ref([])
const envForm = reactive({ code: '', name: '', description: '', production: false })
const envProductionTouched = ref(false)
const envEditDialog = ref(false)
const envEditing = ref(null)
const envEditForm = reactive({ name: '', description: '', production: false })

const projectBaseline = ref('')
const envEditBaseline = ref('')

function projectFormSnapshot() {
  return JSON.stringify({
    code: projectForm.code,
    name: projectForm.name,
    description: projectForm.description,
    webhookUrl: projectForm.webhookUrl,
    starter: createStarterEnvironments.value,
    editingId: editingProject.value?.id ?? null
  })
}

const projectDirty = computed(() =>
  projectDialog.value && projectBaseline.value !== '' && projectFormSnapshot() !== projectBaseline.value
)

function envEditSnapshot() {
  return JSON.stringify({
    name: envEditForm.name,
    description: envEditForm.description,
    production: envEditForm.production
  })
}

const envEditDirty = computed(() =>
  envEditDialog.value && envEditBaseline.value !== '' && envEditSnapshot() !== envEditBaseline.value
)

let confirmingProjectDiscard = false
let confirmingEnvEditDiscard = false

async function confirmProjectDiscard() {
  if (!projectDirty.value) return true
  if (confirmingProjectDiscard) return false
  confirmingProjectDiscard = true
  try {
    return await confirmAction('当前项目有未保存的修改，关闭后将丢弃。', '未保存的修改', {
      type: 'warning',
      confirmButtonText: '放弃修改',
      cancelButtonText: '继续编辑'
    })
  } finally {
    confirmingProjectDiscard = false
  }
}

async function cancelProjectDialog() {
  if (projectSaving.value) return
  if (!(await confirmProjectDiscard())) return
  projectDialog.value = false
}

async function handleProjectClose(done) {
  if (projectSaving.value) return
  if (!(await confirmProjectDiscard())) return
  done()
}

async function confirmEnvEditDiscard() {
  if (!envEditDirty.value) return true
  if (confirmingEnvEditDiscard) return false
  confirmingEnvEditDiscard = true
  try {
    return await confirmAction('当前环境有未保存的修改，关闭后将丢弃。', '未保存的修改', {
      type: 'warning',
      confirmButtonText: '放弃修改',
      cancelButtonText: '继续编辑'
    })
  } finally {
    confirmingEnvEditDiscard = false
  }
}

async function cancelEnvEditDialog() {
  if (!(await confirmEnvEditDiscard())) return
  envEditDialog.value = false
}

async function handleEnvEditClose(done) {
  if (!(await confirmEnvEditDiscard())) return
  done()
}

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
const projectInitial = (project) => String(project?.code || project?.name || 'P').slice(0, 2).toUpperCase()
const isPersonalEnvironment = (environment) => Boolean(environment?.personal)
const isProductionCode = (code) => ['prod', 'production'].includes(String(code || '').trim().toLowerCase())
const isProductionEnvironment = (environment) => environment?.production === true

// The backend derives production from the code only when no explicit flag is stored. Mirror the
// same convenience here: typing prod/production pre-selects the switch unless the user overrode it.
watch(
  () => envForm.code,
  (code) => {
    if (!envProductionTouched.value) envForm.production = isProductionCode(code)
  }
)

function onEnvProductionChange() {
  envProductionTouched.value = true
}
const accessLabel = (access) =>
  ({ MANAGE: '管理', EDIT: '可写', VIEW: '只读' }[access] || access || '-')
const projectRoleLabel = (project) =>
  canManageProject(project)
    ? (project.access === 'ADMIN' ? 'ADMIN' : '我的')
    : `共享·${project.access || 'MEMBER'}`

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
  return formatDate(value)
}

function fullTime(value) {
  return value ? formatDateTime(value) : '暂无活动'
}

// Environment responses carry updatedAt plus the audit field updatedBy; rows last changed
// before audit columns existed have no writer yet and fall back to the environment owner.
function formatEnvTime(value) {
  return value ? formatDateTime(value) : '-'
}

function envOperator(environment) {
  if (environment?.updatedBy) return actorLabel(environment.updatedBy)
  return `${actorLabel(environment?.owner)}（owner）`
}

function hasEnvKeyUpdates(environment) {
  return Boolean(environment?.mockTokenUpdatedAt || environment?.agentTokenUpdatedAt)
}

function onProjectCommand(command, row) {
  if (command === 'environments') openEnvironments(row)
  if (command === 'members') openMembers(row)
  if (command === 'export') downloadExport(row)
  if (command === 'clone') cloneProjectRow(row)
  if (command === 'edit') openEdit(row)
  if (command === 'delete') removeProject(row)
}

async function cloneProjectRow(project) {
  if (!(await confirmAction(
    `复制项目「${project.name}」？将新建一个项目，包含全部环境与 Mock 配置；` +
      '复制出的规则默认停用，令牌、授权、Cache、消息与日志不复制。',
    '复制项目',
    { type: 'info', confirmButtonText: '复制' }
  ))) return
  try {
    const { data } = await cloneProject(project.id)
    await refreshProjects()
    ElMessage.success(`已复制为项目「${data.projectName}」（${data.projectCode}）`)
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '复制项目失败')
  }
}

async function cloneEnvironmentRow(environment) {
  if (!(await confirmAction(
    `复制环境「${environment.name} (${environment.code})」？副本编码自动加 -copy，` +
      '并复制其中的 HTTP 规则（保持原启停状态）；令牌与授权不复制。',
    '复制环境',
    { type: 'info', confirmButtonText: '复制' }
  ))) return
  try {
    const { data } = await cloneEnvironment(environment.id)
    await loadEnvironments()
    ElMessage.success(`已复制为环境「${data.name}」（${data.code}）`)
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '复制环境失败')
  }
}


const PROJECT_CODE_PATTERN = /^[A-Za-z0-9_-]+$/

function clearProjectFormErrors() {
  projectFormErrors.code = ''
  projectFormErrors.name = ''
  projectFormErrors.description = ''
  projectFormErrors.webhookUrl = ''
}

function focusProjectField(field) {
  nextTick(() => {
    const refs = { code: codeInputRef, name: nameInputRef, webhookUrl: webhookInputRef }
    refs[field]?.value?.focus?.()
  })
}

/**
 * Validates everything the backend validates (plus the HTTPS/HTTP Webhook rule)
 * before the first write, so a bad field can never leave a half-created project.
 */
function validateProjectForm() {
  clearProjectFormErrors()
  const code = projectForm.code.trim()
  const name = projectForm.name.trim()
  const description = projectForm.description.trim()
  const webhook = projectForm.webhookUrl.trim()
  let firstInvalid = ''

  if (!code) projectFormErrors.code = '项目编码必填，例如 PAY'
  else if (code.length > 64) projectFormErrors.code = '项目编码最多 64 个字符'
  else if (!PROJECT_CODE_PATTERN.test(code)) {
    projectFormErrors.code = '项目编码只能包含字母、数字、下划线或短横线'
  }
  if (!name) projectFormErrors.name = '项目名称必填，例如 支付联调'
  else if (name.length > 128) projectFormErrors.name = '项目名称最多 128 个字符'

  if (description.length > 512) projectFormErrors.description = '描述最多 512 个字符'

  if (webhook) {
    if (!/^https?:\/\//i.test(webhook)) {
      projectFormErrors.webhookUrl = 'Webhook 必须以 http:// 或 https:// 开头；留空表示不通知'
    } else if (webhook.length > 1024) {
      projectFormErrors.webhookUrl = 'Webhook 最多 1024 个字符'
    }
  }

  firstInvalid = projectFormErrors.code
    ? 'code'
    : projectFormErrors.name
      ? 'name'
      : projectFormErrors.description
        ? ''
        : projectFormErrors.webhookUrl
          ? 'webhookUrl'
          : ''
  if (firstInvalid) focusProjectField(firstInvalid)
  return !projectFormErrors.code
    && !projectFormErrors.name
    && !projectFormErrors.description
    && !projectFormErrors.webhookUrl
}

function serverFieldOf(error) {
  const message = describeApiError(error, '')
  if (/code.*(exists|已存在)|编码.*已存在/i.test(message)) return 'code'
  if (/webhook/i.test(message)) return 'webhookUrl'
  if (/name|名称/i.test(message)) return 'name'
  return ''
}

function openCreate() {
  editingProject.value = null
  projectForm.code = ''
  projectForm.name = ''
  projectForm.description = ''
  projectForm.webhookUrl = ''
  createStarterEnvironments.value = false
  clearProjectFormErrors()
  projectBaseline.value = projectFormSnapshot()
  projectDialog.value = true
  focusProjectField('code')
}

function openEdit(project) {
  editingProject.value = project
  projectForm.code = project.code
  projectForm.name = project.name
  projectForm.description = project.description || ''
  projectForm.webhookUrl = project.webhookUrl || ''
  createStarterEnvironments.value = false
  clearProjectFormErrors()
  projectBaseline.value = projectFormSnapshot()
  projectDialog.value = true
}

function fixWebhookNotice() {
  const notice = webhookNotice.value
  if (!notice?.project) return
  editingProject.value = notice.project
  projectForm.code = notice.project.code || ''
  projectForm.name = notice.project.name || ''
  projectForm.description = notice.project.description || ''
  projectForm.webhookUrl = notice.webhookUrl || ''
  clearProjectFormErrors()
  projectFormErrors.webhookUrl = notice.message
  projectBaseline.value = projectFormSnapshot()
  projectDialog.value = true
  focusProjectField('webhookUrl')
}

async function saveProject() {
  if (projectSaving.value) return
  if (!validateProjectForm()) {
    ElMessage.warning('请先补全标红的字段')
    return
  }
  const payload = {
    code: projectForm.code.trim(),
    name: projectForm.name.trim(),
    description: projectForm.description.trim()
  }
  const webhook = projectForm.webhookUrl.trim()
  projectSaving.value = true
  try {
    if (editingProject.value) {
      try {
        await updateProject(editingProject.value.id, payload, { skipGlobalError: true })
      } catch (error) {
        const field = serverFieldOf(error) || 'name'
        projectFormErrors[field] = describeApiError(error, '项目保存失败')
        ElMessage.error(projectFormErrors[field])
        focusProjectField(field)
        return
      }
      try {
        await updateWebhook(editingProject.value.id, webhook, { skipGlobalError: true })
      } catch (error) {
        projectFormErrors.webhookUrl = describeApiError(error, 'Webhook 保存失败')
        ElMessage.error('项目信息已保存，Webhook 保存失败；按提示修正后再保存')
        focusProjectField('webhookUrl')
        await refreshProjects()
        return
      }
      projectDialog.value = false
      await refreshProjects()
      ElMessage.success('项目已更新')
      return
    }

    let created = null
    try {
      const { data } = await createProject(payload, { skipGlobalError: true })
      created = data
    } catch (error) {
      const field = serverFieldOf(error)
      const message = describeApiError(error, '创建项目失败')
      if (field) {
        projectFormErrors[field] = message
        focusProjectField(field)
      }
      ElMessage.error(message)
      return
    }

    // The project now exists. Switch to edit mode before touching Webhook so a
    // retry can only update this row and can never create a duplicate.
    editingProject.value = created
    let webhookError = ''
    if (webhook) {
      try {
        await updateWebhook(created.id, webhook, { skipGlobalError: true })
      } catch (error) {
        webhookError = describeApiError(error, 'Webhook 保存失败')
      }
    }

    // Optional starter environments go through the same public endpoint as manual
    // creation, so codes, permissions and validation stay identical.
    const starterEnvironments = createStarterEnvironments.value
      ? [
          { code: 'dev', name: '开发环境' },
          { code: 'test', name: '测试环境' }
        ]
      : []
    const createdEnvironmentCodes = []
    const failedEnvironments = []
    for (const item of starterEnvironments) {
      try {
        await createEnvironment(created.id, {
          ...item,
          description: '创建项目时自动生成',
          production: false
        })
        createdEnvironmentCodes.push(item.code)
      } catch (error) {
        failedEnvironments.push(`${item.code}：${describeApiError(error, '环境创建失败')}`)
      }
    }
    createStarterEnvironments.value = false

    projectDialog.value = false
    webhookNotice.value = null
    await refreshProjects()
    if (created?.id) {
      try {
        await store.selectProject(created.id)
      } catch (error) {
        // The list is already refreshed; entering the project can be retried from the card.
      }
    }

    if (webhookError) {
      webhookNotice.value = { project: created, webhookUrl: webhook, message: webhookError }
      ElMessage.error(`项目「${created.name}」已创建，Webhook 保存失败：${webhookError}`)
      return
    }

    if (failedEnvironments.length) {
      ElMessage.warning(
        `项目「${created.name}」已创建，但环境创建失败：${failedEnvironments.join('；')}。可在「环境」里手动补建。`
      )
      await router.replace('/')
      return
    }

    const environmentNote = createdEnvironmentCodes.length
      ? `，已创建 ${createdEnvironmentCodes.join(' / ')} 环境`
      : ''
    ElMessage.success(`项目「${created.name}」已创建${environmentNote}`)
    await router.replace('/')
  } finally {
    projectSaving.value = false
  }
}

// The onboarding "新建项目" step lands on /projects?new=1. Open the dialog in
// place and drop the marker so a refresh does not reopen it.
watch(
  () => route.query.new,
  (value) => {
    if (value !== '1') return
    openCreate()
    router.replace({ path: '/projects' })
  },
  { immediate: true }
)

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
    ElMessage.success('配置已导出（不含账号信息）')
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
  const value = await promptAction(
    `将永久删除项目「${project.name} (${project.code})」，并级联删除：\n${counts}\n\n此操作不可恢复。请输入项目编码 ${project.code} 确认。`,
    '删除项目',
    {
      type: 'warning',
      confirmButtonText: '永久删除',
      cancelButtonText: '取消',
      inputPlaceholder: project.code,
      inputValidator: (input) => input === project.code || `请输入完整项目编码 ${project.code}`
    }
  )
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
  envForm.production = false
  envProductionTouched.value = false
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
  envForm.production = false
  envProductionTouched.value = false
  await loadEnvironments()
  ElMessage.success('环境已创建')
}

function editEnvironment(environment) {
  envEditing.value = environment
  envEditForm.name = environment.name
  envEditForm.description = environment.description || ''
  envEditForm.production = isProductionEnvironment(environment)
  envEditBaseline.value = envEditSnapshot()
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
  if (!(await confirmAction(
    `将环境 ${environment.name} (${environment.code}) 设为默认？新建规则未指定环境时会归到这里；` +
      'Mock 请求仍必须显式带 X-Mock-Env，不会自动回退。',
    '设为默认环境',
    { type: 'warning' }
  ))) return
  await setDefaultEnvironment(environment.id)
  await loadEnvironments()
  ElMessage.success('默认环境已切换')
}

async function removeEnvironment(environment) {
  if (!(await confirmAction(`确定删除环境 ${environment.name} (${environment.code}) 吗？`, '删除环境', { type: 'warning' }))) return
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
  if (!(await confirmAction(
    `移除成员 ${member.username}？其项目角色与全部环境授权会一并删除。`,
    '移除成员',
    { type: 'warning' }
  ))) return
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
  if (!(await confirmAction(`撤销 ${member.username} 对该环境的授权？`, '撤销授权', {
    type: 'warning'
  }))) return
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
</script>

<template>
  <div class="page">
    <PageHeader title="项目与成员" subtitle="进入项目，管理环境、成员与配置">
      <template #actions>
        <el-button v-if="isAdmin" @click="openImport">导入配置</el-button>
        <el-button :loading="store.loading" @click="refreshProjects">刷新</el-button>
        <el-button type="primary" @click="openCreate">新建项目</el-button>
      </template>
    </PageHeader>

    <ErrorState v-if="projectError" title="项目列表加载失败" :message="projectError" @retry="refreshProjects" />

    <el-alert
      v-if="webhookNotice"
      class="webhook-notice"
      type="warning"
      show-icon
      :closable="true"
      @close="webhookNotice = null"
    >
      <template #title>项目「{{ webhookNotice.project.name }}」已创建，Webhook 保存失败</template>
      <div class="webhook-notice-body">
        <span>{{ webhookNotice.message }}。项目已经存在，补填只会更新它，不会重复创建。</span>
        <el-button size="small" type="warning" plain @click="fixWebhookNotice">补填 Webhook</el-button>
      </div>
    </el-alert>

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
      icon="box"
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
      icon="search"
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
          <span class="project-mark" aria-hidden="true">{{ projectInitial(project) }}</span>
          <div class="card-title">
            <div class="name-line">
              <h3>{{ project.name }}</h3>
              <span v-if="project.id === store.currentId" class="pt-badge pt-badge--accent">当前</span>
            </div>
            <span class="mono code">{{ project.code }}</span>
          </div>
          <div class="card-head-right">
            <span class="pt-badge" :class="canManageProject(project) ? 'pt-badge--ok' : 'pt-badge--neutral'">
              {{ projectRoleLabel(project) }}
            </span>
            <el-dropdown trigger="click" @command="(command) => onProjectCommand(command, project)">
              <button type="button" class="more-btn" aria-label="项目操作">···</button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item command="environments">环境管理</el-dropdown-item>
                  <el-dropdown-item v-if="canManageProject(project)" command="members">成员</el-dropdown-item>
                  <el-dropdown-item v-if="isAdmin" command="export">导出配置</el-dropdown-item>
                  <el-dropdown-item v-if="canManageProject(project)" command="clone">复制项目</el-dropdown-item>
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
              :class="{ default: env.isDefault, personal: env.personal, production: isProductionEnvironment(env) }"
              :title="`${env.name} (${env.code})${isProductionEnvironment(env) ? ' · 生产环境，禁止 Mock' : ''}`"
            >
              {{ env.code }}<span v-if="env.isDefault" class="chip-note">默认</span><span
                v-if="isProductionEnvironment(env)"
                class="chip-note danger"
              >生产</span>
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
      <button type="button" class="project-card project-card-add" @click="openCreate">
        <span class="add-mark"><PtIcon name="plus" :size="18" /></span>
        <span class="add-title">新建项目</span>
        <span class="add-desc">建项目后自动得到默认环境；需要测试 / 生产隔离时，再到「环境」里按需添加。</span>
      </button>
    </div>

    <el-dialog
      v-model="projectDialog"
      :title="editingProject ? '编辑项目' : '新建项目'"
      width="520px"
      :close-on-click-modal="!projectSaving"
      :close-on-press-escape="!projectSaving"
      :show-close="!projectSaving"
      :before-close="handleProjectClose"
    >
      <el-form label-width="90px" @submit.prevent="saveProject">
        <el-form-item label="项目编码" required :error="projectFormErrors.code">
          <el-input
            ref="codeInputRef"
            v-model="projectForm.code"
            placeholder="PAY"
            :disabled="!!editingProject || projectSaving"
            @input="projectFormErrors.code = ''"
          />
          <div class="muted">用于 Mock 地址 /mock/{项目编码}/**，仅字母数字下划线短横线</div>
        </el-form-item>
        <el-form-item label="项目名称" required :error="projectFormErrors.name">
          <el-input
            ref="nameInputRef"
            v-model="projectForm.name"
            placeholder="支付联调"
            :disabled="projectSaving"
            @input="projectFormErrors.name = ''"
          />
        </el-form-item>
        <el-form-item label="描述" :error="projectFormErrors.description">
          <el-input
            v-model="projectForm.description"
            type="textarea"
            :rows="2"
            :disabled="projectSaving"
            @input="projectFormErrors.description = ''"
          />
        </el-form-item>
        <el-form-item label="Webhook" :error="projectFormErrors.webhookUrl">
          <el-input
            ref="webhookInputRef"
            v-model="projectForm.webhookUrl"
            placeholder="https://example.com/hooks/mock"
            :disabled="projectSaving"
            @input="projectFormErrors.webhookUrl = ''"
          />
          <div class="muted">规则新增/修改/停用/删除时 POST 事件；留空表示不通知。仅 http/https。</div>
        </el-form-item>
        <el-form-item v-if="!editingProject" label="初始环境">
          <el-checkbox v-model="createStarterEnvironments" :disabled="projectSaving">
            同时创建 dev / test 环境
          </el-checkbox>
          <div class="muted">默认只建 default 环境；勾选后额外创建共享的 dev（开发）和 test（测试）环境。</div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button :disabled="projectSaving" @click="cancelProjectDialog">取消</el-button>
        <el-button type="primary" :loading="projectSaving" @click="saveProject">
          {{ editingProject ? '保存' : '创建项目' }}
        </el-button>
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
        title="环境编码创建后不可修改，X-Mock-Env 只识别编码。共享环境由项目成员按角色访问；个人环境只有你与项目 owner 可见。默认环境不可删除。HTTP /mock 调用必须显式带 X-Mock-Env（默认环境也不能省略）；探针在配置文件中声明 environment 即可定向。"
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
        <el-form-item label="生产环境">
          <el-switch v-model="envForm.production" @change="onEnvProductionChange" />
          <span class="muted" style="margin-left: 8px">生产环境禁止 Mock；编码 prod/production 默认自动开启</span>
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
        <el-table-column label="类型" width="150">
          <template #default="{ row }">
            <PtBadge :type="isPersonalEnvironment(row) ? 'warning' : 'info'">
              {{ isPersonalEnvironment(row) ? '个人' : '共享' }}
            </PtBadge>
            <PtBadge
              v-if="isProductionEnvironment(row)"
              tone="danger"
              style="margin-left: 4px"
            >生产 · 禁止 Mock</PtBadge>
          </template>
        </el-table-column>
        <el-table-column label="Owner" width="110">
          <template #default="{ row }">
            <span class="mono">{{ row.owner || '项目 owner' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="我的权限" width="90">
          <template #default="{ row }">
            <PtBadge :type="row.access === 'MANAGE' ? 'success' : 'info'">
              {{ accessLabel(row.access) }}
            </PtBadge>
          </template>
        </el-table-column>
        <el-table-column label="默认" width="70">
          <template #default="{ row }">
            <PtBadge v-if="row.isDefault" tone="ok">默认</PtBadge>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="最近修改" width="250">
          <template #default="{ row }">
            <div class="env-modified">
              <span>
                {{ formatEnvTime(row.updatedAt) }}
                <span
                  class="muted"
                  :title="row.updatedBy ? '最近修改人' : '历史环境尚未记录修改人，回退显示 owner'"
                >· {{ envOperator(row) }}</span>
              </span>
              <span v-if="hasEnvKeyUpdates(row)" class="env-key-times">
                <span v-if="row.mockTokenUpdatedAt">Mock 密钥 {{ formatEnvTime(row.mockTokenUpdatedAt) }}</span>
                <span v-if="row.agentTokenUpdatedAt">Agent 密钥 {{ formatEnvTime(row.agentTokenUpdatedAt) }}</span>
              </span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="360">
          <template #default="{ row }">
            <el-button
              v-if="row.access === 'MANAGE'"
              size="small"
              link
              type="primary"
              @click="editEnvironment(row)"
            >编辑</el-button>
            <el-button
              v-if="row.access === 'MANAGE'"
              size="small"
              link
              type="primary"
              @click="cloneEnvironmentRow(row)"
            >复制</el-button>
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

    <el-dialog
      v-model="envEditDialog"
      :title="`编辑环境 - ${envEditing?.code || ''}`"
      width="480px"
      :before-close="handleEnvEditClose"
    >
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
        <el-form-item label="生产环境">
          <el-switch v-model="envEditForm.production" />
          <div class="muted">
            开启后平台拒绝新建/启用/导入 Mock 规则，探针不接收也不应用规则，已缓存的规则会被清空。
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="cancelEnvEditDialog">取消</el-button>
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
            <PtBadge v-else tone="ok">OWNER</PtBadge>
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
          title="仅支持 schemaVersion 1 的 JSON，最大 20MB；只导入项目/环境/规则/Topic 配置，不含账号、缓存、消息与日志。"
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
            <PtBadge v-if="importPreview.projectExists" tone="warn" style="margin-left: 8px">已存在</PtBadge>
            <PtBadge v-else tone="ok" style="margin-left: 8px">新建</PtBadge>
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
        <div v-else class="muted" style="margin-top: 12px">将新建项目 {{ importPreview.projectCode }}。</div>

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
          <el-button type="primary" @click="finishImport">完成</el-button>
        </template>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.webhook-notice {
  margin-bottom: var(--pt-space-4);
}

.webhook-notice-body {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-3);
  flex-wrap: wrap;
  margin-top: 4px;
  line-height: var(--pt-lh-sm);
}

.projects-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-3);
  margin-bottom: var(--pt-space-3);
}

.project-search {
  width: 320px;
  max-width: 100%;
}

.project-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(340px, 1fr));
  gap: var(--pt-space-4);
}

.project-card {
  position: relative;
  display: flex;
  flex-direction: column;
  min-height: 248px;
  padding: 16px;
  background: var(--pt-panel);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-panel);
  box-shadow: var(--pt-shadow-card);
  transition:
    border-color var(--pt-dur-base) var(--pt-ease-out),
    box-shadow var(--pt-dur-base) var(--pt-ease-out),
    transform var(--pt-dur-base) var(--pt-ease-out);
}

.project-card:hover {
  border-color: var(--pt-line);
  box-shadow: var(--pt-shadow);
  transform: translateY(-1px);
}

.project-card.current {
  border-color: var(--pt-accent-line);
  box-shadow: inset 0 0 0 1px var(--pt-accent-line), var(--pt-shadow-card);
}

.project-card-add {
  align-items: center;
  justify-content: center;
  gap: var(--pt-space-2);
  border-style: dashed;
  background: transparent;
  box-shadow: none;
  color: var(--pt-muted);
  text-align: center;
  font: inherit;
  cursor: pointer;
}

.project-card-add:hover {
  border-color: var(--pt-accent-line);
  background: var(--pt-accent-soft);
  color: var(--pt-accent-text);
  box-shadow: none;
  transform: none;
}

.add-mark {
  display: grid;
  place-items: center;
  width: 38px;
  height: 38px;
  margin-bottom: var(--pt-space-1);
  border-radius: 50%;
  border: 1px dashed currentColor;
}

.add-title {
  font-size: var(--pt-font-base);
  font-weight: 600;
  color: var(--pt-text);
}

.project-card-add:hover .add-title {
  color: var(--pt-accent-text);
}

.add-desc {
  max-width: 260px;
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-sm);
  color: var(--pt-faint);
}

.project-mark {
  width: 30px;
  height: 30px;
  flex: none;
  display: grid;
  place-items: center;
  border-radius: 8px;
  background: var(--pt-accent-soft);
  border: 1px solid var(--pt-accent-line);
  color: var(--pt-accent-text);
  font-size: 10.5px;
  font-weight: 800;
  letter-spacing: 0.2px;
}

.card-head {
  display: flex;
  align-items: flex-start;
  gap: 10px;
}

.card-title {
  flex: 1;
  min-width: 0;
}

.name-line {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  min-width: 0;
}

.name-line h3 {
  margin: 0;
  font-size: var(--pt-font-md);
  line-height: var(--pt-lh-md);
  font-weight: 600;
  color: var(--pt-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.code {
  display: inline-block;
  margin-top: 2px;
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-faint);
}

.card-head-right {
  display: flex;
  align-items: center;
  gap: var(--pt-space-1);
  flex: none;
}

.more-btn {
  padding: 2px 6px;
  border: none;
  border-radius: var(--pt-r-sm);
  background: none;
  color: var(--pt-faint);
  font-size: var(--pt-font-md);
  line-height: 1;
  cursor: pointer;
}

.more-btn:hover {
  background: var(--pt-row-hover);
  color: var(--pt-text);
}

.card-desc {
  margin: var(--pt-space-2) 0 0;
  min-height: 40px;
  font-size: var(--pt-font-sm);
  line-height: var(--pt-lh-sm);
  color: var(--pt-muted);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.env-chips {
  display: flex;
  flex-wrap: wrap;
  gap: var(--pt-space-1);
  margin-top: var(--pt-space-3);
  min-height: 24px;
}

.env-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 1px 8px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 99px;
  background: var(--pt-row-hover);
  font-family: var(--pt-mono);
  font-size: 10.5px;
  line-height: 18px;
  color: var(--pt-muted);
}

.env-chip.default {
  background: var(--pt-accent-soft);
  border-color: var(--pt-accent-line);
  color: var(--pt-accent-text);
}

.env-chip.personal {
  background: var(--pt-warn-soft);
  border-color: var(--pt-warn-line);
  color: var(--pt-warn-text);
}

.env-chip.production {
  background: var(--pt-p0-soft);
  border-color: var(--pt-p0-line);
  color: var(--pt-p0-text);
}

.env-chip.loading {
  background: transparent;
  border-style: dashed;
  color: var(--pt-faint);
}

.chip-note {
  font-family: var(--pt-sans);
  font-size: 10px;
}

.chip-note.danger {
  font-weight: 600;
}

.env-empty {
  font-size: var(--pt-font-xs);
  color: var(--pt-faint);
}

.card-meta {
  display: flex;
  justify-content: space-between;
  gap: var(--pt-space-3);
  margin-top: var(--pt-space-4);
  padding-top: var(--pt-space-3);
  border-top: 1px dashed var(--pt-line);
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
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-faint);
}

.meta-value {
  font-family: var(--pt-sans);
  font-size: 20px;
  line-height: 26px;
  font-weight: 700;
  letter-spacing: -0.3px;
  font-variant-numeric: tabular-nums;
  color: var(--pt-text);
}

.meta-value.small {
  font-family: var(--pt-sans);
  font-size: var(--pt-font-sm);
  line-height: var(--pt-lh-sm);
}

.meta-sub {
  max-width: 220px;
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-faint);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.card-foot {
  display: flex;
  align-items: center;
  gap: var(--pt-space-1);
  margin-top: var(--pt-space-4);
}

.card-foot .el-button + .el-button {
  margin-left: 0;
}

.muted {
  color: var(--pt-faint);
}

.env-modified {
  display: flex;
  flex-direction: column;
  gap: 2px;
  line-height: var(--pt-lh-sm);
  font-size: var(--pt-font-xs);
}

.env-key-times {
  display: flex;
  flex-direction: column;
  gap: 1px;
  color: var(--pt-faint);
  font-family: var(--pt-mono);
  font-size: 10.5px;
  line-height: 1.5;
}

.mono {
  font-family: var(--pt-mono);
}
</style>
