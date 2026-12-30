<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElButton, ElDialog, ElMessage } from './element'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import { useProjectStore } from './store/project'
import { useAuthStore } from './store/auth'
import { listAgents } from './api/projects'
import { listMethodRules } from './api/methodRules'
import { backendBaseUrl } from './utils/endpoint'
import { findDirtyDraftGuard } from './utils/draftGuard'
import { envSwitchTarget } from './utils/envRoute'
import PtIcon from './components/ui/PtIcon.vue'

const store = useProjectStore()
const auth = useAuthStore()
const route = useRoute()
const router = useRouter()
const invalidRuleCount = ref(0)
const agentState = ref('none')
const onlineAgentCount = ref(0)
const adminMenuVisible = ref(false)
const mobileNavVisible = ref(false)
let badgeTimer = null

const agentOffline = computed(() => agentState.value === 'offline')
// The probe only powers method mocks, MQ/cache subscriptions and outbound interception.
// Never let its state read as "HTTP Mock is unavailable" — HTTP Mock works without a probe.
const agentStatusText = computed(() => {
  if (agentState.value === 'online') {
    return `${onlineAgentCount.value} 个探针在线`
  }
  if (agentState.value === 'offline') return '探针离线 · HTTP Mock 正常'
  return '未接入探针 · HTTP Mock 正常'
})
const agentStatusHint = computed(() => {
  if (agentState.value === 'online') return '方法 Mock、MQ/缓存订阅与出站拦截已可下发'
  return '探针只影响方法 Mock、MQ/缓存订阅与出站拦截；HTTP Mock、调用日志和调试台不依赖探针'
})
const agentStatusClass = computed(() => `is-${agentState.value}`)
const draftDialogVisible = ref(false)
const draftSaving = ref(false)
const pendingDraftGuard = ref(null)
const pendingScopeAction = ref(null)
const scopePickerKey = ref(0)
const userInitial = computed(() => (auth.displayName || '本机用户').slice(0, 1).toUpperCase())
const roleText = computed(() => {
  if (auth.isLocal) return '本机免登录'
  const roles = auth.user?.roles || []
  return roles.includes('ROLE_ADMIN') ? '管理员' : '成员'
})

const LEGACY_PATHS = {
  'http-rules': '/http-rules',
  'method-rules': '/method-rules',
  templates: '/templates',
  mq: '/mq',
  cache: '/cache',
  logs: '/logs',
  debug: '/debug',
  agent: '/agent',
  'frontend-onboard': '/frontend-onboard',
  recordings: '/recordings',
  scenarios: '/scenarios',
  'active-rules': '/active-rules',
  activity: '/activity',
  recycle: '/recycle'
}

const GLOBAL_PATHS = {
  projects: '/projects',
  settings: '/settings'
}

const SECTION_LABELS = {
  overview: '概览',
  'http-rules': 'HTTP Mock',
  'method-rules': '方法 Mock',
  templates: '规则模板',
  mq: '消息 Mock',
  cache: '缓存 Mock',
  logs: '调用日志',
  debug: '调试台',
  agent: '探针接入',
  'frontend-onboard': '前端接入',
  recordings: '流量录制',
  scenarios: '场景切换',
  'active-rules': '生效中的 Mock',
  activity: '活动流',
  recycle: '回收站',
  projects: '项目与成员',
  settings: '设置'
}

const currentSection = computed(() => {
  if (route.meta.section) return route.meta.section
  const hit = Object.entries(LEGACY_PATHS).find(([, path]) => path === route.path)
  return hit ? hit[0] : 'overview'
})

const scopeBase = computed(() => {
  const project = store.currentProject
  const environment = store.currentEnvironment
  if (!project || !environment) return null
  return `/p/${project.code}/e/${environment.code}`
})

const scopedBase = computed(() => {
  if (!route.meta.scoped) return null
  return `/p/${route.params.projectCode}/e/${route.params.envCode}`
})

function sectionPath(section) {
  if (route.meta.scoped) return `${scopedBase.value}/${section}`
  // Keep a legacy flat URL active while it is open; every other entry point
  // resolves to the shareable scoped URL when a project and environment exist.
  if (LEGACY_PATHS[section] === route.path) return route.path
  if (scopeBase.value) return `${scopeBase.value}/${section}`
  return LEGACY_PATHS[section] || '/projects'
}

