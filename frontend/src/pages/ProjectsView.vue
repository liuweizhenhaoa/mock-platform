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
  createSampleProject,
  deleteEnvironment,
  deleteProject,
  ensurePersonalEnvironment,
  getStats,
  listEnvironmentMembers,
  listEnvironments,
  listProjectMembers,
  migrateEnvironment,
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
import {
  canRunMigrate,
  migrateConfirmText,
  migrateTargetError,
  migrateTargetNotice,
  previewSections
} from '../utils/envMigrate'
import { confirmAction, promptAction } from '../utils/confirm'
import { useListSelection } from '../composables/useListSelection'

const store = useProjectStore()
const auth = useAuthStore()
const route = useRoute()
const router = useRouter()
const sampleLoading = ref(false)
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

const environments = ref([])
const envLoading = ref(false)
const envError = ref('')
const envForm = reactive({ code: '', name: '', description: '', production: false })
const envProductionTouched = ref(false)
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
  Boolean(envEditing.value) && envEditBaseline.value !== '' && envEditSnapshot() !== envEditBaseline.value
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
  envEditing.value = null
}

const members = ref([])
const membersLoading = ref(false)
const memberForm = reactive({ username: '', role: 'EDITOR' })

const envGrants = ref([])
const grantsLoading = ref(false)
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

const selection = useListSelection({
  items: filteredProjects,
  getId: (project) => project.id,
  param: 'id',
  fallback: false,
  clearQueryKeys: ['env'],
  onClear: () => {
    envEditing.value = null
    envSelection.clear({ write: false, notify: false })
  }
})
const selectedProject = computed(() => selection.selected.value)

const envSelection = useListSelection({
  items: environments,
  getId: (environment) => environment.id,
  param: 'env',
  fallback: false
})
const selectedEnvironment = computed(() => envSelection.selected.value)

const rightPanelOpen = computed(() => Boolean(
  projectDialog.value || importDialog.value || selectedProject.value
))

watch(
  () => selection.selected.value,
  (row) => {
    if (!row && selection.selectedId.value !== null) {
      selection.clear({ history: 'replace' })
    }
  }
)

function handleProjectsKeydown(event) {
  if (projectDialog.value) {
    if (event.key === 'Escape') {
      event.preventDefault()
      cancelProjectDialog()
    }
    return
  }
  if (importDialog.value) {
    if (event.key === 'Escape' && !importLoading.value) {
      event.preventDefault()
      closeRightPanel()
    }
    return
  }
  if (envEditing.value && event.key === 'Escape') {
    event.preventDefault()
    cancelEnvEditDialog()
    return
  }
  selection.onKeydown(event)
}

async function pickEnvironment(environment) {
  if (String(environment.id) === String(selectedEnvironment.value?.id)) return
  if (envEditing.value && !(await confirmEnvEditDiscard())) return
  envEditing.value = null
  envSelection.select(environment)
}

function closeRightPanel() {
  if (projectDialog.value) {
    cancelProjectDialog()
    return
  }
  if (importDialog.value) {
    if (!importLoading.value) {
      importDialog.value = false
      resetImport()
    }
    return
  }
  selection.clear()
}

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
    ElMessage.warning('该项目还没有环境，请在右侧环境管理中添加')
    selection.select(project)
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
    await Promise.all([loadEnvironments(), loadProjectMeta()])
    ElMessage.success(`已复制为环境「${data.name}」（${data.code}）`)
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '复制环境失败')
  }
}


// 「一键迁移」向导：先 dryRun 预览（迁哪些/留哪些/遮蔽冲突），确认后才执行。所有门槛判断复用
// utils/envMigrate 的纯函数，后端仍是对生产编码与自指的最终裁决者。
const migrateDialog = reactive({
  visible: false,
  source: null,
  targetCode: '',
  name: '',
  preview: null,
  previewed: null,
  previewing: false,
  executing: false,
  error: ''
})

// 空编码时提示语就是「先填写」，因此始终计算；预览/执行按钮都以它作为禁用依据。
const migrateErrorHint = computed(() => migrateTargetError(migrateDialog.targetCode, migrateDialog.source?.code))
const migrateNotice = computed(() => migrateTargetNotice(
  migrateDialog.targetCode,
  environments.value.map((environment) => environment.code)
))
const migrateSections = computed(() => previewSections(migrateDialog.preview))
const migrateGate = computed(() => canRunMigrate({
  targetCode: migrateDialog.targetCode,
  sourceCode: migrateDialog.source?.code,
  preview: migrateDialog.preview,
  previewed: migrateDialog.previewed,
  submitting: migrateDialog.executing
}))

function openMigrateDialog(environment) {
  migrateDialog.source = environment
  migrateDialog.targetCode = ''
  migrateDialog.name = ''
  migrateDialog.preview = null
  migrateDialog.previewed = null
  migrateDialog.previewing = false
  migrateDialog.executing = false
  migrateDialog.error = ''
  migrateDialog.visible = true
}

async function runMigratePreview() {
  if (!migrateDialog.source || migrateErrorHint.value) return
  migrateDialog.previewing = true
  migrateDialog.error = ''
  migrateDialog.preview = null
  migrateDialog.previewed = null
  try {
    const { data } = await migrateEnvironment(migrateDialog.source.id, {
      targetCode: migrateDialog.targetCode.trim(),
      name: migrateDialog.name.trim() || undefined,
      dryRun: true
    })
    migrateDialog.preview = data
    migrateDialog.previewed = {
      sourceCode: migrateDialog.source.code,
      targetCode: migrateDialog.targetCode.trim()
    }
  } catch (error) {
    migrateDialog.error = describeApiError(error)
  } finally {
    migrateDialog.previewing = false
  }
}

