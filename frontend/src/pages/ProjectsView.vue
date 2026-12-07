<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useProjectStore } from '../store/project'
import {
  createEnvironment,
  createProject,
  deleteEnvironment,
  deleteProject,
  getStats,
  listEnvironments,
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

const projects = computed(() => store.projects)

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
}

async function copyToken() {
  const token = tokenProject.value?.agentToken
  if (!token) return
  try {
    await navigator.clipboard.writeText(token)
    ElMessage.success('Agent Token 已复制')
  } catch (error) {
    ElMessage.warning('浏览器阻止了剪贴板，请手动选中复制')
  }
}

function formatToken(token) {
  if (!token) return '未生成'
  return token.length > 20 ? `${token.slice(0, 8)}...${token.slice(-8)}` : token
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
          <span class="mono muted">{{ formatToken(row.agentToken) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="创建时间" width="180">
        <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="420" fixed="right">
        <template #default="{ row }">
          <el-button size="small" type="primary" plain @click="store.selectProject(row.id)">切换</el-button>
          <el-button size="small" @click="openEnvironments(row)">环境</el-button>
          <el-button size="small" @click="openToken(row)">Token</el-button>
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

    <el-dialog v-model="tokenDialog" :title="`Agent Token - ${tokenProject?.name || ''}`" width="640px">
      <p class="muted">
        启动 Java Agent 时通过参数 <span class="mono">token=...</span> 传入；Agent 拉取规则和上报命中都会带上
        <span class="mono">X-Agent-Token</span> 请求头。 Token 等同于该项目的代理身份，请勿写入公开仓库。
      </p>
      <el-input :model-value="tokenProject?.agentToken || ''" readonly class="mono" />
      <div class="muted" style="margin-top: 8px">
        示例：<span class="mono">-javaagent:mock-agent.jar=server=http://localhost:8081,projectCode={{ tokenProject?.code }},token=&lt;上方 Token&gt;</span>
      </div>
      <template #footer>
        <el-button @click="tokenDialog = false">关闭</el-button>
        <el-button type="primary" @click="copyToken">复制 Token</el-button>
      </template>
    </el-dialog>
  </div>
</template>