const menuGroups = computed(() => [
  {
    title: '常用',
    items: [
      { key: 'overview', label: '概览', icon: 'grid' },
      { key: 'http-rules', label: 'HTTP Mock', icon: 'link' },
      { key: 'scenarios', label: '场景切换', icon: 'layers' },
      { key: 'method-rules', label: '方法 Mock', icon: 'zap', badge: invalidRuleCount.value },
      { key: 'logs', label: '调用日志', icon: 'file' },
      { key: 'debug', label: '调试台', icon: 'terminal' }
    ]
  },
  {
    title: '运行与配置',
    items: [
      { key: 'active-rules', label: '生效中的 Mock', icon: 'activity' },
      { key: 'mq', label: '消息 Mock', icon: 'send' },
      { key: 'cache', label: '缓存 Mock', icon: 'database' }
    ]
  },
  {
    title: '更多工具',
    items: [
      { key: 'templates', label: '规则模板', icon: 'layers' },
      { key: 'agent', label: '探针接入', icon: 'target', badgeText: agentOffline.value ? '离线' : '' },
      { key: 'frontend-onboard', label: '前端接入', icon: 'link' },
      { key: 'recordings', label: '流量录制', icon: 'play' }
    ]
  },
  {
    title: '工作区',
    items: [
      { key: 'projects', label: '项目与成员', icon: 'box' },
      { key: 'settings', label: '设置', icon: 'settings' }
    ]
  }
])

const activeSection = computed(() => {
  if (route.path === GLOBAL_PATHS.projects) return 'projects'
  if (route.path === GLOBAL_PATHS.settings) return 'settings'
  return currentSection.value
})
const currentProjectName = computed(() => store.currentProject?.name || '未选择项目')
const currentEnvName = computed(() => store.currentEnvironment?.name || '未选择环境')
const scopeFallbackDismissed = ref(false)
const scopeFallback = computed(() => {
  const from = route.query.envFallback
  const to = route.query.envFallbackTo
  if (typeof from !== 'string' || typeof to !== 'string' || !from || !to) return null
  return { from, to }
})
watch(
  () => route.fullPath,
  () => { scopeFallbackDismissed.value = false }
)

function projectLabel(project) {
  if (!project) return ''
  const access = project.access && !['OWNER', 'ADMIN'].includes(project.access)
    ? ` · ${project.access}`
    : ''
  return `${project.name} · ${project.code}${access}`
}

function environmentLabel(environment) {
  if (!environment) return ''
  let label = `${environment.name} · ${environment.code}`
  if (environment.isDefault) label += ' · 默认'
  label += environment.personal ? ' · 个人' : ' · 共享'
  return label
}

function loadProjectsIfNeeded() {
  if (auth.user && !auth.user.mustChangePassword && !store.loading) {
    store.loadProjects().catch(() => {})
  }
}

onMounted(() => {
  loadProjectsIfNeeded()
  refreshBadges()
  badgeTimer = setInterval(refreshBadges, 20000)
  if (route.query.scopeError) {
    ElMessage.error('链接中的项目或环境不存在，已返回项目与成员')
  }
})
onBeforeUnmount(() => clearInterval(badgeTimer))
watch(() => auth.user, loadProjectsIfNeeded)
watch(() => auth.user?.mustChangePassword, loadProjectsIfNeeded)
watch(() => [store.currentId, store.currentEnvironmentId], refreshBadges)

async function refreshBadges() {
  if (!auth.user || !store.currentId) {
    invalidRuleCount.value = 0
    agentState.value = 'none'
    onlineAgentCount.value = 0
    return
  }
  const projectId = store.currentId
  const environmentId = store.currentEnvironmentId
  const environmentCode = store.currentEnvironmentCode
  try {
    const { data } = await listMethodRules(projectId)
    if (store.currentId !== projectId) return
    invalidRuleCount.value = (data || []).filter(
      (rule) => rule.validationStatus === 'INVALID'
        && (!environmentId || !rule.environmentId || rule.environmentId === environmentId)
    ).length
  } catch (error) {
    invalidRuleCount.value = 0
  }
  try {
    const { data } = await listAgents(projectId)
    if (store.currentId !== projectId) return
    const inEnvironment = (data || []).filter(
      (agent) => !environmentCode || agent.environment === environmentCode
    )
    // No agent at all is "未接入", not an error badge.
    onlineAgentCount.value = inEnvironment.filter((agent) => agent.online).length
    agentState.value = inEnvironment.length
      ? (onlineAgentCount.value ? 'online' : 'offline')
      : 'none'
  } catch (error) {
    agentState.value = 'none'
    onlineAgentCount.value = 0
  }
}

