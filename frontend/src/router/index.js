import { createRouter, createWebHistory } from 'vue-router'
// 分包（backlog #9）：Overview 是默认落点保持同步加载、首屏不多一跳；
// 其余页面按路由动态 import，各自拆成独立 chunk，导航行为与原来一致。
import OverviewView from '../pages/OverviewView.vue'
const ProjectsView = () => import('../pages/ProjectsView.vue')
const HttpRulesView = () => import('../pages/HttpRulesView.vue')
const MethodRulesView = () => import('../pages/MethodRulesView.vue')
const MqView = () => import('../pages/MqView.vue')
const CacheView = () => import('../pages/CacheView.vue')
const LogsView = () => import('../pages/LogsView.vue')
const DebugView = () => import('../pages/DebugView.vue')
const AgentView = () => import('../pages/AgentView.vue')
const FrontendOnboardView = () => import('../pages/FrontendOnboardView.vue')
const RecordingsView = () => import('../pages/RecordingsView.vue')
const ScenariosView = () => import('../pages/ScenariosView.vue')
const ActiveRulesView = () => import('../pages/ActiveRulesView.vue')
const ActivityView = () => import('../pages/ActivityView.vue')
const RecycleView = () => import('../pages/RecycleView.vue')
const TemplatesView = () => import('../pages/TemplatesView.vue')
const SettingsView = () => import('../pages/SettingsView.vue')
import { useAuthStore } from '../store/auth'
import { useProjectStore } from '../store/project'
import { useDeepLinkStore } from '../store/deepLink'
import { pickDeepLinkParams } from '../utils/deepLink'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    // Authentication is not used by this deployment: old login/bookmark URLs go home.
    { path: '/login', redirect: '/' },
    { path: '/change-password', redirect: '/' },
    // Global management pages.
    { path: '/projects', name: 'projects', component: ProjectsView, meta: { section: 'projects' } },
    { path: '/settings', name: 'settings', component: SettingsView, meta: { section: 'settings' } },
    // '/' is resolved to the current project/environment overview by the guard.
    { path: '/', name: 'root', component: OverviewView },
    // A bare /overview should behave like '/', not render a blank shell.
    { path: '/overview', name: 'overview-root', component: OverviewView, meta: { section: 'overview' } },
    // Legacy flat routes stay available for old bookmarks and existing automation.
    { path: '/http-rules', name: 'http-rules', component: HttpRulesView },
    { path: '/method-rules', name: 'method-rules', component: MethodRulesView },
    { path: '/mq', name: 'mq', component: MqView },
    { path: '/cache', name: 'cache', component: CacheView },
    { path: '/logs', name: 'logs', component: LogsView },
    { path: '/debug', name: 'debug', component: DebugView },
    { path: '/agent', name: 'agent-legacy', component: AgentView },
    { path: '/frontend-onboard', name: 'frontend-onboard-legacy', component: FrontendOnboardView },
    { path: '/recordings', name: 'recordings-legacy', component: RecordingsView },
    { path: '/scenarios', name: 'scenarios-legacy', component: ScenariosView },
    { path: '/active-rules', name: 'active-rules', component: ActiveRulesView },
    { path: '/activity', name: 'activity', component: ActivityView },
    { path: '/recycle', name: 'recycle', component: RecycleView },
    { path: '/templates', name: 'templates-legacy', component: TemplatesView },
    // Shareable scoped URLs: /p/PAY/e/prod/http-rules.
    { path: '/p/:projectCode/e/:envCode/overview', name: 'overview', component: OverviewView, meta: { scoped: true, section: 'overview' } },
    { path: '/p/:projectCode/e/:envCode/http-rules', name: 'scoped-http-rules', component: HttpRulesView, meta: { scoped: true, section: 'http-rules' } },
    { path: '/p/:projectCode/e/:envCode/templates', name: 'scoped-templates', component: TemplatesView, meta: { scoped: true, section: 'templates' } },
    { path: '/p/:projectCode/e/:envCode/method-rules', name: 'scoped-method-rules', component: MethodRulesView, meta: { scoped: true, section: 'method-rules' } },
    { path: '/p/:projectCode/e/:envCode/mq', name: 'scoped-mq', component: MqView, meta: { scoped: true, section: 'mq' } },
    { path: '/p/:projectCode/e/:envCode/cache', name: 'scoped-cache', component: CacheView, meta: { scoped: true, section: 'cache' } },
    { path: '/p/:projectCode/e/:envCode/logs', name: 'scoped-logs', component: LogsView, meta: { scoped: true, section: 'logs' } },
    { path: '/p/:projectCode/e/:envCode/debug', name: 'scoped-debug', component: DebugView, meta: { scoped: true, section: 'debug' } },
    { path: '/p/:projectCode/e/:envCode/agent', name: 'scoped-agent', component: AgentView, meta: { scoped: true, section: 'agent' } },
    { path: '/p/:projectCode/e/:envCode/frontend-onboard', name: 'scoped-frontend-onboard', component: FrontendOnboardView, meta: { scoped: true, section: 'frontend-onboard' } },
    { path: '/p/:projectCode/e/:envCode/recordings', name: 'scoped-recordings', component: RecordingsView, meta: { scoped: true, section: 'recordings' } },
    { path: '/p/:projectCode/e/:envCode/scenarios', name: 'scoped-scenarios', component: ScenariosView, meta: { scoped: true, section: 'scenarios' } },
    { path: '/p/:projectCode/e/:envCode/active-rules', name: 'scoped-active-rules', component: ActiveRulesView, meta: { scoped: true, section: 'active-rules' } },
    { path: '/p/:projectCode/e/:envCode/activity', name: 'scoped-activity', component: ActivityView, meta: { scoped: true, section: 'activity' } },
    { path: '/p/:projectCode/e/:envCode/recycle', name: 'scoped-recycle', component: RecycleView, meta: { scoped: true, section: 'recycle' } },
    // Settings is a global page now; keep old shareable links working.
    { path: '/p/:projectCode/e/:envCode/settings', redirect: '/settings' }
  ]
})

