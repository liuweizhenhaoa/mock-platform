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
  overview: '/',
  settings: '/',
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

const SECTION_LABELS = {
  overview: '概览',
  'http-rules': 'HTTP Mock',
  'method-rules': '方法 Mock',
  mq: '消息 Mock',
  cache: '缓存 Mock',
  logs: '调用日志',
  debug: '调试面板',
  agent: 'Agent 接入',
  'active-rules': '生效中的 Mock',
  activity: '活动流',
  recycle: '回收站',
  settings: '项目与环境'
}

function projectLabel(project) {
  if (!project.access || project.access === 'OWNER' || project.access === 'ADMIN') {
    return `${project.name} (${project.code})`
  }
  return `${project.name} (${project.code}) · ${project.access}`
}

function environmentLabel(environment) {
  let label = `${environment.name} (${environment.code})`
  if (environment.isDefault) label += ' · 默认'
  label += environment.personal ? ' · 个人' : ' · 共享'
  if (!environment.personal && environment.owner) label += ` · ${environment.owner}`
  return label
}

const currentSection = computed(() => {
  if (route.meta.section) return route.meta.section
  const hit = Object.entries(LEGACY_PATHS).find(([, path]) => path === route.path)
  return hit ? hit[0] : 'overview'
})

const scopedBase = computed(() => {
  if (!route.meta.scoped) return null
  return `/p/${route.params.projectCode}/e/${route.params.envCode}`
})

function sectionPath(section) {
  return route.meta.scoped ? `${scopedBase.value}/${section}` : LEGACY_PATHS[section]
}

const menuGroups = computed(() => [
  {
    title: '概览',
    items: [{ section: 'overview', label: '总览' }]
  },
  {
    title: 'Mock 配置',
    items: [
      { section: 'http-rules', label: 'HTTP Mock' },
      { section: 'method-rules', label: '方法 Mock', badge: invalidRuleCount.value },
      { section: 'mq', label: '消息 Mock' },
      { section: 'cache', label: '缓存 Mock' }
    ]
  },
  {
    title: '观测与接入',
    items: [
      { section: 'active-rules', label: '生效中的 Mock' },
      { section: 'activity', label: '活动流' },
      { section: 'logs', label: '调用日志' },
      { section: 'debug', label: '调试面板' },
      { section: 'agent', label: 'Agent 接入', badgeText: agentOffline.value ? '离线' : '' }
    ]
  },
  {
    title: '设置',
    items: [
      { section: 'recycle', label: '回收站' },
      { section: 'settings', label: '项目 / 环境 / Token' }
    ]
  }
])

const activeMenu = computed(() => sectionPath(currentSection.value) || route.path)

function loadProjectsIfNeeded() {
  if (auth.user && !auth.user.mustChangePassword && !store.loading) {
    store.loadProjects()
  }
}

onMounted(() => {
  loadProjectsIfNeeded()
  refreshBadges()
  badgeTimer = setInterval(refreshBadges, 20000)
  if (route.query.scopeError) {
    ElMessage.error('链接中的项目或环境不存在，已返回项目列表')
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
  if (!route.meta.scoped || !target) {
    store.selectProject(id)
    return
  }
  const environments = await store.selectProject(id)
  const keepCode = route.params.envCode
  const environment =
    environments.find((item) => item.code === keepCode) ||
    environments.find((item) => item.isDefault) ||
    environments[0]
  if (!environment) {
    ElMessage.warning('该项目下还没有环境，请先在“项目 / 环境 / Token”中创建')
    router.push('/')
    return
  }
  router.push(`/p/${target.code}/e/${environment.code}/${currentSection.value}`)
}

function onEnvironmentChange(id) {
  store.selectEnvironment(id)
  if (!route.meta.scoped) return
  const environment = store.environments.find((item) => item.id === id)
  if (!environment) return
  router.push(`/p/${route.params.projectCode}/e/${environment.code}/${currentSection.value}`)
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
      <div class="brand">
        Mock Platform
        <span>团队内部 Mock 平台</span>
      </div>
      <div class="header-actions">
        <span class="label">项目</span>
        <el-select
          :model-value="store.currentId"
          placeholder="选择项目"
          size="small"
          style="width: 200px"
          @change="onProjectChange"
        >
          <el-option
            v-for="project in store.projects"
            :key="project.id"
            :label="projectLabel(project)"
            :value="project.id"
          />
        </el-select>
        <span class="label">环境</span>
        <el-select
          :model-value="store.currentEnvironmentId"
          placeholder="选择环境"
          size="small"
          style="width: 270px"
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
        <el-link href="/swagger-ui.html" target="_blank" :underline="false" style="color: #7ec8ff">
          API 文档
        </el-link>
        <span class="user-badge">{{ auth.displayName }}</span>
        <el-tag v-if="auth.isLocal" size="small" effect="plain" class="mode-tag">本机免登录</el-tag>
        <el-button v-if="!auth.isLocal" size="small" text style="color: #7ec8ff" @click="logout">退出</el-button>
      </div>
    </el-header>

    <el-container>
      <el-aside width="216px">
        <el-menu class="side-menu" router :default-active="activeMenu">
          <template v-for="group in menuGroups" :key="group.title">
            <div class="menu-group-title">{{ group.title }}</div>
            <el-menu-item
              v-for="item in group.items"
              :key="item.section"
              :index="sectionPath(item.section)"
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
        <el-breadcrumb v-if="store.currentProject && !route.path.startsWith('/login')" separator="/" class="crumb">
          <el-breadcrumb-item :to="{ path: '/' }">项目列表</el-breadcrumb-item>
          <el-breadcrumb-item>{{ store.currentProject.name }} ({{ store.currentProject.code }})</el-breadcrumb-item>
          <el-breadcrumb-item v-if="store.currentEnvironment">
            {{ store.currentEnvironment.name }} ({{ store.currentEnvironment.code }})
          </el-breadcrumb-item>
          <el-breadcrumb-item>{{ SECTION_LABELS[currentSection] || '概览' }}</el-breadcrumb-item>
        </el-breadcrumb>
        <router-view />
      </el-main>
    </el-container>
  </el-container>
</template>
