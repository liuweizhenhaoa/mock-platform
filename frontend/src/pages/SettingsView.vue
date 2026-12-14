<script setup>
import { computed } from 'vue'
import { useRouter } from 'vue-router'
import PageHeader from '../components/ui/PageHeader.vue'
import StatusTag from '../components/ui/StatusTag.vue'
import PtIcon from '../components/ui/PtIcon.vue'
import { useAuthStore } from '../store/auth'
import { useProjectStore } from '../store/project'
import { useTheme } from '../composables/useTheme'
import { backendBaseUrl } from '../utils/endpoint'

const auth = useAuthStore()
const store = useProjectStore()
const router = useRouter()
const { mode: themeMode, resolved: resolvedTheme, systemDark, setTheme } = useTheme()

const themeOptions = [
  { value: 'system', label: '跟随系统', icon: 'monitor', desc: '随操作系统外观自动切换' },
  { value: 'light', label: '浅色', icon: 'sun', desc: '始终使用浅色界面' },
  { value: 'dark', label: '深色', icon: 'moon', desc: '始终使用深色界面' }
]

const effectiveThemeText = computed(() => {
  const current = resolvedTheme.value === 'dark' ? '深色' : '浅色'
  if (themeMode.value === 'system') {
    return `当前：${current}（跟随系统，系统为${systemDark.value ? '深色' : '浅色'}）`
  }
  return `当前：${current}`
})

function openSwagger() {
  // Same-origin works in production; the Vite dev UI must point at the backend origin.
  window.open(`${backendBaseUrl}/swagger-ui.html`, '_blank', 'noopener')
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

const buildHash = __APP_BUILD_HASH__
const startedAtText = computed(() => {
  const date = new Date(__APP_STARTED_AT__)
  if (Number.isNaN(date.getTime())) return __APP_STARTED_AT__
  return new Intl.DateTimeFormat('zh-CN', {
    dateStyle: 'medium',
    timeStyle: 'medium',
    hour12: false
  }).format(date)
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
        <el-descriptions-item label="运行模式">
          {{ auth.isLocal ? '本机免登录' : '账号密码' }}
        </el-descriptions-item>
      </el-descriptions>
      <p v-if="auth.isLocal" class="muted settings-note">
        本机免登录模式；请仅通过受信的本地转发端口访问。
      </p>
    </el-card>

    <el-card shadow="never" class="appearance-card">
      <template #header>
        <div class="settings-head">
          <b>外观</b>
          <span class="theme-effective">{{ effectiveThemeText }}</span>
        </div>
      </template>
      <div class="theme-options" role="group" aria-label="界面主题">
        <button
          v-for="option in themeOptions"
          :key="option.value"
          type="button"
          class="theme-option"
          :class="{ 'is-active': themeMode === option.value }"
          :aria-pressed="themeMode === option.value"
          :data-theme-option="option.value"
          @click="setTheme(option.value)"
        >
          <span class="theme-icon"><PtIcon :name="option.icon" :size="16" /></span>
          <span class="theme-copy">
            <span class="theme-label">{{ option.label }}</span>
            <span class="theme-desc">{{ option.desc }}</span>
          </span>
          <span v-if="themeMode === option.value" class="theme-check" aria-hidden="true"><PtIcon name="check" :size="13" /></span>
        </button>
      </div>
      <p class="muted settings-note theme-note">
        选择会记住在本机浏览器；页面首次渲染前就应用，不会出现浅色闪屏。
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
            <span>探针接入</span>
            <small>启动 javaagent 并查看心跳</small>
          </button>
        </div>
      </el-card>
    </div>

    <p class="settings-version">
      <span>界面版本</span>
      <code>{{ buildHash }}</code>
      <span class="version-sep">·</span>
      <span>本次启动/构建于 {{ startedAtText }}</span>
    </p>
  </div>
</template>

<style scoped>
.settings-head {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
}

.settings-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.3fr) minmax(0, 1fr);
  align-items: stretch;
  gap: var(--pt-space-4);
  margin-top: var(--pt-space-4);
}

.appearance-card {
  margin-top: var(--pt-space-4);
}

.theme-effective {
  color: var(--pt-muted);
  font-size: var(--pt-font-sm);
  font-weight: var(--pt-weight-regular);
}

.theme-options {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: var(--pt-space-3);
}

.theme-option {
  position: relative;
  display: flex;
  align-items: flex-start;
  gap: var(--pt-space-3);
  width: 100%;
  padding: var(--pt-space-3);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel);
  color: var(--pt-text);
  text-align: left;
  cursor: pointer;
  transition: border-color var(--pt-dur-fast) var(--pt-ease-out),
    background-color var(--pt-dur-fast) var(--pt-ease-out);
}

.theme-option:hover {
  border-color: var(--pt-line-hover);
  background: var(--pt-row-hover);
}

.theme-option:focus-visible {
  outline: 2px solid var(--pt-focus);
  outline-offset: 2px;
}

.theme-option.is-active {
  border-color: var(--pt-accent);
  background: var(--pt-accent-soft);
  box-shadow: inset 0 0 0 1px var(--pt-accent-line);
}

.theme-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 30px;
  height: 30px;
  border-radius: var(--pt-r-sm);
  background: var(--pt-panel-2);
  color: var(--pt-muted);
}

.theme-option.is-active .theme-icon {
  background: var(--pt-accent);
  color: var(--pt-white);
}

.theme-copy {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.theme-label {
  font-size: var(--pt-font-base);
  font-weight: var(--pt-weight-medium);
  line-height: var(--pt-lh-sm);
}

.theme-desc {
  color: var(--pt-muted);
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
}

.theme-check {
  position: absolute;
  top: 8px;
  right: 8px;
  display: inline-flex;
  color: var(--pt-accent-text);
}

.theme-note {
  margin-top: var(--pt-space-3);
}

.settings-grid > .el-card {
  height: 100%;
  display: flex;
  flex-direction: column;
}

.settings-grid > .el-card :deep(.el-card__body) {
  flex: 1;
}

.settings-actions {
  display: flex;
  gap: var(--pt-space-2);
  margin-top: var(--pt-space-4);
}

.settings-links {
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-2);
}

.settings-link {
  display: flex;
  flex-direction: column;
  gap: 1px;
  width: 100%;
  padding: var(--pt-space-2) var(--pt-space-3);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel);
  text-align: left;
  color: var(--pt-text);
  font-size: var(--pt-font-sm);
  cursor: pointer;
}

.settings-link:hover {
  border-color: var(--pt-line);
  background: var(--pt-row-hover);
}

.settings-link small {
  color: var(--pt-muted);
  font-size: var(--pt-font-xs);
}

@media (max-width: 900px) {
  .settings-grid {
    grid-template-columns: minmax(0, 1fr);
  }

  .theme-options {
    grid-template-columns: minmax(0, 1fr);
  }
}

.settings-note {
  margin: var(--pt-space-3) 0 0;
  line-height: var(--pt-lh-sm);
}

.settings-row {
  display: flex;
  align-items: center;
  gap: var(--pt-space-3);
  margin: 0;
}

.settings-row .muted {
  flex: none;
  width: 120px;
}

.settings-version {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  margin: var(--pt-space-4) 0 0;
  font-size: var(--pt-font-xs);
  color: var(--pt-faint);
}

.settings-version code {
  padding: 1px 5px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 4px;
  background: var(--pt-panel-2);
  color: var(--pt-muted);
  font-family: var(--pt-mono);
  font-size: 10.5px;
}

.version-sep {
  color: var(--pt-line);
}
</style>