async function executeMigrate() {
  if (!migrateGate.value.ok) return
  const note = migrateConfirmText(migrateDialog.source, migrateDialog.preview)
  if (migrateSections.value.conflicts.length) {
    ElMessage.warning(`存在 ${migrateSections.value.conflicts.length} 处遮蔽冲突，可先在冲突提示中查看`)
  }
  if (!(await confirmAction(note, '执行迁移', { type: 'info', confirmButtonText: '确认迁移' }))) return
  migrateDialog.executing = true
  migrateDialog.error = ''
  try {
    const { data } = await migrateEnvironment(migrateDialog.source.id, {
      targetCode: migrateDialog.targetCode.trim(),
      name: migrateDialog.name.trim() || undefined,
      dryRun: false
    })
    await loadEnvironments()
    ElMessage.success(
      `已迁移 ${data.migratedTotal} 条手工规则到「${data.targetCode}」` +
        '，注解/MQ/缓存留在原环境'
    )
    migrateDialog.visible = false
  } catch (error) {
    migrateDialog.error = describeApiError(error)
  } finally {
    migrateDialog.executing = false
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

async function createSample() {
  if (sampleLoading.value) return
  sampleLoading.value = true
  try {
    const { data } = await createSampleProject({ skipGlobalError: true })
    await refreshProjects()
    if (data?.project?.id) {
      try {
        await store.selectProject(data.project.id)
      } catch (error) {
        // 列表已经刷新；进入项目失败不影响示例项目本身。
      }
    }
    ElMessage.success(
      `示例项目「${data.project.name}」已创建：${data.counts?.rules || 0} 条规则、${data.counts?.scenarios || 0} 个场景`
    )
    await router.replace('/')
  } catch (error) {
    ElMessage.error(describeApiError(error, '创建示例项目失败'))
  } finally {
    sampleLoading.value = false
  }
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
  resetImport()
}

async function downloadExport(project) {
  if (!project) return
  try {
    const { data } = await exportProjectConfig(project.id)
    const blob = data instanceof Blob ? data : new Blob([data], { type: 'application/json' })
    const url = URL.createObjectURL(blob)
    const anchor = document.createElement('a')
    anchor.href = url
    // Same prefix as the server's Content-Disposition: a project bundle, not the SDK's
    // mock.config.json (that file is generated by `mockctl frontend init`).
    anchor.download = `mock-project-${project.code}.json`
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

function resetEnvForm() {
  envForm.code = ''
  envForm.name = ''
  envForm.description = ''
  envForm.production = false
  envProductionTouched.value = false
}

watch(
  () => selectedProject.value?.id,
  async (id) => {
    envEditing.value = null
    members.value = []
    envGrants.value = []
    resetEnvForm()
    memberForm.username = ''
    memberForm.role = 'EDITOR'
    grantForm.username = ''
    grantForm.permission = 'VIEW'
    if (!id) {
      environments.value = []
      envError.value = ''
      return
    }
    environments.value = []
    await Promise.all([loadEnvironments(), loadMembers()])
  },
  { immediate: true }
)

watch(
  () => selectedEnvironment.value?.id,
  async () => {
    grantForm.username = ''
    await loadGrants()
  }
)

async function loadEnvironments() {
  const project = selectedProject.value
  if (!project) {
    environments.value = []
    return
  }
  envLoading.value = true
  envError.value = ''
  try {
    const { data } = await listEnvironments(project.id)
    environments.value = data || []
    if (store.currentId === project.id) {
      await store.loadEnvironments(project.id)
    }
  } catch (error) {
    environments.value = []
    envError.value = describeApiError(error, '环境列表加载失败')
  } finally {
    envLoading.value = false
  }
}

async function addEnvironment() {
  const project = selectedProject.value
  if (!project) return
  if (!envForm.code || !envForm.name) {
    ElMessage.warning('请填写环境编码和名称')
    return
  }
  try {
    await createEnvironment(project.id, { ...envForm })
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '创建环境失败')
    return
  }
  resetEnvForm()
  await Promise.all([loadEnvironments(), loadProjectMeta()])
  ElMessage.success('环境已创建')
}

function editEnvironment(environment) {
  envEditing.value = environment
  envEditForm.name = environment.name
  envEditForm.description = environment.description || ''
  envEditForm.production = isProductionEnvironment(environment)
  envEditBaseline.value = envEditSnapshot()
}

async function saveEnvironment() {
  if (!envEditing.value) return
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
  envEditing.value = null
  await Promise.all([loadEnvironments(), loadProjectMeta()])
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
  await Promise.all([loadEnvironments(), loadProjectMeta()])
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
  await Promise.all([loadEnvironments(), loadProjectMeta()])
  ElMessage.success('环境已删除')
}

async function createPersonalEnvironment() {
  const project = selectedProject.value
  if (!project) return
  try {
    await ensurePersonalEnvironment(project.id)
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '创建个人环境失败')
    return
  }
  await Promise.all([loadEnvironments(), loadProjectMeta()])
  ElMessage.success('个人环境已就绪；只有你与项目 owner 可见')
}

async function loadMembers() {
  const project = selectedProject.value
  if (!project) return
  membersLoading.value = true
  try {
    const { data } = await listProjectMembers(project.id)
    members.value = data || []
  } catch (error) {
    members.value = []
  } finally {
    membersLoading.value = false
  }
}

async function addMember() {
  const project = selectedProject.value
  if (!project) return
  if (!memberForm.username.trim()) {
    ElMessage.warning('请填写登录用户名')
    return
  }
  try {
    await addProjectMember(project.id, {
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
  const project = selectedProject.value
  if (!project) return
  try {
    await updateProjectMember(project.id, member.username, {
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
  const project = selectedProject.value
  if (!project) return
  if (!(await confirmAction(
    `移除成员 ${member.username}？其项目角色与全部环境授权会一并删除。`,
    '移除成员',
    { type: 'warning' }
  ))) return
  try {
    await removeProjectMember(project.id, member.username)
  } catch (error) {
    return
  }
  await Promise.all([loadMembers(), loadGrants()])
  ElMessage.success('成员已移除')
}

async function loadGrants() {
  const project = selectedProject.value
  const environment = selectedEnvironment.value
  if (
    !project
    || !environment
    || isPersonalEnvironment(environment)
    || !canManageProject(project)
  ) {
    envGrants.value = []
    return
  }
  grantsLoading.value = true
  try {
    const { data } = await listEnvironmentMembers(project.id, environment.id)
    envGrants.value = data || []
  } catch (error) {
    envGrants.value = []
  } finally {
    grantsLoading.value = false
  }
}

async function addGrant() {
  const project = selectedProject.value
  const environment = selectedEnvironment.value
  if (!project || !environment) return
  if (!grantForm.username.trim()) {
    ElMessage.warning('请填写项目成员的用户名')
    return
  }
  try {
    await addEnvironmentMember(project.id, environment.id, {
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
  const project = selectedProject.value
  const environment = selectedEnvironment.value
  if (!project || !environment) return
  try {
    await updateEnvironmentMember(
      project.id,
      environment.id,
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
  const project = selectedProject.value
  const environment = selectedEnvironment.value
  if (!project || !environment) return
  if (!(await confirmAction(`撤销 ${member.username} 对该环境的授权？`, '撤销授权', {
    type: 'warning'
  }))) return
  try {
    await removeEnvironmentMember(project.id, environment.id, member.username)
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
        <el-button
          :loading="sampleLoading"
          data-testid="create-sample-project"
          title="一键生成 9 条示例规则与 1 个场景的电商下单链路项目，方便直接体验各功能"
          @click="createSample"
        >
          创建示例项目
        </el-button>
        <el-button @click="openCreate">新建项目</el-button>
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

    <div
      v-else
      class="md-layout projects-workspace"
      :class="{ 'has-selection': rightPanelOpen }"
      @keydown="handleProjectsKeydown"
    >
      <aside class="md-list-panel">
        <div class="md-list-head">
          <div class="md-list-title">
            <span>项目</span>
            <small>{{ filteredProjects.length }} / {{ projects.length }}</small>
          </div>
          <el-input
            v-model="projectKeyword"
            placeholder="搜索项目名称、编码或描述"
            clearable
            size="small"
            class="project-search-input"
          />
        </div>
        <div class="md-list-scroll">
          <EmptyState
            v-if="!filteredProjects.length"
            plain
            title="没有匹配的项目"
            description="换个关键词，或清空搜索条件。"
          >
            <template #actions>
              <el-button size="small" @click="projectKeyword = ''">清空搜索</el-button>
            </template>
          </EmptyState>
          <template v-else>
            <button
              v-for="project in filteredProjects"
              :key="project.id"
              type="button"
              class="md-item project-item"
              :class="{ 'is-active': String(selectedProject?.id) === String(project.id) }"
              :aria-pressed="String(selectedProject?.id) === String(project.id)"
              @click="selection.select(project)"
            >
              <span class="project-mark" aria-hidden="true">{{ projectInitial(project) }}</span>
              <span class="md-item-main">
                <span class="md-item-title">
                  <span class="project-item-name">{{ project.name }}</span>
                  <PtBadge v-if="project.id === store.currentId" tone="accent">当前</PtBadge>
                </span>
                <span class="md-item-meta">
                  <span class="mono">{{ project.code }}</span>
                  <span>·</span>
                  <span v-if="metaOf(project).loading">环境加载中</span>
                  <span v-else>{{ metaOf(project).environments.length }} 个环境</span>
                  <span>·</span>
                  <span v-if="metaOf(project).stats">{{ ruleTotal(project) }} 条规则</span>
                  <span v-else>{{ metaOf(project).loading ? '规则加载中' : '规则 —' }}</span>
                </span>
              </span>
              <span class="md-item-flags">
                <PtBadge :tone="canManageProject(project) ? 'ok' : 'neutral'">
                  {{ projectRoleLabel(project) }}
                </PtBadge>
              </span>
            </button>
          </template>
        </div>
        <div class="md-list-foot">
          <div class="md-kbd-hint">
            <kbd>↑</kbd><kbd>↓</kbd> 切换项目
            <span class="muted">·</span>
            <kbd>Esc</kbd> 取消选中
          </div>
        </div>
      </aside>

      <button type="button" class="md-scrim" aria-label="关闭详情" @click="closeRightPanel" />

      <section class="md-detail-panel projects-detail">
        <button type="button" class="md-detail-close" aria-label="关闭详情" @click="closeRightPanel">
          <PtIcon name="x" :size="16" />
        </button>

        <template v-if="projectDialog">
          <div class="md-detail-head">
            <div class="md-detail-title">
              <div class="md-tag-row">
                <PtBadge tone="accent">{{ editingProject ? '编辑项目' : '新建项目' }}</PtBadge>
              </div>
              <h2>{{ editingProject ? `编辑项目 · ${editingProject.name}` : '新建项目' }}</h2>
              <p>
                {{ editingProject
                  ? '修改项目名称、描述与 Webhook；项目编码创建后不可修改。'
                  : '建项目后自动得到默认环境；需要测试 / 生产隔离时，再按需添加环境。' }}
              </p>
            </div>
            <div class="md-detail-actions">
              <el-button :disabled="projectSaving" @click="cancelProjectDialog">取消</el-button>
              <el-button type="primary" :loading="projectSaving" @click="saveProject">
                {{ editingProject ? '保存' : '创建项目' }}
              </el-button>
            </div>
          </div>
          <div class="md-detail-body">
            <el-form label-position="top" class="inline-form-card" @submit.prevent="saveProject">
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
          </div>
        </template>

        <template v-else-if="importDialog">
          <div class="md-detail-head">
            <div class="md-detail-title">
              <div class="md-tag-row"><PtBadge tone="accent">导入配置</PtBadge></div>
              <h2>导入配置</h2>
              <p>按步骤上传、预览并导入 JSON 配置，导入只新增或覆盖文件里出现的内容。</p>
            </div>
          </div>
          <div class="md-detail-body">
            <el-steps :active="importStep" finish-status="success" simple class="import-steps">
              <el-step title="上传文件" />
              <el-step title="预览与冲突处理" />
              <el-step title="导入结果" />
            </el-steps>

            <template v-if="importStep === 0">
              <el-alert
                type="info"
                :closable="false"
                title="支持 schemaVersion 1–2 的 JSON（当前导出为 2），最大 20MB；只导入项目/环境/规则/Topic 配置，不含账号、缓存、消息与日志。"
              />
              <el-alert
                type="warning"
                :closable="false"
                class="section-alert"
                title="导入只会新增或覆盖文件里出现的配置，绝不会删除项目里不在文件中的规则或 Topic；不存在双向同步。"
              />
              <div class="import-pick">
                <input
                  ref="importInput"
                  type="file"
                  accept=".json,application/json"
                  style="display: none"
                  @change="onImportFileChange"
                />
                <el-button type="primary" :loading="importLoading" @click="pickImportFile">选择 JSON 文件</el-button>
                <span v-if="importFileName" class="muted">{{ importFileName }}</span>
              </div>
              <el-table
                v-if="importErrors.length"
                :data="importErrors"
                border
                size="small"
                empty-text="无错误"
                class="import-errors"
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

              <el-table :data="importCategories" border size="small" class="import-errors" empty-text="没有可导入的配置">
                <el-table-column prop="label" label="类别" min-width="160" />
                <el-table-column prop="create" label="新增" width="110" />
                <el-table-column prop="update" label="覆盖" width="110" />
                <el-table-column prop="skip" label="跳过" width="110" />
              </el-table>

              <el-alert
                v-if="importPreview.conflicts?.length"
                type="warning"
                :closable="false"
                class="section-alert"
                title="冲突明细"
              >
                <div v-for="(item, index) in importPreview.conflicts" :key="index">{{ item }}</div>
              </el-alert>

              <div v-if="importPreview.projectExists" class="import-mode">
                <div class="import-mode-title"><b>同名项目处理方式</b></div>
                <el-radio-group v-model="importMode">
                  <el-radio value="merge">合并到已有项目</el-radio>
                  <el-radio value="copy">新建副本（编码 {{ importPreview.suggestedCopyCode }}）</el-radio>
                </el-radio-group>
                <div class="muted import-mode-note">
                  合并按「环境 code + 规则 name + method/path」匹配；同名环境按 code 合并；默认环境只保留一个，冲突时保留现有默认并在结果中注明。
                  合并只新增/覆盖文件内配置，不会删除项目中文件外的规则；如需清理请手动删除。
                </div>
              </div>
              <div v-else class="muted import-mode-note">将新建项目 {{ importPreview.projectCode }}。</div>

              <el-table
                v-if="importErrors.length"
                :data="importErrors"
                border
                size="small"
                empty-text="无错误"
                class="import-errors"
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
                class="section-alert"
                title="说明"
              >
                <div v-for="(item, index) in importResult.notes" :key="index">{{ item }}</div>
              </el-alert>
            </template>
          </div>
          <div class="md-detail-footer">
            <div class="md-detail-footer-actions">
              <template v-if="importStep === 0">
                <el-button @click="closeRightPanel">取消</el-button>
              </template>
              <template v-else-if="importStep === 1">
                <el-button @click="resetImport">重新选择</el-button>
                <el-button
                  type="primary"
                  :loading="importLoading"
                  :disabled="!importPreview?.canImport"
                  @click="runImport"
                >开始导入</el-button>
              </template>
              <template v-else>
                <el-button type="primary" @click="finishImport">完成</el-button>
              </template>
            </div>
          </div>
        </template>

        <template v-else-if="selectedProject">
          <div class="md-detail-head">
            <div class="md-detail-title project-detail-heading">
              <span class="project-mark project-mark-lg" aria-hidden="true">{{ projectInitial(selectedProject) }}</span>
              <div class="project-detail-title-text">
                <div class="md-tag-row">
                  <PtBadge :tone="canManageProject(selectedProject) ? 'ok' : 'neutral'">
                    {{ projectRoleLabel(selectedProject) }}
                  </PtBadge>
                  <PtBadge v-if="selectedProject.id === store.currentId" tone="accent">当前</PtBadge>
                </div>
                <h2>{{ selectedProject.name }}</h2>
                <p>
                  <span class="mono">{{ selectedProject.code }}</span>
                  · 创建于 {{ formatDate(selectedProject.createdAt) }}
                </p>
              </div>
            </div>
            <div class="md-detail-actions">
              <el-button :type="envEditing ? 'default' : 'primary'" @click="enterProject(selectedProject)">进入项目</el-button>
              <el-button v-if="canManageProject(selectedProject)" @click="openEdit(selectedProject)">编辑项目</el-button>
              <el-dropdown trigger="click" @command="(command) => onProjectCommand(command, selectedProject)">
                <button type="button" class="more-btn" aria-label="更多项目操作">
                  <PtIcon name="more" :size="16" />
                </button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item v-if="isAdmin" command="export">导出配置</el-dropdown-item>
                    <el-dropdown-item v-if="canManageProject(selectedProject)" command="clone">复制项目</el-dropdown-item>
                    <el-dropdown-item v-if="canManageProject(selectedProject)" command="delete" divided>删除项目</el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </div>
          </div>

          <div class="md-detail-body">
            <section class="md-section">
              <div class="md-section-title">项目概况</div>
              <dl class="md-fields">
                <div class="md-field">
                  <dt>项目编码</dt>
                  <dd class="mono">{{ selectedProject.code }}</dd>
                </div>
                <div class="md-field">
                  <dt>创建时间</dt>
                  <dd>{{ formatDate(selectedProject.createdAt) }}</dd>
                </div>
                <div class="md-field">
                  <dt>环境</dt>
                  <dd>
                    {{ metaOf(selectedProject).loading ? '加载中…' : `${environments.length || metaOf(selectedProject).environments.length} 个` }}
                  </dd>
                </div>
                <div class="md-field">
                  <dt>规则数</dt>
                  <dd>
                    <template v-if="metaOf(selectedProject).stats">
                      {{ ruleTotal(selectedProject) }} 条
                      <span class="muted">（{{ ruleBreakdown(selectedProject) }}）</span>
                    </template>
                    <template v-else-if="metaOf(selectedProject).loading">加载中…</template>
                    <template v-else>{{ metaOf(selectedProject).error || '统计不可用' }}</template>
                  </dd>
                </div>
                <div class="md-field">
                  <dt>最近活动</dt>
                  <dd v-if="metaOf(selectedProject).activityAt">
                    {{ relativeTime(metaOf(selectedProject).activityAt) }}
                    <span class="muted">· {{ fullTime(metaOf(selectedProject).activityAt) }}</span>
                  </dd>
                  <dd v-else class="muted">{{ metaOf(selectedProject).loading ? '加载中…' : '暂无活动记录' }}</dd>
                </div>
                <div class="md-field">
                  <dt>Webhook</dt>
                  <dd class="mono webhook-value">{{ selectedProject.webhookUrl || '未配置' }}</dd>
                </div>
                <div class="md-field md-field-wide">
                  <dt>描述</dt>
                  <dd>{{ selectedProject.description || '暂无描述' }}</dd>
                </div>
              </dl>
            </section>

            <section class="md-section">
              <div class="md-section-title">
                环境管理
                <small>{{ environments.length }} 个环境</small>
              </div>
              <el-alert
                type="info"
                :closable="false"
                class="section-alert"
                title="环境编码创建后不可修改，X-Mock-Env 只识别编码。共享环境由项目成员按角色访问；个人环境只有你与项目 owner 可见。默认环境不可删除。HTTP /mock 调用必须显式带 X-Mock-Env（默认环境也不能省略）；探针在配置文件中声明 environment 即可定向。"
              />

              <el-form
                v-if="canManageProject(selectedProject)"
                label-position="top"
                class="inline-form-card"
                @submit.prevent="addEnvironment"
              >
                <div class="inline-form-grid">
                  <el-form-item label="编码" required>
                    <el-input v-model="envForm.code" placeholder="dev" />
                  </el-form-item>
                  <el-form-item label="名称" required>
                    <el-input v-model="envForm.name" placeholder="开发环境" />
                  </el-form-item>
                  <el-form-item label="描述">
                    <el-input v-model="envForm.description" placeholder="可选" />
                  </el-form-item>
                  <el-form-item label="生产环境">
                    <div class="switch-row">
                      <el-switch v-model="envForm.production" @change="onEnvProductionChange" />
                      <span class="muted">生产环境禁止 Mock；编码 prod/production 默认自动开启</span>
                    </div>
                  </el-form-item>
                </div>
                <div class="inline-form-actions">
                  <el-button native-type="submit">添加共享环境</el-button>
                </div>
              </el-form>
              <div v-else class="muted block-note">
                共享环境由项目 owner 创建；你可以创建自己的个人环境用于调试。
              </div>

              <div v-if="!auth.isLocal" class="personal-env-action">
                <el-button size="small" @click="createPersonalEnvironment">创建我的个人环境</el-button>
              </div>

              <ErrorState
                v-if="envError"
                title="环境列表加载失败"
                :message="envError"
                @retry="loadEnvironments"
              />
              <div v-else v-loading="envLoading" class="env-workspace">
                <div class="env-list">
                  <button
                    v-for="env in environments"
                    :key="env.id"
                    type="button"
                    class="env-item"
                    :class="{ 'is-active': String(selectedEnvironment?.id) === String(env.id) }"
                    :aria-pressed="String(selectedEnvironment?.id) === String(env.id)"
                    @click="pickEnvironment(env)"
                  >
                    <span class="env-item-main">
                      <span class="env-item-code mono">{{ env.code }}</span>
                      <span class="env-item-name">{{ env.name }}</span>
                    </span>
                    <span class="env-item-flags">
                      <PtBadge v-if="env.isDefault" tone="accent">默认</PtBadge>
                      <PtBadge v-if="isPersonalEnvironment(env)" tone="warn">个人</PtBadge>
                      <PtBadge v-if="isProductionEnvironment(env)" tone="danger">生产</PtBadge>
                    </span>
                  </button>
                  <div v-if="!envLoading && !environments.length" class="muted block-note">
                    还没有环境。
                  </div>
                </div>

                <div v-if="selectedEnvironment" class="env-detail">
                  <div class="env-detail-head">
                    <div class="env-detail-title-wrap">
                      <h3 class="env-detail-title">
                        <span class="mono">{{ selectedEnvironment.code }}</span>
                        · {{ selectedEnvironment.name }}
                      </h3>
                      <div class="md-tag-row">
                        <PtBadge :tone="isPersonalEnvironment(selectedEnvironment) ? 'warn' : 'neutral'">
                          {{ isPersonalEnvironment(selectedEnvironment) ? '个人环境' : '共享环境' }}
                        </PtBadge>
                        <PtBadge v-if="selectedEnvironment.isDefault" tone="accent">默认</PtBadge>
                        <PtBadge v-if="isProductionEnvironment(selectedEnvironment)" tone="danger">
                          生产 · 禁止 Mock
                        </PtBadge>
                      </div>
                    </div>
                    <div class="env-actions">
                      <el-button
                        v-if="selectedEnvironment.access === 'MANAGE'"
                        size="small"
                        @click="editEnvironment(selectedEnvironment)"
                      >编辑</el-button>
                      <el-button
                        v-if="selectedEnvironment.access === 'MANAGE'"
                        size="small"
                        @click="cloneEnvironmentRow(selectedEnvironment)"
                      >复制</el-button>
                      <el-button
                        v-if="selectedEnvironment.access === 'MANAGE'"
                        size="small"
                        @click="openMigrateDialog(selectedEnvironment)"
                      >迁移</el-button>
                      <el-button
                        v-if="!selectedEnvironment.isDefault && canManageProject(selectedProject)"
                        size="small"
                        @click="makeDefault(selectedEnvironment)"
                      >设为默认</el-button>
                      <el-button
                        v-if="selectedEnvironment.access === 'MANAGE'"
                        size="small"
                        type="danger"
                        plain
                        :disabled="selectedEnvironment.isDefault"
                        @click="removeEnvironment(selectedEnvironment)"
                      >删除</el-button>
                    </div>
                  </div>

                  <div
                    v-if="envEditing && envEditing.id === selectedEnvironment.id"
                    class="inline-form-card env-edit-card"
                  >
                    <el-alert
                      type="info"
                      :closable="false"
                      :title="`编码 ${envEditing.code} 不可修改，改名不会影响 X-Mock-Env 引用。`"
                    />
                    <el-form label-position="top" @submit.prevent="saveEnvironment">
                      <el-form-item label="显示名" required>
                        <el-input v-model="envEditForm.name" />
                      </el-form-item>
                      <el-form-item label="描述">
                        <el-input v-model="envEditForm.description" type="textarea" :rows="2" />
                      </el-form-item>
                      <el-form-item label="生产环境">
                        <div class="switch-row">
                          <el-switch v-model="envEditForm.production" />
                        </div>
                        <div class="muted">
                          开启后平台拒绝新建/启用/导入 Mock 规则，探针不接收也不应用规则，已缓存的规则会被清空。
                        </div>
                      </el-form-item>
                    </el-form>
                    <div class="inline-form-actions">
                      <el-button @click="cancelEnvEditDialog">取消</el-button>
                      <el-button type="primary" @click="saveEnvironment">保存</el-button>
                    </div>
                  </div>

                  <template v-else>
                    <dl class="md-fields">
                      <div class="md-field">
                        <dt>编码（不可改）</dt>
                        <dd class="mono">{{ selectedEnvironment.code }}</dd>
                      </div>
                      <div class="md-field">
                        <dt>显示名</dt>
                        <dd>{{ selectedEnvironment.name }}</dd>
                      </div>
                      <div class="md-field">
                        <dt>类型</dt>
                        <dd class="tag-inline">
                          <PtBadge :tone="isPersonalEnvironment(selectedEnvironment) ? 'warn' : 'neutral'">
                            {{ isPersonalEnvironment(selectedEnvironment) ? '个人' : '共享' }}
                          </PtBadge>
                          <PtBadge
                            v-if="isProductionEnvironment(selectedEnvironment)"
                            tone="danger"
                          >生产 · 禁止 Mock</PtBadge>
                        </dd>
                      </div>
                      <div class="md-field">
                        <dt>Owner</dt>
                        <dd class="mono">{{ selectedEnvironment.owner || '项目 owner' }}</dd>
                      </div>
                      <div class="md-field">
                        <dt>我的权限</dt>
                        <dd>
                          <PtBadge :tone="selectedEnvironment.access === 'MANAGE' ? 'ok' : 'neutral'">
                            {{ accessLabel(selectedEnvironment.access) }}
                          </PtBadge>
                        </dd>
                      </div>
                      <div class="md-field">
                        <dt>默认</dt>
                        <dd>
                          <PtBadge v-if="selectedEnvironment.isDefault" tone="ok">默认</PtBadge>
                          <span v-else class="muted">否</span>
                        </dd>
                      </div>
                      <div class="md-field md-field-wide">
                        <dt>描述</dt>
                        <dd>{{ selectedEnvironment.description || '暂无描述' }}</dd>
                      </div>
                      <div class="md-field md-field-wide">
                        <dt>最近修改</dt>
                        <dd class="env-modified">
                          <span>
                            {{ formatEnvTime(selectedEnvironment.updatedAt) }}
                            <span
                              class="muted"
                              :title="selectedEnvironment.updatedBy ? '最近修改人' : '历史环境尚未记录修改人，回退显示 owner'"
                            >· {{ envOperator(selectedEnvironment) }}</span>
                          </span>
                          <span v-if="hasEnvKeyUpdates(selectedEnvironment)" class="env-key-times">
                            <span v-if="selectedEnvironment.mockTokenUpdatedAt">
                              Mock 密钥 {{ formatEnvTime(selectedEnvironment.mockTokenUpdatedAt) }}
                            </span>
                            <span v-if="selectedEnvironment.agentTokenUpdatedAt">
                              Agent 密钥 {{ formatEnvTime(selectedEnvironment.agentTokenUpdatedAt) }}
                            </span>
                          </span>
                        </dd>
                      </div>
                    </dl>
                  </template>

                  <div
                    v-if="!isPersonalEnvironment(selectedEnvironment) && canManageProject(selectedProject)"
                    class="grants-block"
                  >
                    <div class="md-section-title">
                      环境授权
                      <small>只对共享环境生效</small>
                    </div>
                    <el-alert
                      type="info"
                      :closable="false"
                      class="section-alert"
                      title="只对共享环境生效，授权对象必须是项目成员。VIEW 只读，EDIT 可写；授权可覆盖项目角色的默认权限。"
                    />
                    <el-form class="inline-form-row" @submit.prevent="addGrant">
                      <el-form-item label="用户名">
                        <el-input v-model="grantForm.username" placeholder="项目成员用户名" />
                      </el-form-item>
                      <el-form-item label="权限">
                        <el-select v-model="grantForm.permission" class="row-select-wide">
                          <el-option label="VIEW（只读）" value="VIEW" />
                          <el-option label="EDIT（可写）" value="EDIT" />
                        </el-select>
                      </el-form-item>
                      <el-form-item label=" ">
                        <el-button native-type="submit">添加授权</el-button>
                      </el-form-item>
                    </el-form>
                    <div v-loading="grantsLoading" class="row-list">
                      <div v-for="member in envGrants" :key="member.username" class="member-row">
                        <span class="mono member-name">{{ member.username }}</span>
                        <el-select
                          :model-value="member.permission"
                          size="small"
                          class="row-select"
                          @change="(permission) => changeGrant(member, permission)"
                        >
                          <el-option label="VIEW" value="VIEW" />
                          <el-option label="EDIT" value="EDIT" />
                        </el-select>
                        <el-button size="small" link type="danger" @click="removeGrant(member)">撤销</el-button>
                      </div>
                      <div v-if="!grantsLoading && !envGrants.length" class="muted block-note">
                        还没有单独授权；项目角色默认权限已生效。
                      </div>
                    </div>
                  </div>
                </div>

                <div v-else class="env-detail env-detail-empty">
                  <p class="muted">
                    {{ envLoading ? '正在加载环境…' : '从左侧选择一个环境查看详情与管理授权。' }}
                  </p>
                </div>
              </div>
            </section>

            <section v-if="canManageProject(selectedProject)" class="md-section">
              <div class="md-section-title">
                项目成员
                <small>{{ members.length }} 人</small>
              </div>
              <el-alert
                type="info"
                :closable="false"
                class="section-alert"
                title="项目 EDITOR 默认可写全部共享环境，VIEWER 只读；个人环境仅本人与项目 owner 可见。"
              />
              <el-form class="inline-form-row" @submit.prevent="addMember">
                <el-form-item label="用户名">
                  <el-input v-model="memberForm.username" placeholder="登录用户名" />
                </el-form-item>
                <el-form-item label="角色">
                  <el-select v-model="memberForm.role" class="row-select-wide">
                    <el-option label="EDITOR" value="EDITOR" />
                    <el-option label="VIEWER" value="VIEWER" />
                  </el-select>
                </el-form-item>
                <el-form-item label=" ">
                  <el-button native-type="submit">添加成员</el-button>
                </el-form-item>
              </el-form>
              <div v-loading="membersLoading" class="row-list">
                <div v-for="member in members" :key="member.username" class="member-row">
                  <span class="mono member-name">{{ member.username }}</span>
                  <el-select
                    v-if="member.role !== 'OWNER'"
                    :model-value="member.role"
                    size="small"
                    class="row-select"
                    @change="(role) => changeMemberRole(member, role)"
                  >
                    <el-option label="EDITOR" value="EDITOR" />
                    <el-option label="VIEWER" value="VIEWER" />
                  </el-select>
                  <PtBadge v-else tone="ok">OWNER</PtBadge>
                  <el-button
                    v-if="member.role !== 'OWNER'"
                    size="small"
                    link
                    type="danger"
                    @click="removeMember(member)"
                  >移除</el-button>
                  <span v-else class="muted row-static">不可移除</span>
                </div>
                <div v-if="!membersLoading && !members.length" class="muted block-note">
                  还没有成员；可通过上方表单添加。
                </div>
              </div>
            </section>

            <p v-if="!canManageProject(selectedProject)" class="muted block-note">
              项目成员与共享环境管理仅对项目 owner 开放。
            </p>
          </div>
        </template>

        <template v-else>
          <div class="md-empty">
            <div class="md-empty-icon"><PtIcon name="box" :size="20" /></div>
            <h3>选择一个项目</h3>
            <p>点左侧任意项目即可查看项目概况、环境管理、环境授权与成员，不需要跳转页面。</p>
            <div class="md-empty-actions">
              <el-button type="primary" @click="openCreate">新建项目</el-button>
            </div>
            <div class="md-kbd-hint">
              <kbd>↑</kbd><kbd>↓</kbd> 切换项目 · <kbd>Esc</kbd> 取消选中
            </div>
          </div>
        </template>
      </section>
    </div>

    <el-dialog
      v-model="migrateDialog.visible"
      title="一键迁移手工规则"
      width="600px"
      :close-on-click-modal="false"
      class="em-dialog"
    >
      <div class="em-source">
        源环境：<strong>{{ migrateDialog.source?.name }}</strong>
        <code>{{ migrateDialog.source?.code }}</code>
        <span class="em-muted">注解规则、MQ 与缓存不会迁移，会留在原环境并在下方说明。</span>
      </div>
      <div class="em-fields">
        <el-input
          v-model="migrateDialog.targetCode"
          size="small"
          placeholder="目标环境编码（如 staging；不存在则新建）"
          maxlength="64"
          data-testid="em-target-code"
        />
        <el-input
          v-model="migrateDialog.name"
          size="small"
          placeholder="目标环境名称（可选，默认与编码相同）"
          maxlength="128"
        />
        <el-button
          size="small"
          :disabled="!!migrateErrorHint || migrateDialog.previewing"
          :loading="migrateDialog.previewing"
          data-testid="em-preview-btn"
          @click="runMigratePreview"
        >预览迁移清单</el-button>
      </div>
      <p v-if="migrateErrorHint" class="em-hint" :class="migrateDialog.targetCode ? 'is-error' : 'is-notice'">{{ migrateErrorHint }}</p>
      <p v-else-if="migrateNotice" class="em-hint is-notice">{{ migrateNotice }}</p>
      <p v-if="migrateDialog.error" class="em-hint is-error">{{ migrateDialog.error }}</p>

      <div v-if="migrateDialog.preview" class="em-preview" data-testid="em-preview">
        <div v-if="!migrateSections.move.length && !migrateSections.keep.length" class="em-empty">
          当前环境没有手工规则可迁移，也没有需要说明的留守规则；执行不会产生任何变更。
        </div>
        <div v-if="migrateSections.move.length" class="em-group">
          <div class="em-group-title">将迁移（仅切换所属环境）</div>
          <div v-for="row in migrateSections.move" :key="row.kind" class="em-row is-move">
            <PtBadge tone="accent">{{ row.kind }}</PtBadge><span>{{ row.text }}</span>
          </div>
        </div>
        <div v-if="migrateSections.keep.length" class="em-group">
          <div class="em-group-title">留在原环境（本次不动）</div>
          <div v-for="row in migrateSections.keep" :key="row.kind" class="em-row is-keep">
            <PtBadge tone="neutral">{{ row.kind }}</PtBadge><span>{{ row.text }}</span>
          </div>
        </div>
        <div v-if="migrateSections.conflicts.length" class="em-group">
          <div class="em-group-title">目标环境遮蔽冲突（提示，不拦截）</div>
          <div v-for="(row, index) in migrateSections.conflicts" :key="index" class="em-row is-conflict">
            <PtBadge tone="warn">{{ row.kind }}</PtBadge>
            <span>{{ row.text }}<em class="em-note">{{ row.note }}</em></span>
          </div>
        </div>
        <p class="em-target-flag">
          {{ migrateDialog.preview.targetExists
            ? `目标环境「${migrateDialog.preview.targetCode}」已存在，规则将并入。`
            : `将新建环境「${migrateDialog.preview.targetCode}」并迁入规则。` }}
        </p>
      </div>

      <template #footer>
        <span v-if="!migrateGate.ok && migrateDialog.preview" class="em-foot-hint">{{ migrateGate.reason }}</span>
        <el-button size="small" @click="migrateDialog.visible = false">取消</el-button>
        <el-button
          size="small"
          type="primary"
          :disabled="!migrateGate.ok"
          :loading="migrateDialog.executing"
          data-testid="em-execute-btn"
          @click="executeMigrate"
        >执行迁移</el-button>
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

.project-search-input {
  width: 100%;
}

.project-item {
  align-items: flex-start;
}

.project-item.is-active .project-mark {
  border-color: var(--pt-accent);
}

.project-item-name {
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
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

.project-mark-lg {
  width: 40px;
  height: 40px;
  border-radius: 10px;
  font-size: 13px;
}

.projects-detail {
  min-width: 0;
}

.project-detail-heading {
  display: flex;
  align-items: flex-start;
  gap: var(--pt-space-3);
}

.project-detail-title-text {
  min-width: 0;
}

.project-detail-title-text h2 {
  overflow-wrap: anywhere;
}

.more-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  padding: 0;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-sm);
  background: var(--pt-panel);
  color: var(--pt-muted);
  cursor: pointer;
}

.more-btn:hover {
  background: var(--pt-row-hover);
  border-color: var(--pt-line);
  color: var(--pt-text);
}

.mono {
  font-family: var(--pt-mono);
}

.muted {
  color: var(--pt-faint);
}

.block-note {
  margin: 0;
  font-size: var(--pt-font-xs);
  line-height: 1.6;
}

.section-alert {
  margin-bottom: var(--pt-space-3);
}

.inline-form-card {
  padding: var(--pt-space-3);
  margin-bottom: var(--pt-space-3);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-surface-2);
}

.inline-form-card :deep(.el-form-item) {
  margin-bottom: 12px;
}

.inline-form-card :deep(.el-form-item__content > .muted) {
  flex: 0 0 100%;
  margin-top: 2px;
  line-height: 1.5;
}

.inline-form-card :deep(.el-form-item:last-child) {
  margin-bottom: 0;
}

.inline-form-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(190px, 1fr));
  gap: 0 var(--pt-space-3);
}

.inline-form-grid .switch-row {
  min-height: 32px;
}

.inline-form-actions {
  display: flex;
  justify-content: flex-end;
  gap: var(--pt-space-2);
  margin-top: var(--pt-space-2);
}

.inline-form-row {
  display: flex;
  align-items: flex-end;
  flex-wrap: wrap;
  gap: 0 var(--pt-space-3);
  margin-bottom: var(--pt-space-2);
}

.inline-form-row :deep(.el-form-item) {
  margin-bottom: 8px;
  margin-right: 0;
}

.switch-row {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  min-height: 32px;
}

.switch-row .muted {
  font-size: var(--pt-font-xs);
  line-height: 1.5;
}

.personal-env-action {
  margin-bottom: var(--pt-space-3);
}

.env-workspace {
  display: grid;
  grid-template-columns: minmax(170px, 220px) minmax(0, 1fr);
  gap: var(--pt-space-3);
  align-items: start;
  min-height: 120px;
}

.env-list {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: var(--pt-space-2);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-bg);
}

.env-item {
  display: flex;
  flex-direction: column;
  gap: 4px;
  width: 100%;
  padding: 7px 8px;
  border: 1px solid transparent;
  border-radius: var(--pt-r-sm);
  background: transparent;
  color: var(--pt-text);
  text-align: left;
  cursor: pointer;
}

.env-item:hover {
  background: var(--pt-row-hover);
}

.env-item:focus-visible {
  border-color: var(--pt-accent);
}

.env-item.is-active {
  background: var(--pt-accent-soft);
  border-color: var(--pt-accent-line);
}

.env-item-main {
  display: flex;
  align-items: baseline;
  gap: 6px;
  min-width: 0;
}

.env-item-code {
  font-size: var(--pt-font-xs);
  font-weight: 700;
  color: var(--pt-text);
}

.env-item-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 11px;
  color: var(--pt-faint);
}

.env-item-flags {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}

.env-detail {
  min-width: 0;
  padding: var(--pt-space-3);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel);
}

.env-detail-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: var(--pt-space-2);
  min-height: 140px;
  text-align: center;
  border-style: dashed;
  background: transparent;
  font-size: var(--pt-font-xs);
}

.env-detail-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--pt-space-2);
  flex-wrap: wrap;
  margin-bottom: var(--pt-space-3);
}

.env-detail-title-wrap {
  min-width: 0;
}

.env-detail-title {
  margin: 0 0 4px;
  font-size: var(--pt-font-base);
  font-weight: 650;
  overflow-wrap: anywhere;
}

.env-actions {
  display: flex;
  flex-wrap: wrap;
  gap: var(--pt-space-1);
  justify-content: flex-end;
}

.env-actions :deep(.el-button + .el-button) {
  margin-left: 0;
}

.env-edit-card :deep(.el-alert) {
  margin-bottom: var(--pt-space-3);
}

.tag-inline {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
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

.webhook-value {
  overflow-wrap: anywhere;
}

.grants-block {
  margin-top: var(--pt-space-4);
  padding-top: var(--pt-space-3);
  border-top: 1px dashed var(--pt-line);
}

.grants-block :deep(.el-alert) {
  margin-bottom: var(--pt-space-2);
}

.row-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-height: 36px;
}

.member-row {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  padding: 5px 8px;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-sm);
  background: var(--pt-bg);
}

.member-name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--pt-font-xs);
}

.row-select {
  width: 112px;
  flex: none;
}

.row-select-wide {
  width: 132px;
}

.row-static {
  font-size: var(--pt-font-xs);
}

.md-field-wide {
  grid-column: 1 / -1;
}

.import-steps {
  margin-bottom: var(--pt-space-4);
}

.import-pick {
  display: flex;
  align-items: center;
  gap: var(--pt-space-3);
  flex-wrap: wrap;
  margin-top: var(--pt-space-4);
}

.import-errors {
  margin-top: var(--pt-space-3);
}

.import-mode {
  margin-top: var(--pt-space-4);
}

.import-mode-title {
  margin-bottom: 6px;
}

.import-mode-note {
  margin-top: 6px;
  font-size: var(--pt-font-xs);
  line-height: 1.6;
}

@media (max-width: 1320px) {
  .env-workspace {
    grid-template-columns: 1fr;
  }

  .env-list {
    flex-direction: row;
    flex-wrap: wrap;
  }

  .env-item {
    width: auto;
    min-width: 140px;
    flex: 1;
  }
}

@media (max-width: 760px) {
  .inline-form-row {
    align-items: stretch;
  }

  .inline-form-row :deep(.el-form-item) {
    width: 100%;
  }

  .row-select-wide,
  .row-select {
    width: 100%;
  }

  .env-actions {
    justify-content: flex-start;
  }
}

/* 一键迁移向导 */
.em-source {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 13px;
  margin-bottom: 10px;
}
.em-source code {
  background: var(--pt-fill-quaternary, rgba(125, 125, 125, 0.12));
  border-radius: 4px;
  padding: 1px 6px;
}
.em-muted {
  color: var(--pt-text-secondary, #79808c);
  font-size: 12px;
  width: 100%;
}
.em-fields {
  display: flex;
  gap: 8px;
  align-items: center;
}
.em-hint {
  margin: 8px 0 0;
  font-size: 12px;
}
.em-hint.is-error {
  color: var(--el-color-danger, #d03050);
}
.em-hint.is-notice {
  color: var(--el-color-warning, #e6a23c);
}
.em-preview {
  margin-top: 12px;
  border: 1px solid var(--pt-border, rgba(125, 125, 125, 0.2));
  border-radius: 8px;
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.em-empty {
  font-size: 12px;
  color: var(--pt-text-secondary, #79808c);
}
.em-group-title {
  font-size: 12px;
  font-weight: 600;
  margin-bottom: 4px;
}
.em-row {
  display: flex;
  align-items: baseline;
  gap: 8px;
  font-size: 12.5px;
  margin-bottom: 3px;
}
.em-row .em-note {
  display: block;
  font-style: normal;
  color: var(--pt-text-secondary, #79808c);
  font-size: 11.5px;
}
.em-target-flag {
  margin: 0;
  font-size: 12px;
  color: var(--pt-text-secondary, #79808c);
}
.em-foot-hint {
  float: left;
  font-size: 12px;
  color: var(--el-color-warning, #e6a23c);
  line-height: 24px;
}
</style>
