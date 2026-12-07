<script setup>
import { computed, onUnmounted, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useProjectStore } from '../store/project'
import {
  createEnvironment,
  createProject,
  deleteEnvironment,
  deleteProject,
  disableAgentToken,
  enableAgentToken,
  getProjectTokens,
  getStats,
  listEnvironments,
  rotateAgentToken,
  updateProject
} from '../api/projects'

const store = useProjectStore()
const stats = ref(null)

const projectDialog = ref(false)
const editingProject = ref(null)
const projectForm = reactive({ code: '', name: '', description: '' })

const envDialog = ref(false)
const envProject = ref(null)
const environments = ref([])
const envForm = reactive({ code: '', name: '' })

const tokenDialog = ref(false)
const tokenProject = ref(null)
const tokenSecrets = ref(null)
const tokenLoading = ref(false)
const tokenRemaining = ref(0)
let tokenTimer = null

const projects = computed(() => store.projects)

function clearTokenTimer() {
  if (tokenTimer) {
    clearInterval(tokenTimer)
    tokenTimer = null
  }
}

function hideTokenSecrets() {
  clearTokenTimer()
  tokenSecrets.value = null
  tokenRemaining.value = 0
}

function scheduleTokenHide() {
  clearTokenTimer()
  tokenRemaining.value = 30
  tokenTimer = setInterval(() => {
    tokenRemaining.value -= 1
    if (tokenRemaining.value <= 0) {
      hideTokenSecrets()
    }
  }, 1000)
}

async function loadTokenSecrets(project) {
  if (!project) return
  tokenLoading.value = true
  try {
    const { data } = await getProjectTokens(project.id)
    tokenSecrets.value = data
    scheduleTokenHide()
  } catch (error) {
    hideTokenSecrets()
    ElMessage.error(error.response?.data?.message || '获取 Token 失败')
  } finally {
    tokenLoading.value = false
  }
}

watch(tokenDialog, (open) => {
  if (!open) {
    hideTokenSecrets()
  }
})

onUnmounted(hideTokenSecrets)

watch(
  () => store.currentId,
  async (id) => {
    stats.value = null
    if (!id) return
    try {
      const { data } = await getStats(id)
      stats.value = data
    } catch (error) {
      stats.value = null
    }
  },
  { immediate: true }
)

function formatTime(value) {
  return value ? new Date(value).toLocaleString() : '-'
}

function openCreate() {
  editingProject.value = null
  projectForm.code = ''
  projectForm.name = ''
  projectForm.description = ''
  projectDialog.value = true
}

function openEdit(project) {
  editingProject.value = project
  projectForm.code = project.code
  projectForm.name = project.name
  projectForm.description = project.description || ''
  projectDialog.value = true
}

async function saveProject() {
  if (!projectForm.code || !projectForm.name) {
    ElMessage.warning('请填写项目编码和名称')
    return
  }
  if (editingProject.value) {
    await updateProject(editingProject.value.id, { ...projectForm })
  } else {
    await createProject({ ...projectForm })
  }
  projectDialog.value = false
  await store.loadProjects()
  ElMessage.success('保存成功')
}

async function removeProject(project) {
  await ElMessageBox.confirm(
    `确定删除项目 ${project.name} (${project.code}) 吗？其规则、消息、缓存和日志会一并删除。`,
    '删除项目',
    { type: 'warning' }
  )
  await deleteProject(project.id)
  await store.loadProjects()
  ElMessage.success('已删除')
}

async function openEnvironments(project) {
  envProject.value = project
  envForm.code = ''
  envForm.name = ''
  envDialog.value = true
  await loadEnvironments()
}

async function loadEnvironments() {
  if (!envProject.value) return
  const { data } = await listEnvironments(envProject.value.id)
  environments.value = data
}

async function addEnvironment() {
  if (!envForm.code || !envForm.name) {
    ElMessage.warning('请填写环境编码和名称')
    return
  }
  await createEnvironment(envProject.value.id, { ...envForm })
  envForm.code = ''
  envForm.name = ''
  await loadEnvironments()
  ElMessage.success('环境已创建')
}

async function removeEnvironment(environment) {
  await ElMessageBox.confirm(`确定删除环境 ${environment.name} 吗？`, '删除环境', { type: 'warning' })
  await deleteEnvironment(environment.id)
  await loadEnvironments()
}

