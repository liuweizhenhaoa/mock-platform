<script setup>
import { computed, onMounted, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useProjectStore } from './store/project'
import { useAuthStore } from './store/auth'

const store = useProjectStore()
const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

const isStandalone = computed(() => ['/login', '/change-password'].includes(route.path))
const envScopeDisabled = computed(() => ['/mq', '/cache'].includes(route.path))

function loadProjectsIfNeeded() {
  if (auth.user && !auth.user.mustChangePassword && !store.loading) {
    store.loadProjects()
  }
}

onMounted(loadProjectsIfNeeded)
watch(() => auth.user, loadProjectsIfNeeded)
watch(() => auth.user?.mustChangePassword, loadProjectsIfNeeded)

function onProjectChange(id) {
  store.selectProject(id)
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
      <div class="brand">Mock Platform <span>团队内部 Mock 平台</span></div>
      <div class="header-actions">
        <span class="label">当前项目</span>
        <el-select
          :model-value="store.currentId"
          placeholder="选择项目"
          size="small"
          style="width: 220px"
          @change="onProjectChange"
        >
          <el-option
            v-for="project in store.projects"
            :key="project.id"
            :label="`${project.name} (${project.code})`"
            :value="project.id"
          />
        </el-select>
        <span class="label">当前环境</span>
        <el-select
          :model-value="store.currentEnvironmentId"
          placeholder="选择环境"
          size="small"
          style="width: 200px"
          :disabled="!store.environments.length || envScopeDisabled"
          :title="envScopeDisabled ? 'MQ / 缓存为项目级，环境不生效' : ''"
          @change="store.selectEnvironment"
        >
          <el-option
            v-for="environment in store.environments"
            :key="environment.id"
            :label="`${environment.name} (${environment.code})${environment.isDefault ? ' · 默认' : ''}`"
            :value="environment.id"
          />
        </el-select>
        <span v-if="envScopeDisabled" class="label" style="opacity: 0.7">项目级，环境不生效</span>
        <el-link href="/swagger-ui.html" target="_blank" :underline="false" style="color: #7ec8ff">
          API 文档
        </el-link>
        <span class="user-badge">{{ auth.user?.username }}</span>
        <el-button size="small" text style="color: #7ec8ff" @click="logout">退出</el-button>
      </div>
    </el-header>

    <el-container>
      <el-aside width="200px">
        <el-menu class="side-menu" router :default-active="route.path">
          <el-menu-item index="/">项目 / 环境</el-menu-item>
          <el-menu-item index="/http-rules">HTTP Mock</el-menu-item>
          <el-menu-item index="/method-rules">方法 Mock</el-menu-item>
          <el-menu-item index="/mq">消息 Mock</el-menu-item>
          <el-menu-item index="/cache">缓存 Mock</el-menu-item>
          <el-menu-item index="/logs">调用日志</el-menu-item>
          <el-menu-item index="/debug">调试面板</el-menu-item>
        </el-menu>
      </el-aside>
      <el-main>
        <router-view />
      </el-main>
    </el-container>
  </el-container>
</template>
