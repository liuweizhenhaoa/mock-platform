import { createRouter, createWebHistory } from 'vue-router'
import ProjectsView from '../pages/ProjectsView.vue'
import HttpRulesView from '../pages/HttpRulesView.vue'
import MethodRulesView from '../pages/MethodRulesView.vue'
import MqView from '../pages/MqView.vue'
import CacheView from '../pages/CacheView.vue'
import LogsView from '../pages/LogsView.vue'
import DebugView from '../pages/DebugView.vue'
import LoginView from '../pages/LoginView.vue'
import ChangePasswordView from '../pages/ChangePasswordView.vue'
import OverviewView from '../pages/OverviewView.vue'
import AgentView from '../pages/AgentView.vue'
import ActiveRulesView from '../pages/ActiveRulesView.vue'
import ActivityView from '../pages/ActivityView.vue'
import RecycleView from '../pages/RecycleView.vue'
import TemplatesView from '../pages/TemplatesView.vue'
import SettingsView from '../pages/SettingsView.vue'
import { useAuthStore } from '../store/auth'
import { useProjectStore } from '../store/project'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/login', name: 'login', component: LoginView, meta: { public: true } },
    { path: '/change-password', name: 'change-password', component: ChangePasswordView },
    // Global management pages.
    { path: '/projects', name: 'projects', component: ProjectsView, meta: { section: 'projects' } },
    { path: '/settings', name: 'settings', component: SettingsView, meta: { section: 'settings' } },
    // '/' is resolved to the current project/environment overview by the guard.
    { path: '/', name: 'root', component: OverviewView },
    // Legacy flat routes stay available for old bookmarks and existing automation.
    { path: '/http-rules', name: 'http-rules', component: HttpRulesView },
    { path: '/method-rules', name: 'method-rules', component: MethodRulesView },
    { path: '/mq', name: 'mq', component: MqView },
    { path: '/cache', name: 'cache', component: CacheView },
    { path: '/logs', name: 'logs', component: LogsView },
    { path: '/debug', name: 'debug', component: DebugView },
    { path: '/agent', name: 'agent-legacy', component: AgentView },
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
    { path: '/p/:projectCode/e/:envCode/active-rules', name: 'scoped-active-rules', component: ActiveRulesView, meta: { scoped: true, section: 'active-rules' } },
    { path: '/p/:projectCode/e/:envCode/activity', name: 'scoped-activity', component: ActivityView, meta: { scoped: true, section: 'activity' } },
    { path: '/p/:projectCode/e/:envCode/recycle', name: 'scoped-recycle', component: RecycleView, meta: { scoped: true, section: 'recycle' } },
    // Settings is a global page now; keep old shareable links working.
    { path: '/p/:projectCode/e/:envCode/settings', redirect: '/settings' }
  ]
})

async function resolveRoot() {
  const store = useProjectStore()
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
  return { path: `/p/${project.code}/e/${environment.code}/overview` }
}

router.beforeEach(async (to) => {
  const auth = useAuthStore()

  // The guard trusts /api/auth/me's `authenticated` field, not just a 200 status.
  if (!auth.checked) {
    await auth.fetchMe()
  }

  if (to.meta.public) {
    if (!auth.user) {
      return true
    }
    if (auth.user.mustChangePassword) {
      return { path: '/change-password' }
    }
    return to.path === '/login' ? { path: '/' } : true
  }

  if (!auth.user) {
    return { path: '/login', query: { redirect: to.fullPath } }
  }
  if (auth.user.mustChangePassword && to.path !== '/change-password') {
    return { path: '/change-password' }
  }
  if (!auth.user.mustChangePassword && to.path === '/change-password') {
    return { path: '/' }
  }

  if (to.name === 'root') {
    return resolveRoot()
  }

  if (to.meta.scoped) {
    const store = useProjectStore()
    const scope = await store.applyRoute(to.params.projectCode, to.params.envCode)
    if (!scope) {
      return { path: '/projects', query: { scopeError: to.fullPath } }
    }
  }
  return true
})

export default router
