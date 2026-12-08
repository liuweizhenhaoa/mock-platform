<script setup>
import { computed, onUnmounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import PageHeader from '../components/ui/PageHeader.vue'
import StatusTag from '../components/ui/StatusTag.vue'
import { useProjectStore } from '../store/project'
import {
  disableAgentToken,
  enableAgentToken,
  getEnvironmentAgentToken,
  getEnvironmentMockToken,
  getProjectTokens,
  revokeEnvironmentAgentToken,
  revokeEnvironmentMockToken,
  rotateAgentToken,
  rotateEnvironmentAgentToken,
  rotateEnvironmentMockToken
} from '../api/projects'
import { agentCommand, backendBaseUrl, mockBaseUrl as buildMockBaseUrl } from '../utils/endpoint'

const store = useProjectStore()

const project = computed(() => store.currentProject)
const environments = computed(() => store.environments)
const projectTokenUrl = computed(() => buildMockBaseUrl(project.value?.code))
const exampleCommand = computed(() =>
  agentCommand({
    projectCode: project.value?.code,
    environmentCode: store.currentEnvironmentCode
  })
)

const projectSecrets = ref(null)
const projectLoading = ref(false)
const projectRemaining = ref(0)
let projectTimer = null

const envDrawer = ref(false)
const envTarget = ref(null)
const envMock = ref(null)
const envAgent = ref(null)
const envLoading = ref(false)
const envRemaining = ref(0)
let envTimer = null

function clearProjectTimer() {
  if (projectTimer) {
    clearInterval(projectTimer)
    projectTimer = null
  }
}

function hideProjectSecrets() {
  clearProjectTimer()
  projectSecrets.value = null
  projectRemaining.value = 0
}

function scheduleProjectHide() {
  clearProjectTimer()
  projectRemaining.value = 30
  projectTimer = setInterval(() => {
    projectRemaining.value -= 1
    if (projectRemaining.value <= 0) hideProjectSecrets()
  }, 1000)
}

async function revealProjectSecrets() {
  if (!project.value) return
  projectLoading.value = true
  try {
    const { data } = await getProjectTokens(project.value.id)
    projectSecrets.value = data
    scheduleProjectHide()
  } catch (error) {
    hideProjectSecrets()
    ElMessage.error(error.response?.data?.message || '获取 Token 失败')
  } finally {
    projectLoading.value = false
  }
}

async function copyText(text, label) {
  if (!text) return false
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(`${label}已复制`)
    return true
  } catch (error) {
    ElMessage.warning('浏览器阻止了剪贴板，请手动选中复制')
    return false
  }
}

async function copyProjectToken() {
  await copyText(projectSecrets.value?.agentToken, 'Agent Token ')
}

async function runProjectCommand(command) {
  if (!project.value) return
  const name = project.value.name
  try {
    if (command === 'rotate') {
      await ElMessageBox.confirm(
        `轮换后 ${name} 的旧 Agent Token 会立即失效，所有 Agent 需更新配置。确定轮换吗？`,
        '轮换 Agent Token',
        { type: 'warning', confirmButtonText: '轮换', cancelButtonText: '取消' }
      )
    } else if (command === 'disable') {
      await ElMessageBox.confirm(
        `吊销后 ${name} 的 Java Agent 将无法拉取规则或上报命中。确定吊销吗？`,
        '吊销 Agent Token',
        { type: 'warning', confirmButtonText: '吊销', cancelButtonText: '取消' }
      )
    } else if (command === 'enable') {
      await ElMessageBox.confirm(
        `重新启用后，Agent 可使用恢复出的新 Token 接入 ${name}。确定启用吗？`,
        '启用 Agent Token',
        { type: 'warning', confirmButtonText: '启用', cancelButtonText: '取消' }
      )
    }
  } catch (error) {
    return
  }
  try {
    if (command === 'rotate') {
      const { data } = await rotateAgentToken(project.value.id)
      projectSecrets.value = data
      scheduleProjectHide()
    } else if (command === 'disable') {
      await disableAgentToken(project.value.id)
      hideProjectSecrets()
    } else {
      await enableAgentToken(project.value.id)
    }
    await store.loadProjects()
    if (command === 'enable') {
      await revealProjectSecrets()
    }
    ElMessage.success('Agent Token 已更新')
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '操作失败')
  }
}

function clearEnvTimer() {
  if (envTimer) {
    clearInterval(envTimer)
    envTimer = null
  }
}

function hideEnvSecrets() {
  clearEnvTimer()
  envMock.value = null
  envAgent.value = null
  envRemaining.value = 0
}

function startEnvCountdown() {
  clearEnvTimer()
  envRemaining.value = 30
  envTimer = setInterval(() => {
    envRemaining.value -= 1
    if (envRemaining.value <= 0) hideEnvSecrets()
  }, 1000)
}

