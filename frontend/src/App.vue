<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useProjectStore } from './store/project'
import { useAuthStore } from './store/auth'
import { listAgents } from './api/projects'
import { listMethodRules } from './api/methodRules'

const store = useProjectStore()
const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

const isStandalone = computed(() => ['/login', '/change-password'].includes(route.path))
const invalidRuleCount = ref(0)
const agentState = ref('none')
const onlineAgentCount = ref(0)
const adminMenuVisible = ref(false)
const mobileNavVisible = ref(false)
let badgeTimer = null

const agentOffline = computed(() => agentState.value === 'offline')
const agentStatusText = computed(() => {
  if (agentState.value === 'online') {
    return `${onlineAgentCount.value} 个 Agent 在线`
  }
  if (agentState.value === 'offline') return '当前环境 Agent 离线'
  return '当前环境未接入 Agent'
})
const agentStatusClass = computed(() => `is-${agentState.value}`)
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
  agent: 'Agent 接入',
  'active-rules': '生效中的 Mock',
  activity: '活动流',
  recycle: '回收站'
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
    title: '运行态',
    items: [
      { key: 'overview', label: '概览' },
      { key: 'active-rules', label: '生效中的 Mock' },
      { key: 'logs', label: '调用日志' }
    ]
  },
  {
    title: '规则配置',
    items: [
      { key: 'http-rules', label: 'HTTP Mock' },
      { key: 'method-rules', label: '方法 Mock', badge: invalidRuleCount.value },
      { key: 'templates', label: '规则模板' },
      { key: 'mq', label: '消息 Mock' },
      { key: 'cache', label: '缓存 Mock' }
    ]
  },
  {
    title: '接入调试',
    items: [
      { key: 'debug', label: '调试台' },
      { key: 'agent', label: 'Agent 接入', badgeText: agentOffline.value ? '离线' : '' }
    ]
  }
])

const activeMenu = computed(() => {
  if (route.path === '/projects' || route.path === '/settings') {
    return route.path
  }
  if (route.meta.scoped || route.path === '/') return route.path
  return route.path
})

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

async function onProjectChange(id) {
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
}