function resetDraftSwitch() {
  pendingDraftGuard.value = null
  pendingScopeAction.value = null
  draftSaving.value = false
}

function closeDraftDialog() {
  draftDialogVisible.value = false
  scopePickerKey.value += 1
}

function cancelDraftSwitch() {
  closeDraftDialog()
  resetDraftSwitch()
}

function onDraftDialogClosed() {
  // Escape / backdrop close must not leave a pending scope change behind.
  if (!pendingScopeAction.value) return
  scopePickerKey.value += 1
  resetDraftSwitch()
}

async function saveDraftAndSwitch() {
  const guard = pendingDraftGuard.value
  const action = pendingScopeAction.value
  if (!guard || !action) {
    closeDraftDialog()
    resetDraftSwitch()
    return
  }
  draftSaving.value = true
  let saved = false
  try {
    saved = (await guard.save?.()) === true
  } catch (error) {
    saved = false
  } finally {
    draftSaving.value = false
  }
  closeDraftDialog()
  resetDraftSwitch()
  if (!saved) return
  await action()
}

async function discardDraftAndSwitch() {
  const guard = pendingDraftGuard.value
  const action = pendingScopeAction.value
  if (!guard || !action) {
    closeDraftDialog()
    resetDraftSwitch()
    return
  }
  guard.discard?.()
  closeDraftDialog()
  resetDraftSwitch()
  await action()
}

async function requestScopeChange(action) {
  if (draftDialogVisible.value) return
  let guard = null
  try {
    guard = findDirtyDraftGuard()
  } catch (error) {
    guard = null
  }
  if (!guard) {
    await action()
    return
  }
  pendingDraftGuard.value = guard
  pendingScopeAction.value = action
  draftDialogVisible.value = true
}

async function onProjectChange(id) {
  if (id === store.currentId) return
  await requestScopeChange(async () => {
    const target = store.projects.find((project) => project.id === id)
    if (!target) return
    const environments = await store.selectProject(id)
    if (!environments || !environments.length) {
      ElMessage.warning('该项目下还没有环境，请先在“项目与成员”中创建')
      if (route.meta.scoped) router.push('/projects')
      return
    }
    const keepCode = route.meta.scoped ? route.params.envCode : ''
    const environment =
      environments.find((item) => item.code === keepCode) ||
      environments.find((item) => item.isDefault) ||
      environments[0]
    store.selectEnvironment(environment.id)
    if (route.meta.scoped) {
      router.push(`/p/${target.code}/e/${environment.code}/${currentSection.value}`)
    }
  })
}

async function onEnvironmentChange(id) {
  if (id === store.currentEnvironmentId) return
  await requestScopeChange(async () => {
    store.selectEnvironment(id)
    const project = store.currentProject
    const environment = store.environments.find((item) => item.id === id)
    if (!project || !environment) return
    // Rewrite the address bar (including legacy flat pages) so a refresh keeps this environment.
    const target = envSwitchTarget(route, project.code, environment.code)
    if (target) router.push(target)
  })
}

function go(target) {
  adminMenuVisible.value = false
  mobileNavVisible.value = false
  if (target === 'projects') {
    router.push(GLOBAL_PATHS.projects)
    return
  }
  if (target === 'settings') {
    router.push(GLOBAL_PATHS.settings)
    return
  }
  if (target === 'api') {
    // The UI dev server does not proxy Swagger, so a relative URL would open the SPA.
    window.open(`${backendBaseUrl}/swagger-ui.html`, '_blank', 'noopener')
    return
  }
  router.push(sectionPath(target))
}

function onQuickCreate(command) {
  mobileNavVisible.value = false
  if (command === 'http') {
    router.push({ path: sectionPath('http-rules'), query: { new: '1' } })
    return
  }
  if (command === 'method') {
    router.push({ path: sectionPath('method-rules'), query: { new: '1' } })
    return
  }
  if (command === 'mq') {
    router.push({ path: sectionPath('mq'), query: { newTopic: '1' } })
  }
}