async function openEnvironment(environment) {
  if (!project.value) return
  envTarget.value = environment
  envDrawer.value = true
  await loadEnvSecrets()
}

async function loadEnvSecrets() {
  if (!project.value || !envTarget.value) return
  envLoading.value = true
  try {
    const [mockResponse, agentResponse] = await Promise.all([
      getEnvironmentMockToken(project.value.id, envTarget.value.id),
      getEnvironmentAgentToken(project.value.id, envTarget.value.id)
    ])
    envMock.value = mockResponse.data
    envAgent.value = agentResponse.data
    startEnvCountdown()
  } catch (error) {
    hideEnvSecrets()
    ElMessage.error(error.response?.data?.message || '获取环境 Token 失败')
  } finally {
    envLoading.value = false
  }
}

async function runEnvCommand(kind, action) {
  if (!project.value || !envTarget.value) return
  const env = envTarget.value
  const label = kind === 'agent' ? 'Agent Token' : 'Mock Token'
  try {
    await ElMessageBox.confirm(
      action === 'rotate'
        ? `轮换后环境 ${env.code} 的旧${label}立即失效，请同步更新调用方。确定轮换吗？`
        : `吊销后环境 ${env.code} 的${label}立即失效。确定吊销吗？`,
      `${action === 'rotate' ? '轮换' : '吊销'}${label}`,
      { type: 'warning' }
    )
  } catch (error) {
    return
  }
  try {
    let response
    if (kind === 'agent') {
      response = action === 'rotate'
        ? await rotateEnvironmentAgentToken(project.value.id, env.id)
        : await revokeEnvironmentAgentToken(project.value.id, env.id)
      envAgent.value = response.data
    } else {
      response = action === 'rotate'
        ? await rotateEnvironmentMockToken(project.value.id, env.id)
        : await revokeEnvironmentMockToken(project.value.id, env.id)
      envMock.value = response.data
    }
    startEnvCountdown()
    ElMessage.success(`${label}已${action === 'rotate' ? '轮换' : '吊销'}`)
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '操作失败')
  }
}

onUnmounted(() => {
  hideProjectSecrets()
  hideEnvSecrets()
})
</script>

