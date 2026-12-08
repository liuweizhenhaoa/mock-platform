<script setup>
import { computed } from 'vue'
import { useRouter } from 'vue-router'
import PageHeader from '../components/ui/PageHeader.vue'
import StatusTag from '../components/ui/StatusTag.vue'
import { useAuthStore } from '../store/auth'
import { useProjectStore } from '../store/project'

const auth = useAuthStore()
const store = useProjectStore()
const router = useRouter()

function openSwagger() {
  window.open('/swagger-ui.html', '_blank', 'noopener')
}

const roles = computed(() => auth.user?.roles || [])
const isAdmin = computed(() => roles.value.includes('ROLE_ADMIN'))
const scopeText = computed(() => {
  const project = store.currentProject
  const environment = store.currentEnvironment
  if (!project) return '未选择项目'
  const env = environment ? `${environment.name} (${environment.code})` : '未选择环境'
  return `${project.name} (${project.code}) · ${env}`
})
</script>

<template>
  <div class="page">
    <PageHeader
      title="设置"
      subtitle="账号、默认范围与本地模式说明；项目与环境配置在「项目与成员」中维护。"
    />

    <el-card shadow="never">
      <template #header>
        <div class="settings-head">
          <b>账号</b>
          <StatusTag v-if="auth.isLocal" status="info" label="本机免登录" />
          <StatusTag v-else status="success" label="已登录" />
        </div>
      </template>
      <el-descriptions :column="2" border>
        <el-descriptions-item label="显示名称">{{ auth.displayName || '-' }}</el-descriptions-item>
        <el-descriptions-item label="登录名">{{ auth.user?.username || '-' }}</el-descriptions-item>
        <el-descriptions-item label="角色">
          <span v-if="!roles.length">本机用户</span>
          <span v-else>{{ isAdmin ? '管理员' : '成员' }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="登录模式">
          {{ auth.isLocal ? '本机免登录（仅 127.0.0.1 可用）' : '账号密码' }}
        </el-descriptions-item>
      </el-descriptions>
      <div class="settings-actions">
        <el-button @click="router.push('/change-password')">修改密码</el-button>
      </div>
      <p v-if="auth.isLocal" class="muted settings-note">
        本机模式默认免登录；为多人或对外访问开放时必须配置账号并开启认证。
      </p>
    </el-card>

    <div class="settings-grid">
      <el-card shadow="never">
        <template #header>
          <b>默认范围</b>
        </template>
        <p class="settings-row">
          <span class="muted">当前项目 / 环境</span>
          <span>{{ scopeText }}</span>
        </p>
        <p class="muted settings-note">
          顶部选择器最后一次使用的项目与环境会被记住，下次打开直接进入对应概览。
        </p>
        <div class="settings-actions">
          <el-button @click="router.push('/projects')">管理项目与成员</el-button>
        </div>
      </el-card>

      <el-card shadow="never">
        <template #header>
          <b>接入与帮助</b>
        </template>
        <div class="settings-links">
          <button type="button" class="settings-link" @click="openSwagger">
            <span>接口文档</span>
            <small>Swagger UI</small>
          </button>
          <button type="button" class="settings-link" @click="router.push('/agent')">
            <span>Agent 接入</span>
            <small>启动 javaagent 并查看心跳</small>
          </button>
        </div>
      </el-card>
    </div>
  </div>
</template>

<style scoped>
.settings-head {
  display: flex;
  align-items: center;
  gap: var(--mp-space-2);
}

.settings-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.3fr) minmax(0, 1fr);
  gap: var(--mp-space-4);
  margin-top: var(--mp-space-4);
}

.settings-actions {
  display: flex;
  gap: var(--mp-space-2);
  margin-top: var(--mp-space-4);
}

.settings-links {
  display: flex;
  flex-direction: column;
  gap: var(--mp-space-2);
}

.settings-link {
  display: flex;
  flex-direction: column;
  gap: 1px;
  width: 100%;
  padding: var(--mp-space-2) var(--mp-space-3);
  border: 1px solid var(--mp-border-light);
  border-radius: var(--mp-radius);
  background: var(--mp-surface);
  text-align: left;
  color: var(--mp-text);
  font-size: var(--mp-font-sm);
  cursor: pointer;
}

.settings-link:hover {
  border-color: var(--mp-border);
  background: var(--mp-surface-hover);
}

.settings-link small {
  color: var(--mp-text-secondary);
  font-size: var(--mp-font-xs);
}

@media (max-width: 900px) {
  .settings-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

.settings-note {
  margin: var(--mp-space-3) 0 0;
  line-height: var(--mp-line-sm);
}

.settings-row {
  display: flex;
  align-items: center;
  gap: var(--mp-space-3);
  margin: 0;
}

.settings-row .muted {
  flex: none;
  width: 120px;
}
</style>
