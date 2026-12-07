<script setup>
import { onMounted } from 'vue'
import { useRoute } from 'vue-router'
import { useProjectStore } from './store/project'

const store = useProjectStore()
const route = useRoute()

onMounted(() => {
  store.loadProjects()
})

function onProjectChange(id) {
  store.selectProject(id)
}
</script>

<template>
  <el-container class="app-shell">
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
        <el-link href="/swagger-ui.html" target="_blank" :underline="false" style="color: #7ec8ff">
          API 文档
        </el-link>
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