watch(
  () => route.fullPath,
  () => {
    mobileNavVisible.value = false
    adminMenuVisible.value = false
  }
)
</script>

<template>
  <el-config-provider :locale="zhCn">
    <div class="pt-shell">
    <a class="skip-link" href="#main-content">跳到主内容</a>

    <aside class="pt-side" :class="{ 'is-open': mobileNavVisible }">
      <router-link to="/" class="side-brand" @click="mobileNavVisible = false">
        <span class="brand-mark" aria-hidden="true">M</span>
        <span class="brand-text">
          <strong>Mock Platform</strong>
          <small>接口 Mock 协作平台</small>
        </span>
      </router-link>

      <nav class="side-nav" aria-label="主导航">
        <div v-for="group in menuGroups" :key="group.title" class="nav-group">
          <div class="nav-group-title">{{ group.title }}</div>
          <button
            v-for="item in group.items"
            :key="item.key"
            type="button"
            class="side-link"
            :class="{ 'is-active': activeSection === item.key }"
            @click="go(item.key)"
          >
            <PtIcon :name="item.icon" :size="15" class="side-link-icon" />
            <span class="side-link-label">{{ item.label }}</span>
            <span v-if="item.badge" class="side-count">{{ item.badge }}</span>
            <span v-else-if="item.badgeText" class="side-count is-warn">{{ item.badgeText }}</span>
          </button>
        </div>
      </nav>

      <div class="side-foot">
        <button type="button" class="side-workspace" @click="go('projects')">
          <span class="workspace-avatar">{{ (store.currentProject?.code || 'P').slice(0, 2).toUpperCase() }}</span>
          <span class="workspace-text">
            <strong>{{ currentProjectName }}</strong>
            <small>{{ currentEnvName }}</small>
          </span>
          <PtIcon name="chev" :size="14" class="workspace-chev" />
        </button>

        <button
          type="button"
          class="side-oncall"
          :class="agentStatusClass"
          :title="agentStatusHint"
          @click="go('agent')"
        >
          <span class="oncall-dot" aria-hidden="true" />
          <span class="oncall-text">{{ agentStatusText }}</span>
          <span class="oncall-action">查看</span>
        </button>
      </div>
    </aside>

    <div
      v-if="mobileNavVisible"
      class="nav-scrim"
      aria-hidden="true"
      @click="mobileNavVisible = false"
    />

    <div class="pt-app">
      <header class="pt-topbar">
        <div class="topbar-left">
          <button
            type="button"
            class="nav-toggle"
            aria-label="打开导航"
            :aria-expanded="mobileNavVisible"
            @click="mobileNavVisible = !mobileNavVisible"
          >
            <span class="nav-toggle-bars" aria-hidden="true"><i /><i /><i /></span>
          </button>
          <div class="crumb">
            <span class="crumb-current">{{ SECTION_LABELS[currentSection] || '概览' }}</span>
            <span class="crumb-sep" aria-hidden="true">/</span>
            <span class="crumb-muted">{{ currentProjectName }}</span>
            <span class="crumb-sep" aria-hidden="true">/</span>
            <span class="crumb-muted">{{ currentEnvName }}</span>
          </div>
        </div>

        <div class="topbar-actions">
          <div class="scope-picker" :key="scopePickerKey">
            <el-select
              :model-value="store.currentId"
              placeholder="选择项目"
              size="small"
              filterable
              class="scope-select scope-project"
              :disabled="!store.projects.length"
              @change="onProjectChange"
            >
              <el-option
                v-for="project in store.projects"
                :key="project.id"
                :label="projectLabel(project)"
                :value="project.id"
              />
            </el-select>
            <span class="scope-divider" aria-hidden="true" />
            <el-select
              :model-value="store.currentEnvironmentId"
              placeholder="选择环境"
              size="small"
              class="scope-select scope-environment"
              :disabled="!store.environments.length"
              @change="onEnvironmentChange"
            >
              <el-option
                v-for="environment in store.environments"
                :key="environment.id"
                :label="environmentLabel(environment)"
                :value="environment.id"
              />
            </el-select>
          </div>

          <el-dropdown trigger="click" placement="bottom-end" @command="onQuickCreate">
            <el-button type="primary" size="small" class="create-btn">
              <span class="create-plus" aria-hidden="true">+</span>
              <span class="create-label">新建 Mock</span>
            </el-button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item command="http">HTTP 接口 Mock</el-dropdown-item>
                <el-dropdown-item command="method">Java 方法 Mock</el-dropdown-item>
                <el-dropdown-item command="mq">消息 Topic</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>

          <el-popover
            v-model:visible="adminMenuVisible"
            placement="bottom-end"
            :width="292"
            trigger="click"
            popper-class="account-popover"
            :show-arrow="false"
            :offset="10"
          >
            <template #reference>
              <button
                type="button"
                class="account-trigger"
                :aria-expanded="adminMenuVisible"
                aria-haspopup="menu"
              >
                <span class="account-avatar" aria-hidden="true">{{ userInitial }}</span>
                <span class="account-name">{{ auth.displayName || '本机用户' }}</span>
                <span class="account-caret" aria-hidden="true" />
              </button>
            </template>

            <div class="admin-menu" role="menu">
              <div class="admin-user">
                <div class="admin-user-name">
                  {{ auth.displayName || '本机用户' }}
                  <span v-if="auth.isLocal" class="pt-badge pt-badge--neutral">本机</span>
                </div>
                <div class="admin-user-meta">{{ roleText }}</div>
              </div>

              <button
                type="button"
                class="admin-status"
                :class="agentStatusClass"
                @click="go('agent')"
              >
                <span class="admin-status-dot" aria-hidden="true" />
                <span class="admin-status-text">{{ agentStatusText }}</span>
                <span class="admin-status-action">查看</span>
              </button>

              <div class="admin-group-label">管理与审计</div>
              <button type="button" class="admin-item" role="menuitem" @click="go('projects')">
                <span>项目与成员</span>
                <small>项目、环境与访问权限</small>
              </button>
              <button type="button" class="admin-item" role="menuitem" @click="go('activity')">
                <span>活动流</span>
                <small>规则的变更与审计记录</small>
              </button>
              <button type="button" class="admin-item" role="menuitem" @click="go('recycle')">
                <span>回收站</span>
                <small>恢复 30 天内删除的规则</small>
              </button>
              <button type="button" class="admin-item" role="menuitem" @click="go('settings')">
                <span>设置</span>
                <small>账号与默认范围</small>
              </button>

              <div class="admin-divider" />
              <button type="button" class="admin-item" role="menuitem" @click="go('api')">
                <span>接口文档</span>
                <small>Swagger UI</small>
              </button>
              <p class="admin-footnote">
                本机免登录模式。
              </p>
            </div>
          </el-popover>
        </div>
      </header>

      <main id="main-content" class="pt-content">
        <el-alert
          v-if="scopeFallback && !scopeFallbackDismissed"
          class="scope-fallback"
          type="warning"
          show-icon
          :closable="true"
          :title="`环境 ${scopeFallback.from} 不存在，已切到 ${scopeFallback.to}`"
          description="链接里的环境编码不存在或当前账号无权访问；已打开同一页面的可用环境，地址栏也已更新。"
          @close="scopeFallbackDismissed = true"
        />
        <router-view />
      </main>
    </div>
  </div>

  <el-dialog
    v-model="draftDialogVisible"
    title="切换范围前处理未保存的规则"
    width="440px"
    append-to-body
    :show-close="false"
    :close-on-click-modal="false"
    @closed="onDraftDialogClosed"
  >
    <p class="draft-dialog-text">
      当前规则还有未保存的修改。切换项目或环境会清空编辑区，请先选择处理方式。
    </p>
    <p class="draft-dialog-hint">保存会按表单里选择的环境写入，不会改变副本默认停用的安全设置。</p>
    <template #footer>
      <div class="draft-dialog-actions">
        <el-button :disabled="draftSaving" @click="cancelDraftSwitch">取消切换</el-button>
        <el-button :disabled="draftSaving" @click="discardDraftAndSwitch">放弃并切换</el-button>
        <el-button type="primary" :loading="draftSaving" @click="saveDraftAndSwitch">保存并切换</el-button>
      </div>
    </template>
  </el-dialog>
  </el-config-provider>