<template>
  <div class="page">
    <PageHeader
      title="Token"
      subtitle="环境级凭证优先；完整值只在获取后 30 秒内可见，刷新即隐藏。"
    >
      <template #actions>
        <el-button :disabled="!project" :loading="projectLoading" @click="revealProjectSecrets">
          获取项目 Token
        </el-button>
      </template>
    </PageHeader>

    <el-alert
      type="info"
      :closable="false"
      style="margin-bottom: 16px"
      title="新接入请优先使用环境 Token。项目级 Token 仅用于兼容期，且只能访问默认环境。"
    />

    <el-card shadow="never">
      <template #header>
        <div class="token-head">
          <div>
            <b>项目 Agent Token</b>
            <span class="muted">{{ project ? `${project.name} · ${project.code}` : '未选择项目' }}</span>
          </div>
          <StatusTag
            v-if="project"
            :status="project.agentTokenEnabled ? 'enabled' : 'disabled'"
            :label="project.agentTokenEnabled ? '有效' : '已吊销'"
          />
        </div>
      </template>

      <p class="muted token-note">
        Java Agent 通过参数 <span class="mono">token=...</span> 传入，请求头
        <span class="mono">X-Agent-Token</span>。兼容期内可写本项目全部环境；新接入请使用下方环境 Token。
      </p>

      <div class="token-row">
        <el-input
          :model-value="projectSecrets?.agentToken || ''"
          :placeholder="projectLoading ? '正在获取...' : '已隐藏，点击右上角获取'"
          readonly
          class="mono"
        />
        <el-button
          :disabled="!projectSecrets?.agentToken"
          @click="copyProjectToken"
        >复制</el-button>
      </div>

      <div class="token-actions">
        <el-button size="small" :disabled="!project" type="warning" plain @click="runProjectCommand('rotate')">
          轮换
        </el-button>
        <el-button
          v-if="project && !project.agentTokenEnabled"
          size="small"
          type="success"
          plain
          @click="runProjectCommand('enable')"
        >启用</el-button>
        <el-button v-else size="small" type="danger" plain @click="runProjectCommand('disable')">吊销</el-button>
        <span v-if="projectRemaining > 0" class="muted">{{ projectRemaining }} 秒后隐藏</span>
      </div>

      <el-divider />

      <div class="token-head">
        <div>
          <b>Mock 接入地址</b>
        </div>
      </div>
      <div class="token-row">
        <el-input :model-value="projectTokenUrl" readonly class="mono" />
        <el-button :disabled="!projectTokenUrl" @click="copyText(projectTokenUrl, 'Mock Base URL ')">
          复制地址
        </el-button>
      </div>
      <p class="muted token-note">
        后端 <span class="mono">{{ backendBaseUrl }}</span>；非 loopback 部署时还需携带
        <span class="mono">X-Mock-Token</span>。
      </p>
      <p class="muted token-note">
        示例：<span class="mono">{{ exampleCommand }}</span>
      </p>
    </el-card>

    <el-card shadow="never" style="margin-top: 16px">
      <template #header>
        <div class="token-head">
          <div>
            <b>环境 Token</b>
            <span class="muted">每个环境有独立的 Mock / Agent 凭证</span>
          </div>
        </div>
      </template>
      <el-table :data="environments" border>
        <el-table-column label="环境" min-width="180">
          <template #default="{ row }">
            <div class="env-name">
              {{ row.name }}
              <el-tag v-if="row.isDefault" size="small" type="info" effect="plain">默认</el-tag>
            </div>
            <span class="mono muted">{{ row.code }}</span>
          </template>
        </el-table-column>
        <el-table-column label="类型" width="100">
          <template #default="{ row }">{{ row.personal ? '个人' : '共享' }}</template>
        </el-table-column>
        <el-table-column prop="owner" label="Owner" width="140" show-overflow-tooltip>
          <template #default="{ row }">{{ row.owner || '-' }}</template>
        </el-table-column>
        <el-table-column label="操作" width="160" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openEnvironment(row)">查看凭证</el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-empty
        v-if="!environments.length"
        description="还没有环境，请先在「项目与成员」中创建"
        :image-size="60"
      />
    </el-card>

    <el-drawer
      v-model="envDrawer"
      :title="`环境凭证 · ${envTarget?.name || ''}`"
      size="640px"
      @closed="hideEnvSecrets"
    >
      <div class="env-drawer-head">
        <span class="mono muted">{{ envTarget?.code }}</span>
        <span v-if="envRemaining > 0" class="muted">完整 Token {{ envRemaining }} 秒后隐藏</span>
      </div>

      <div class="token-block">
        <div class="token-title">Mock Token</div>
        <div class="token-row">
          <el-input
            :model-value="envMock?.token || ''"
            :placeholder="envLoading ? '正在获取...' : '已隐藏，点击重新获取'"
            readonly
            class="mono"
          />
          <el-button :disabled="!envMock?.token" @click="copyText(envMock.token, 'Mock Token ')">复制</el-button>
        </div>
        <div class="token-actions">
          <el-button size="small" type="warning" plain @click="runEnvCommand('mock', 'rotate')">轮换</el-button>
          <el-button size="small" type="danger" plain @click="runEnvCommand('mock', 'revoke')">吊销</el-button>
        </div>
      </div>

      <el-divider />

      <div class="token-block">
        <div class="token-title">Agent Token</div>
        <div class="token-row">
          <el-input
            :model-value="envAgent?.token || ''"
            :placeholder="envLoading ? '正在获取...' : '已隐藏，点击重新获取'"
            readonly
            class="mono"
          />
          <el-button :disabled="!envAgent?.token" @click="copyText(envAgent.token, 'Agent Token ')">复制</el-button>
        </div>
        <div class="token-actions">
          <el-button size="small" type="warning" plain @click="runEnvCommand('agent', 'rotate')">轮换</el-button>
          <el-button size="small" type="danger" plain @click="runEnvCommand('agent', 'revoke')">吊销</el-button>
        </div>
      </div>

      <template #footer>
        <el-button @click="envDrawer = false">关闭</el-button>
        <el-button :loading="envLoading" @click="loadEnvSecrets">重新获取</el-button>
      </template>
    </el-drawer>
  </div>
</template>

<style scoped>
.token-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--mp-space-3);
}

.token-head .muted {
  margin-left: var(--mp-space-2);
}

.token-note {
  margin: 0 0 var(--mp-space-3);
  line-height: var(--mp-line-sm);
}

.token-block {
  margin-bottom: var(--mp-space-3);
}

.token-title {
  font-weight: 600;
  margin-bottom: var(--mp-space-2);
}

.env-name {
  display: flex;
  align-items: center;
  gap: var(--mp-space-2);
}

.env-drawer-head {
  display: flex;
  justify-content: space-between;
  margin-bottom: var(--mp-space-4);
}

.token-row {
  display: flex;
  gap: var(--mp-space-2);
  align-items: center;
}

.token-actions {
  display: flex;
  align-items: center;
  gap: var(--mp-space-2);
  margin-top: var(--mp-space-3);
}
</style>