function openToken(project) {
  tokenProject.value = project
  tokenDialog.value = true
  hideTokenSecrets()
  loadTokenSecrets(project)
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

async function copyToken() {
  const ok = await copyText(tokenSecrets.value?.agentToken, 'Agent Token ')
  if (ok) scheduleTokenHide()
}

async function copyMockToken() {
  const ok = await copyText(tokenSecrets.value?.mockToken, 'Mock Token ')
  if (ok) scheduleTokenHide()
}

function copyMockBaseUrl() {
  copyText(mockBaseUrl.value, 'Mock Base URL ')
}

const mockBaseUrl = computed(() => {
  const code = tokenProject.value?.code
  if (!code) return ''
  return `${window.location.origin}/mock/${code}`
})

const serverBase = computed(() => window.location.origin)

async function refreshTokenProject(projectId) {
  const row = store.projects.find((item) => item.id === projectId) || null
  if (tokenProject.value?.id === projectId) {
    tokenProject.value = row
  }
  if (tokenDialog.value && row) {
    await loadTokenSecrets(row)
  }
}

async function handleTokenCommand(command, project) {
  if (!project) return
  if (command === 'view') {
    openToken(project)
    return
  }
  try {
    if (command === 'rotate') {
      await ElMessageBox.confirm(
        `轮换后 ${project.name} 的旧 Agent Token 会立即失效，所有 Agent 需更新配置。确定轮换吗？`,
        '轮换 Agent Token',
        { type: 'warning', confirmButtonText: '轮换', cancelButtonText: '取消' }
      )
    } else if (command === 'disable') {
      await ElMessageBox.confirm(
        `吊销后 ${project.name} 的 Java Agent 将无法拉取规则或上报命中。确定吊销吗？`,
        '吊销 Agent Token',
        { type: 'warning', confirmButtonText: '吊销', cancelButtonText: '取消' }
      )
    } else if (command === 'enable') {
      await ElMessageBox.confirm(
        `启用后 ${project.name} 当前 Agent Token 立即恢复可用。确定启用吗？`,
        '启用 Agent Token',
        { type: 'info', confirmButtonText: '启用', cancelButtonText: '取消' }
      )
    } else {
      return
    }
  } catch (error) {
    return
  }

  if (command === 'rotate') {
    await rotateAgentToken(project.id)
  } else if (command === 'disable') {
    await disableAgentToken(project.id)
  } else if (command === 'enable') {
    await enableAgentToken(project.id)
  }
  await store.loadProjects()
  await refreshTokenProject(project.id)
  ElMessage.success('Token 状态已更新')
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <h2 class="page-title">项目 / 环境</h2>
      <div class="toolbar">
        <el-button @click="store.loadProjects()">刷新</el-button>
        <el-button type="primary" @click="openCreate">新建项目</el-button>
      </div>
    </div>

    <el-row v-if="stats" :gutter="12" class="stat-card">
      <el-col :span="4"><el-card shadow="never"><div class="muted">HTTP 规则</div><b>{{ stats.httpRules }}</b></el-card></el-col>
      <el-col :span="4"><el-card shadow="never"><div class="muted">方法规则</div><b>{{ stats.methodRules }}</b></el-card></el-col>
      <el-col :span="4"><el-card shadow="never"><div class="muted">MQ Topic</div><b>{{ stats.mqTopics }}</b></el-card></el-col>
      <el-col :span="4"><el-card shadow="never"><div class="muted">缓存 Key</div><b>{{ stats.cacheEntries }}</b></el-card></el-col>
      <el-col :span="4"><el-card shadow="never"><div class="muted">日志总数</div><b>{{ stats.logs }}</b></el-card></el-col>
      <el-col :span="4"><el-card shadow="never"><div class="muted">命中日志</div><b>{{ stats.matchedLogs }}</b></el-card></el-col>
    </el-row>

    <el-table :data="projects" v-loading="store.loading" border>
      <el-table-column label="项目" min-width="200">
        <template #default="{ row }">
          <div>
            <b>{{ row.name }}</b>
            <el-tag v-if="row.id === store.currentId" size="small" type="success" style="margin-left: 8px">当前</el-tag>
          </div>
          <span class="muted mono">{{ row.code }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="description" label="描述" min-width="220" show-overflow-tooltip />
      <el-table-column label="Agent Token" width="200">
        <template #default="{ row }">
          <span class="mono muted">{{ row.agentTokenMasked || '未生成' }}</span>
          <el-tag v-if="!row.agentTokenEnabled" size="small" type="danger" style="margin-left: 6px">已吊销</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="创建时间" width="180">
        <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="460" fixed="right">
        <template #default="{ row }">
          <el-button size="small" type="primary" plain @click="store.selectProject(row.id)">切换</el-button>
          <el-button size="small" @click="openEnvironments(row)">环境</el-button>
          <el-dropdown trigger="click" @command="(command) => handleTokenCommand(command, row)">
            <el-button size="small">Token</el-button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item command="view">查看 / 复制 Token</el-dropdown-item>
                <el-dropdown-item command="rotate">轮换 Agent Token</el-dropdown-item>
                <el-dropdown-item v-if="row.agentTokenDisabled" command="enable">启用 Agent Token</el-dropdown-item>
                <el-dropdown-item v-else command="disable">吊销 Agent Token</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
          <el-button size="small" @click="openEdit(row)">编辑</el-button>
          <el-button size="small" type="danger" plain @click="removeProject(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="projectDialog" :title="editingProject ? '编辑项目' : '新建项目'" width="520px">
      <el-form label-width="90px">
        <el-form-item label="项目编码" required>
          <el-input v-model="projectForm.code" placeholder="DEMO" :disabled="!!editingProject" />
          <div class="muted">用于 Mock 地址 /mock/{项目编码}/**，仅字母数字下划线短横线</div>
        </el-form-item>
        <el-form-item label="项目名称" required>
          <el-input v-model="projectForm.name" placeholder="演示项目" />
        </el-form-item>
        <el-form-item label="描述">
          <el-input v-model="projectForm.description" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="projectDialog = false">取消</el-button>
        <el-button type="primary" @click="saveProject">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="envDialog" :title="`环境管理 - ${envProject?.name || ''}`" width="620px">
      <el-form :inline="true">
        <el-form-item label="编码">
          <el-input v-model="envForm.code" placeholder="dev" style="width: 130px" />
        </el-form-item>
        <el-form-item label="名称">
          <el-input v-model="envForm.name" placeholder="开发环境" style="width: 160px" />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" @click="addEnvironment">添加</el-button>
        </el-form-item>
      </el-form>
      <el-table :data="environments" border size="small">
        <el-table-column prop="code" label="编码" width="140" />
        <el-table-column prop="name" label="名称" />
        <el-table-column label="操作" width="90">
          <template #default="{ row }">
            <el-button size="small" type="danger" link @click="removeEnvironment(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-dialog>

    <el-dialog v-model="tokenDialog" :title="`Token 管理 - ${tokenProject?.name || ''}`" width="680px">
      <div class="token-block">
        <div class="token-title">
          <span>Agent Token</span>
          <el-tag v-if="tokenProject" :type="tokenProject.agentTokenEnabled ? 'success' : 'danger'" size="small">
            {{ tokenProject.agentTokenEnabled ? '有效' : '已吊销' }}
          </el-tag>
          <span v-if="tokenSecrets && tokenRemaining > 0" class="muted">
            完整 Token {{ tokenRemaining }} 秒后隐藏
          </span>
        </div>
        <p class="muted">
          Java Agent 通过参数 <span class="mono">token=...</span> 传入，请求头 <span class="mono">X-Agent-Token</span>。
        </p>
        <div class="token-row">
          <el-input
            :model-value="tokenSecrets?.agentToken || ''"
            :placeholder="tokenLoading ? '正在获取...' : '已隐藏，点击下方重新获取'"
            readonly
            class="mono"
          />
          <el-button :disabled="!tokenSecrets" @click="copyToken">复制</el-button>
          <el-button :loading="tokenLoading" @click="loadTokenSecrets(tokenProject)">重新获取</el-button>
        </div>
        <div class="token-actions">
          <el-button size="small" type="warning" plain @click="handleTokenCommand('rotate', tokenProject)">轮换</el-button>
          <el-button
            v-if="tokenProject && !tokenProject.agentTokenEnabled"
            size="small"
            type="success"
            plain
            @click="handleTokenCommand('enable', tokenProject)"
          >启用</el-button>
          <el-button
            v-else
            size="small"
            type="danger"
            plain
            @click="handleTokenCommand('disable', tokenProject)"
          >吊销</el-button>
        </div>
      </div>

      <el-divider />

      <div class="token-block">
        <div class="token-title"><span>Mock Token</span></div>
        <p class="muted">
          仅当平台监听非 127.0.0.1（或设置 <span class="mono">mock.require-token=true</span>）时生效；
          请求需带 <span class="mono">X-Mock-Token</span> 或 <span class="mono">?token=</span>。
        </p>
        <div class="token-row">
          <el-input
            :model-value="tokenSecrets?.mockToken || ''"
            :placeholder="tokenLoading ? '正在获取...' : '已隐藏，点击下方重新获取'"
            readonly
            class="mono"
          />
          <el-button :disabled="!tokenSecrets" @click="copyMockToken">复制</el-button>
        </div>
        <div class="token-row" style="margin-top: 8px">
          <el-input :model-value="mockBaseUrl" readonly class="mono" />
          <el-button @click="copyMockBaseUrl">复制地址</el-button>
        </div>
      </div>

      <div class="muted" style="margin-top: 12px">
        Agent 示例：<span class="mono">-javaagent:mock-agent.jar=server={{ serverBase }},projectCode={{ tokenProject?.code }},token=&lt;Agent Token&gt;</span>
      </div>
      <template #footer>
        <el-button @click="tokenDialog = false">关闭</el-button>
      </template>
    </el-dialog>
  </div>
</template>