</template>

<style scoped>
.pt-shell {
  display: flex;
  min-height: 100vh;
  background: var(--pt-bg);
}

/* ---------- Sidebar ---------- */
.pt-side {
  width: var(--pt-side-w);
  flex: none;
  height: 100vh;
  position: sticky;
  top: 0;
  display: flex;
  flex-direction: column;
  padding: 16px 12px 12px;
  background: var(--pt-side-bg);
  border-right: 1px solid var(--pt-line-soft);
  z-index: 30;
}

.side-brand {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 4px 8px 18px;
  text-decoration: none;
  color: inherit;
}

.brand-mark {
  width: 28px;
  height: 28px;
  flex: none;
  display: grid;
  place-items: center;
  border-radius: 8px;
  background: var(--pt-brand-gradient);
  color: var(--pt-white);
  font-size: 14px;
  font-weight: 800;
  letter-spacing: -0.4px;
  box-shadow: var(--pt-brand-shadow);
}

.brand-text {
  display: flex;
  flex-direction: column;
  min-width: 0;
  line-height: 1.25;
}

.brand-text strong {
  font-size: 13px;
  font-weight: 700;
  color: var(--pt-text);
  letter-spacing: -0.1px;
}

.brand-text small {
  margin-top: 1px;
  font-size: 10.5px;
  color: var(--pt-faint);
}

