import { createRouter, createWebHistory } from 'vue-router'
import ProjectsView from '../pages/ProjectsView.vue'
import HttpRulesView from '../pages/HttpRulesView.vue'
import MethodRulesView from '../pages/MethodRulesView.vue'
import MqView from '../pages/MqView.vue'
import CacheView from '../pages/CacheView.vue'
import LogsView from '../pages/LogsView.vue'
import DebugView from '../pages/DebugView.vue'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/', name: 'projects', component: ProjectsView },
    { path: '/http-rules', name: 'http-rules', component: HttpRulesView },
    { path: '/method-rules', name: 'method-rules', component: MethodRulesView },
    { path: '/mq', name: 'mq', component: MqView },
    { path: '/cache', name: 'cache', component: CacheView },
    { path: '/logs', name: 'logs', component: LogsView },
    { path: '/debug', name: 'debug', component: DebugView }
  ]
})

export default router