async function resolveRoot(to) {
  const store = useProjectStore()
  const deepLinkQuery = pickDeepLinkParams(to?.query)
  try {
    if (!store.projects.length) {
      await store.loadProjects()
    }
  } catch (error) {
    return { path: '/projects' }
  }
  const project = store.currentProject || store.projects[0]
  if (!project) return { path: '/projects' }
  if (store.currentId !== project.id || !store.environments.length) {
    try {
      await store.selectProject(project.id)
    } catch (error) {
      return { path: '/projects' }
    }
  }
  const environment =
    store.currentEnvironment ||
    store.environments.find((item) => item.isDefault) ||
    store.environments[0]
  if (!environment) return { path: '/projects' }
  store.selectEnvironment(environment.id)
  const target = { path: `/p/${project.code}/e/${environment.code}/overview` }
  if (Object.keys(deepLinkQuery).length) target.query = deepLinkQuery
  return target
}

router.beforeEach(async (to) => {
  const auth = useAuthStore()

  // Local mode still exposes /api/auth/me so the shell can show the fixed identity.
  if (!auth.checked) {
    await auth.fetchMe()
  }

  // Cross-platform deep links arrive on the root route: capture batch/traceId/runId into the
  // shared context before the redirect to the scoped overview so they survive refreshes.
  if (to.name === 'root' || to.name === 'overview-root') {
    useDeepLinkStore().capture(to.query)
    return resolveRoot(to)
  }

  if (to.meta.scoped) {
    const store = useProjectStore()
    const scope = await store.applyRoute(to.params.projectCode, to.params.envCode)
    if (scope.status === 'ENV_FALLBACK') {
      return {
        path: `/p/${scope.project.code}/e/${scope.environment.code}/${to.meta.section}`,
        query: {
          ...to.query,
          envFallback: scope.requested,
          envFallbackTo: scope.environment.code
        }
      }
    }
    if (scope.status !== 'OK') {
      return { path: '/projects', query: { scopeError: to.fullPath } }
    }
  }
  return true
})

export default router