.side-nav {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 0 4px;
}

.nav-group + .nav-group {
  margin-top: 14px;
}

.nav-group-title {
  padding: 0 8px 6px;
  font-size: 10px;
  font-weight: 700;
  letter-spacing: 0.08em;
  color: var(--pt-faint);
  text-transform: uppercase;
}

.side-link {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 9px;
  height: 32px;
  padding: 0 9px;
  margin-bottom: 1px;
  border: none;
  border-radius: 7px;
  background: transparent;
  color: var(--pt-muted);
  font-size: 13px;
  font-family: inherit;
  text-align: left;
  cursor: pointer;
  transition:
    background-color var(--pt-dur-fast) var(--pt-ease-out),
    color var(--pt-dur-fast) var(--pt-ease-out);
}

.side-link:hover {
  background: var(--pt-row-hover);
  color: var(--pt-text);
}

.side-link.is-active {
  background: var(--pt-accent-soft);
  color: var(--pt-accent-text);
  font-weight: 600;
}

.side-link-icon {
  flex: none;
  color: var(--pt-faint);
}

.side-link.is-active .side-link-icon {
  color: var(--pt-accent);
}

.side-link-label {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.side-count {
  flex: none;
  min-width: 18px;
  height: 17px;
  padding: 0 5px;
  display: inline-grid;
  place-items: center;
  border-radius: 99px;
  background: var(--pt-p0-soft);
  color: var(--pt-p0-text);
  font-size: 10.5px;
  font-weight: 700;
}

.side-count.is-warn {
  background: var(--pt-warn-soft);
  color: var(--pt-warn-text);
}

.side-foot {
  flex: none;
  padding-top: 10px;
  margin-top: 8px;
  border-top: 1px solid var(--pt-line-soft);
}

.side-workspace {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 8px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 9px;
  background: var(--pt-panel);
  text-align: left;
  font-family: inherit;
  cursor: pointer;
  transition:
    border-color var(--pt-dur-fast) var(--pt-ease-out),
    box-shadow var(--pt-dur-base) var(--pt-ease-out);
}

.side-workspace:hover {
  border-color: var(--pt-line);
  box-shadow: var(--pt-shadow-card);
}

.workspace-avatar {
  width: 26px;
  height: 26px;
  flex: none;
  display: grid;
  place-items: center;
  border-radius: 7px;
  background: var(--pt-panel-2);
  border: 1px solid var(--pt-line-soft);
  color: var(--pt-muted);
  font-size: 10.5px;
  font-weight: 700;
}

.workspace-text {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  line-height: 1.3;
}

.workspace-text strong {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12px;
  font-weight: 600;
  color: var(--pt-text);
}

.workspace-text small {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 10.5px;
  color: var(--pt-faint);
}

.workspace-chev {
  flex: none;
  color: var(--pt-faint);
}

.side-oncall {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 7px;
  margin-top: 6px;
  padding: 6px 8px;
  border: none;
  border-radius: 7px;
  background: transparent;
  color: var(--pt-faint);
  font-size: 11px;
  font-family: inherit;
  text-align: left;
  cursor: pointer;
}

.side-oncall:hover {
  background: var(--pt-row-hover);
}

.oncall-dot {
  width: 6px;
  height: 6px;
  flex: none;
  border-radius: 50%;
  background: var(--pt-faint);
}

.side-oncall.is-online .oncall-dot {
  background: var(--pt-ok);
  box-shadow: 0 0 0 3px var(--pt-ok-ring);
}

.side-oncall.is-offline .oncall-dot {
  background: var(--pt-warn);
}

.oncall-text {
  flex: 1;
  min-width: 0;
  white-space: normal;
  overflow-wrap: anywhere;
  line-height: 1.35;
}

.oncall-action {
  flex: none;
  color: var(--pt-accent-text);
}

/* ---------- App column / topbar ---------- */
.pt-app {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
}

.pt-topbar {
  position: sticky;
  top: 0;
  z-index: 20;
  height: var(--pt-header-h);
  flex: none;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 0 22px;
  background: var(--pt-topbar);
  backdrop-filter: blur(var(--pt-glass-blur)) saturate(140%);
  -webkit-backdrop-filter: blur(var(--pt-glass-blur)) saturate(140%);
  border-bottom: 1px solid var(--pt-line-soft);
}

.topbar-left {
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 10px;
}

.crumb {
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 12px;
  white-space: nowrap;
  overflow: hidden;
}

.crumb-current {
  color: var(--pt-text);
  font-weight: 600;
}

.crumb-sep {
  color: var(--pt-line);
}

.crumb-muted {
  color: var(--pt-faint);
  overflow: hidden;
  text-overflow: ellipsis;
}

.topbar-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex: none;
}

