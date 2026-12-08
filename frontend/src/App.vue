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
const agentOffline = ref(false)
let badgeTimer = null

const LEGACY_PATHS = {
  'http-rules': '/http-rules',
  'method-rules': '/method-rules',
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
  tokens: '/tokens',
  settings: '/settings'
}

const SECTION_LABELS = {
  overview: '概览',
  'http-rules': 'HTTP Mock',
  'method-rules': '方法 Mock',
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
      { key: 'mq', label: '消息 Mock' },
      { key: 'cache', label: '缓存 Mock' }
    ]
  },
  {
    title: '接入调试',
    items: [
      { key: 'debug', label: '调试台' },
      { key: 'agent', label: 'Agent 接入', badgeText: agentOffline.value ? '离线' : '' },
      { key: 'activity', label: '活动流' }
    ]
  },
  {
    title: '管理',
    items: [
      { key: 'projects', label: '项目与成员', path: GLOBAL_PATHS.projects },
      { key: 'tokens', label: 'Token', path: GLOBAL_PATHS.tokens },
      { key: 'recycle', label: '回收站' },
      { key: 'settings', label: '设置', path: GLOBAL_PATHS.settings }
    ]
  }
])

const activeMenu = computed(() => {
  if (route.path === '/projects' || route.path === '/settings' || route.path === '/tokens') {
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
    agentOffline.value = false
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
    agentOffline.value = inEnvironment.length > 0 && !inEnvironment.some((agent) => agent.online)
  } catch (error) {
    agentOffline.value = false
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

function onHelpCommand(command) {
  if (command === 'api') {
    window.open('/swagger-ui.html', '_blank', 'noopener')
    return
  }
  if (command === 'agent') {
    router.push(sectionPath('agent'))
  }
}

async function logout() {
  await auth.logout()
  router.push('/login')
}
</script>

<template>
  <router-view v-if="isStandalone" />

  <el-container v-else class="app-shell">
    <el-header class="app-header">
      <router-link to="/" class="app-brand">
        <span class="brand-mark">MP</span>
        <span class="brand-name">Mock Platform</span>
        <span class="brand-sub">团队内部</span>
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
        <el-dropdown trigger="click" @command="onHelpCommand">
          <span class="header-link help-link">帮助</span>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="agent">Agent 接入指引</el-dropdown-item>
              <el-dropdown-item command="api">接口文档（Swagger）</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
        <span class="user-badge">{{ auth.displayName || '本机用户' }}</span>
        <el-tag v-if="auth.isLocal" size="small" effect="plain" class="mode-tag">本机</el-tag>
        <el-button v-if="!auth.isLocal" link class="header-link" @click="logout">退出</el-button>
      </div>
    </el-header>

    <el-container class="app-body">
      <el-aside width="216px" class="app-aside">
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
      </el-aside>
      <el-main>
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

.help-link {
  cursor: pointer;
}

.app-body {
  height: calc(100% - var(--mp-header-height));
}

@media (max-width: 1100px) {
  .scope-picker {
    width: 380px;
  }
  .brand-sub {
    display: none;
  }
}
</style>