function onEnvironmentChange(id) {
  store.selectEnvironment(id)
  if (!route.meta.scoped) return
  const project = store.currentProject
  const environment = store.environments.find((item) => item.id === id)
  if (!project || !environment) return
  router.push(`/p/${project.code}/e/${environment.code}/${currentSection.value}`)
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
    window.open('/swagger-ui.html', '_blank', 'noopener')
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

async function logout() {
  adminMenuVisible.value = false
  await auth.logout()
  router.push('/login')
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
  <router-view v-if="isStandalone" />

  <el-container v-else class="app-shell">
    <a class="skip-link" href="#main-content">跳到主内容</a>
    <el-header class="app-header">
      <button
        type="button"
        class="nav-toggle"
        aria-label="打开导航"
        :aria-expanded="mobileNavVisible"
        @click="mobileNavVisible = !mobileNavVisible"
      >
        <span class="nav-toggle-bars" aria-hidden="true"><i /><i /><i /></span>
      </button>

      <router-link to="/" class="app-brand">
        <span class="brand-mark">MP</span>
        <span class="brand-name">Mock Platform</span>
      </router-link>

      <div class="app-scope">
        <div class="scope-picker">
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
      </div>

      <div class="app-header-actions">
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
                <el-tag v-if="auth.isLocal" size="small" effect="plain">本机</el-tag>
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
            <button
              v-if="!auth.isLocal"
              type="button"
              class="admin-item admin-item-danger"
              role="menuitem"
              @click="logout"
            >
              <span>退出登录</span>
            </button>
            <p v-else class="admin-footnote">
              本机模式免登录，仅供 127.0.0.1 使用。
            </p>
          </div>
        </el-popover>
      </div>
    </el-header>

    <div
      v-if="mobileNavVisible"
      class="nav-scrim"
      aria-hidden="true"
      @click="mobileNavVisible = false"
    />
    <el-container class="app-body">
      <el-aside
        width="216px"
        class="app-aside"
        :class="{ 'is-open': mobileNavVisible }"
      >
        <nav class="app-nav" aria-label="主导航">
          <el-menu class="side-menu" router :default-active="activeMenu">
            <template v-for="group in menuGroups" :key="group.title">
              <div class="menu-group-title">{{ group.title }}</div>
              <el-menu-item
                v-for="item in group.items"
                :key="item.key"
                :index="item.path || sectionPath(item.key)"
              >
                <span>{{ item.label }}</span>
                <el-badge
                  v-if="item.badge"
                  :value="item.badge"
                  type="danger"
                  class="menu-badge"
                />
                <span v-else-if="item.badgeText" class="menu-badge-text">{{ item.badgeText }}</span>
              </el-menu-item>
            </template>
          </el-menu>
        </nav>
        <div class="aside-foot">
          <button type="button" class="aside-foot-link" @click="go('activity')">活动流</button>
          <span aria-hidden="true">·</span>
          <button type="button" class="aside-foot-link" @click="go('recycle')">回收站</button>
        </div>
      </el-aside>
      <el-main id="main-content">
        <router-view />
      </el-main>
    </el-container>
  </el-container>
</template>

<style scoped>
.scope-picker {
  display: flex;
  align-items: center;
  gap: 0;
  width: 520px;
  max-width: 100%;
  padding: 2px;
  border: 1px solid var(--mp-white-40);
  border-radius: var(--mp-radius-lg);
  background: var(--mp-white-12);
}

.scope-select {
  flex: 1;
  min-width: 0;
}

.scope-select :deep(.el-select__wrapper) {
  min-height: 28px;
  border: none;
  background: transparent;
  box-shadow: none;
}

.scope-select :deep(.el-select__wrapper.is-focused) {
  box-shadow: none;
}

.scope-select :deep(.el-select__selected-item) {
  color: var(--mp-text-inverse);
}

.scope-select :deep(.el-select__placeholder) {
  color: var(--mp-header-text-muted);
}

.scope-select :deep(.el-select__caret) {
  color: var(--mp-header-text);
}

.scope-divider {
  width: 1px;
  height: 18px;
  background: var(--mp-white-40);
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
  gap: var(--mp-space-2);
  padding: 4px 6px 4px 4px;
  border: 1px solid transparent;
  border-radius: var(--mp-radius-lg);
  background: transparent;
  color: var(--mp-header-text);
  cursor: pointer;
  transition: background 0.15s ease, border-color 0.15s ease;
}

.account-trigger:hover,
.account-trigger[aria-expanded='true'] {
  background: var(--mp-white-12);
  border-color: var(--mp-white-40);
}

.account-avatar {
  width: 24px;
  height: 24px;
  flex: none;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 50%;
  background: var(--mp-primary);
  color: var(--mp-text-inverse);
  font-size: var(--mp-font-xs);
  font-weight: 700;
}

.account-name {
  max-width: 120px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--mp-font-xs);
}

.account-caret {
  width: 0;
  height: 0;
  border-left: 4px solid transparent;
  border-right: 4px solid transparent;
  border-top: 5px solid var(--mp-header-text-muted);
  margin-left: 2px;
}

/* Account / management panel */
.admin-menu {
  margin: calc(var(--mp-space-2) * -1);
  padding: var(--mp-space-2) 0;
}

.admin-user {
  padding: var(--mp-space-2) var(--mp-space-4) var(--mp-space-3);
}

.admin-user-name {
  display: flex;
  align-items: center;
  gap: var(--mp-space-2);
  font-size: var(--mp-font-base);
  font-weight: 600;
  color: var(--mp-text);
}

.admin-user-meta {
  margin-top: 2px;
  font-size: var(--mp-font-xs);
  color: var(--mp-text-secondary);
}

.admin-status {
  display: flex;
  align-items: center;
  gap: var(--mp-space-2);
  width: calc(100% - var(--mp-space-4));
  margin: 0 var(--mp-space-2) var(--mp-space-2);
  padding: var(--mp-space-2) var(--mp-space-3);
  border: 1px solid var(--mp-border-light);
  border-radius: var(--mp-radius);
  background: var(--mp-surface-hover);
  color: var(--mp-text-secondary);
  font-size: var(--mp-font-xs);
  text-align: left;
  cursor: pointer;
}

.admin-status:hover {
  border-color: var(--mp-border);
  color: var(--mp-text);
}

.admin-status-dot {
  width: 7px;
  height: 7px;
  flex: none;
  border-radius: 50%;
  background: var(--mp-text-disabled);
}

.admin-status.is-online .admin-status-dot {
  background: var(--mp-success);
}

.admin-status.is-offline .admin-status-dot {
  background: var(--mp-warning);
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
  color: var(--mp-primary);
  font-weight: 500;
}

.admin-group-label {
  padding: var(--mp-space-2) var(--mp-space-4) var(--mp-space-1);
  font-size: 11px;
  line-height: 16px;
  font-weight: 600;
  letter-spacing: 0.04em;
  color: var(--mp-text-tertiary);
}

.admin-item {
  display: flex;
  flex-direction: column;
  gap: 1px;
  width: 100%;
  padding: var(--mp-space-2) var(--mp-space-4);
  border: none;
  background: transparent;
  text-align: left;
  color: var(--mp-text);
  font-size: var(--mp-font-sm);
  cursor: pointer;
}

.admin-item:hover {
  background: var(--mp-surface-hover);
}

.admin-item small {
  color: var(--mp-text-secondary);
  font-size: var(--mp-font-xs);
}

.admin-item-danger {
  color: var(--mp-danger);
}

.admin-divider {
  height: 1px;
  margin: var(--mp-space-2) 0;
  background: var(--mp-border-light);
}

.admin-footnote {
  margin: 0;
  padding: var(--mp-space-1) var(--mp-space-4) var(--mp-space-2);
  font-size: var(--mp-font-xs);
  line-height: var(--mp-line-xs);
  color: var(--mp-text-secondary);
}

/* Sidebar footer shortcuts */
.aside-foot {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: var(--mp-space-2);
  padding: var(--mp-space-3);
  border-top: 1px solid var(--mp-border-light);
  color: var(--mp-text-tertiary);
  font-size: var(--mp-font-xs);
}

.aside-foot-link {
  padding: 0;
  border: none;
  background: transparent;
  color: var(--mp-text-secondary);
  font-size: var(--mp-font-xs);
  cursor: pointer;
}

.aside-foot-link:hover {
  color: var(--mp-primary);
}

/* Mobile navigation */
.nav-toggle {
  display: none;
  align-items: center;
  justify-content: center;
  width: 32px;
  height: 32px;
  flex: none;
  border: 1px solid var(--mp-white-40);
  border-radius: var(--mp-radius);
  background: transparent;
  cursor: pointer;
}

.nav-toggle-bars {
  display: flex;
  flex-direction: column;
  gap: 3px;
  width: 14px;
}

.nav-toggle-bars i {
  display: block;
  height: 1.5px;
  border-radius: 1px;
  background: var(--mp-header-text);
}

.nav-scrim {
  display: none;
}

.app-body {
  height: calc(100% - var(--mp-header-height));
}

@media (max-width: 1100px) {
  .scope-picker {
    width: 380px;
  }
}

@media (max-width: 960px) {
  .app-header {
    gap: var(--mp-space-3);
    padding: 0 var(--mp-space-3);
  }
  .nav-toggle {
    display: inline-flex;
  }
  .scope-picker {
    width: 100%;
  }
  .account-name {
    display: none;
  }
  .account-caret {
    display: none;
  }
  .app-aside {
    position: fixed;
    top: var(--mp-header-height);
    bottom: 0;
    left: 0;
    z-index: 30;
    width: 232px !important;
    transform: translateX(-100%);
    transition: transform 0.18s ease;
    box-shadow: 8px 0 24px rgba(15, 23, 42, 0.18);
  }
  .app-aside.is-open {
    transform: translateX(0);
  }
  .nav-scrim {
    display: block;
    position: fixed;
    inset: var(--mp-header-height) 0 0;
    z-index: 25;
    background: rgba(15, 23, 42, 0.38);
  }
}

@media (max-width: 720px) {
  .brand-name {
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
</style>