.scope-picker {
  display: flex;
  align-items: center;
  gap: 0;
  width: 430px;
  max-width: 40vw;
  padding: 2px;
  border: 1px solid var(--pt-line);
  border-radius: 9px;
  background: var(--pt-panel);
}

.scope-select {
  flex: 1;
  min-width: 0;
}

.scope-select :deep(.el-select__wrapper) {
  min-height: 26px;
  padding: 1px 8px;
  border: none;
  background: transparent;
  box-shadow: none;
  font-size: 12px;
}

.scope-select :deep(.el-select__wrapper.is-focused) {
  box-shadow: none;
}

.scope-select :deep(.el-select__selected-item) {
  color: var(--pt-muted);
}

.scope-select :deep(.el-select__placeholder) {
  color: var(--pt-faint);
}

.scope-select :deep(.el-select__caret) {
  color: var(--pt-faint);
}

.scope-divider {
  width: 1px;
  height: 16px;
  background: var(--pt-line-soft);
  flex: none;
}

.create-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.create-plus {
  font-size: 14px;
  line-height: 1;
}

.account-trigger {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 3px 6px 3px 3px;
  border: 1px solid transparent;
  border-radius: 99px;
  background: transparent;
  color: var(--pt-muted);
  cursor: pointer;
  transition:
    background-color var(--pt-dur-fast) var(--pt-ease-out),
    border-color var(--pt-dur-fast) var(--pt-ease-out);
  font-family: inherit;
}

.account-trigger:hover,
.account-trigger[aria-expanded='true'] {
  background: var(--pt-panel);
  border-color: var(--pt-line);
}

.account-avatar {
  width: 25px;
  height: 25px;
  flex: none;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 50%;
  background: var(--pt-accent-soft);
  color: var(--pt-accent-text);
  box-shadow: 0 0 0 1.5px var(--pt-accent-line);
  font-size: 11px;
  font-weight: 700;
}

.account-name {
  max-width: 120px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12px;
}

.account-caret {
  width: 0;
  height: 0;
  border-left: 4px solid transparent;
  border-right: 4px solid transparent;
  border-top: 5px solid var(--pt-faint);
  margin-left: 1px;
}

.pt-content {
  flex: 1;
  min-width: 0;
}

.scope-fallback {
  margin: var(--pt-space-3) var(--pt-space-4) 0;
}

/* ---------- Account / management panel ---------- */
.admin-menu {
  margin: -4px;
  padding: 6px 0;
}

.admin-user {
  padding: 8px 16px 12px;
}

.admin-user-name {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--pt-text);
}

