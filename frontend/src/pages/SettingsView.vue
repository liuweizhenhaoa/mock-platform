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

    <el-card shadow="never" style="margin-top: 16px">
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
        <el-button @click="router.push('/tokens')">查看 Token</el-button>
      </div>
    </el-card>

    <el-card shadow="never" style="margin-top: 16px">
      <template #header>
        <b>接入与帮助</b>
      </template>
      <el-descriptions :column="1" border>
        <el-descriptions-item label="接口文档">
          <a href="/swagger-ui.html" target="_blank" rel="noopener">Swagger UI</a>
        </el-descriptions-item>
        <el-descriptions-item label="Agent 接入">
          <el-button link type="primary" @click="router.push('/agent')">打开 Agent 接入说明</el-button>
        </el-descriptions-item>
      </el-descriptions>
    </el-card>
  </div>
</template>

<style scoped>
.settings-head {
  display: flex;
  align-items: center;
  gap: var(--mp-space-2);
}

.settings-actions {
  display: flex;
  gap: var(--mp-space-2);
  margin-top: var(--mp-space-4);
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