.admin-user-meta {
  margin-top: 2px;
  font-size: 11.5px;
  color: var(--pt-faint);
}

.admin-status {
  display: flex;
  align-items: center;
  gap: 8px;
  width: calc(100% - 16px);
  margin: 0 8px 8px;
  padding: 7px 10px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 8px;
  background: var(--pt-row-hover);
  color: var(--pt-muted);
  font-size: 11.5px;
  font-family: inherit;
  text-align: left;
  cursor: pointer;
}

.admin-status:hover {
  border-color: var(--pt-line);
  color: var(--pt-text);
}

.admin-status-dot {
  width: 7px;
  height: 7px;
  flex: none;
  border-radius: 50%;
  background: var(--pt-faint);
}

.admin-status.is-online .admin-status-dot {
  background: var(--pt-ok);
}

.admin-status.is-offline .admin-status-dot {
  background: var(--pt-warn);
}

.admin-status-text {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.admin-status-action {
  flex: none;
  color: var(--pt-accent-text);
  font-weight: 500;
}

.admin-group-label {
  padding: 8px 16px 4px;
  font-size: 10px;
  line-height: 16px;
  font-weight: 700;
  letter-spacing: 0.08em;
  color: var(--pt-faint);
  text-transform: uppercase;
}

.admin-item {
  display: flex;
  flex-direction: column;
  gap: 1px;
  width: 100%;
  padding: 7px 16px;
  border: none;
  background: transparent;
  text-align: left;
  color: var(--pt-text);
  font-size: 12.5px;
  font-family: inherit;
  cursor: pointer;
}

.admin-item:hover {
  background: var(--pt-row-hover);
}

.admin-item small {
  color: var(--pt-faint);
  font-size: 11px;
}

.admin-item-danger {
  color: var(--pt-p0-text);
}

.admin-divider {
  height: 1px;
  margin: 6px 0;
  background: var(--pt-line-soft);
}

.admin-footnote {
  margin: 0;
  padding: 4px 16px 6px;
  font-size: 11px;
  line-height: 16px;
  color: var(--pt-faint);
}

/* ---------- Mobile navigation ---------- */
.nav-toggle {
  display: none;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  flex: none;
  border: 1px solid var(--pt-line);
  border-radius: 7px;
  background: var(--pt-panel);
  cursor: pointer;
}

.nav-toggle-bars {
  display: flex;
  flex-direction: column;
  gap: 3px;
  width: 13px;
}

.nav-toggle-bars i {
  display: block;
  height: 1.5px;
  border-radius: 1px;
  background: var(--pt-muted);
}

.nav-scrim {
  display: none;
}

@media (max-width: 1060px) {
  .pt-side {
    position: fixed;
    top: 0;
    bottom: 0;
    left: 0;
    height: 100vh;
    transform: translateX(-100%);
    transition: transform var(--pt-dur-slow) var(--pt-ease-out);
    box-shadow: 12px 0 32px var(--pt-drawer-shadow);
  }
  .pt-side.is-open {
    transform: translateX(0);
  }
  .nav-toggle {
    display: inline-flex;
  }
  .nav-scrim {
    display: block;
    position: fixed;
    inset: 0;
    z-index: 25;
    background: var(--pt-scrim-soft);
  }
  .scope-picker {
    width: 340px;
  }
}

@media (prefers-reduced-motion: reduce) {
  .pt-side {
    transition: none;
  }
}

@media (max-width: 760px) {
  .pt-topbar {
    padding: 0 12px;
    gap: 8px;
  }
  .crumb {
    display: none;
  }
  .scope-picker {
    width: auto;
    max-width: 44vw;
  }
  .scope-project {
    max-width: 132px;
  }
  .scope-environment {
    max-width: 108px;
  }
  .account-name,
  .account-caret {
    display: none;
  }
  .create-btn {
    padding: 5px 8px;
  }
  .create-label {
    display: none;
  }
  .create-btn .create-plus {
    font-size: 16px;
  }
}

.draft-dialog-text {
  margin: 0;
  color: var(--pt-text);
  line-height: 1.65;
}

.draft-dialog-hint {
  margin: 8px 0 0;
  color: var(--pt-faint);
  font-size: 12.5px;
  line-height: 1.6;
}

.draft-dialog-actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 8px;
}
</style>
