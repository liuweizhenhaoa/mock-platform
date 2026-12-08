<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useProjectStore } from '../store/project'
import {
  agentJarUrl,
  getProjectTokens,
  listAgents,
  revalidateAgents
} from '../api/projects'
import { listMethodRules } from '../api/methodRules'
import { agentCommand, backendBaseUrl } from '../utils/endpoint'

const store = useProjectStore()
const route = useRoute()
const router = useRouter()

const agents = ref([])
const rules = ref([])
const tokens = ref(null)
const tokenError = ref('')
const loading = ref(false)
const revalidating = ref(false)

const project = computed(() => store.currentProject)
const environment = computed(() => store.currentEnvironment)
const environmentCode = computed(() => store.currentEnvironmentCode)

const environmentAgents = computed(() =>
  agents.value.filter((agent) => !environmentCode.value || agent.environment === environmentCode.value)
)
const onlineAgent = computed(() => environmentAgents.value.find((agent) => agent.online) || null)
const hasAgent = computed(() => environmentAgents.value.length > 0)

const environmentRules = computed(() =>
  rules.value.filter(
    (rule) => !store.currentEnvironmentId
      || !rule.environmentId
      || rule.environmentId === store.currentEnvironmentId
  )
)
const invalidRules = computed(() => environmentRules.value.filter((rule) => rule.validationStatus === 'INVALID'))
const unverifiedRules = computed(() => environmentRules.value.filter((rule) => rule.validationStatus === 'UNVERIFIED'))

function sectionPath(section) {
  return route.meta.scoped
    ? `/p/${route.params.projectCode}/e/${route.params.envCode}/${section}`
    : `/agent`
}

const command = computed(() => {
  const token = tokens.value?.agentToken || '<项目 Agent Token>'
  return `java ${agentCommand({
    projectCode: project.value?.code,
    environmentCode: environmentCode.value,
    server: backendBaseUrl
  }).replace('token=<项目 Agent Token>', `token=${token}`)} -jar your-application.jar`
})

const jarLink = computed(() => (store.currentId ? agentJarUrl(store.currentId) : '#'))

async function load() {
  if (!store.currentId) return
  loading.value = true
  try {
    const [agentResponse, ruleResponse] = await Promise.all([
      listAgents(store.currentId),
      listMethodRules(store.currentId)
    ])
    agents.value = agentResponse.data || []
    rules.value = ruleResponse.data || []
  } finally {
    loading.value = false
  }
  try {
    const { data } = await getProjectTokens(store.currentId)
    tokens.value = data
    tokenError.value = ''
  } catch (error) {
    tokens.value = null
    tokenError.value = error.response?.status === 403
      ? '仅管理员可查看完整 Agent Token'
      : '无法获取 Agent Token'
  }
}

watch(() => [store.currentId, store.currentEnvironmentId], load, { immediate: true })
onMounted(load)

async function copyCommand() {
  try {
    await navigator.clipboard.writeText(command.value)
    ElMessage.success('javaagent 启动命令已复制')
  } catch (error) {
    ElMessage.warning('复制失败，请手动选择命令文本')
  }
}

async function revalidate() {
  if (!store.currentId) return
  revalidating.value = true
  try {
    const { data } = await revalidateAgents(store.currentId, environmentCode.value)
    ElMessage.success(
      hasAgent.value
        ? `已请求重新校验 ${data.requested} 条规则，Agent 下一轮刷新（约 3 秒）后更新`
        : `已标记 ${data.requested} 条规则待校验；当前环境无 Agent，接入后自动上报`
    )
    await load()
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '重新校验失败')
  } finally {
    revalidating.value = false
  }
}

function openRule(rule) {
  router.push({ path: sectionPath('method-rules'), query: { editRuleId: rule.id } })
}

function formatTime(value) {
  return value ? new Date(value).toLocaleString() : '-'
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <h2 class="page-title">
        Agent 接入
        <small v-if="project">
          {{ project.name }} ({{ project.code }})
          <template v-if="environment">/ {{ environment.name }} ({{ environment.code }})</template>
        </small>
      </h2>
      <div class="toolbar">
        <el-button size="small" :loading="loading" @click="load">刷新</el-button>
        <el-button size="small" type="primary" :loading="revalidating" @click="revalidate">重新校验规则</el-button>
      </div>
    </div>

    <el-alert
      v-if="!hasAgent"
      type="info"
      :closable="false"
      show-icon
      title="当前环境还没有 Agent 心跳"
      description="这不等于规则校验失败。启动下面的 javaagent 后，规则状态会自动变为已校验。"
      style="margin-bottom: 16px"
    />
    <el-alert
      v-else-if="!onlineAgent"
      type="warning"
      :closable="false"
      show-icon
      title="Agent 最近心跳已超时"
      description="规则不会显示为永久“待验证”，可点击“重新校验规则”在 Agent 恢复后重试。"
      style="margin-bottom: 16px"
    />

    <el-row :gutter="16">
      <el-col :span="14">
        <el-card shadow="never" class="section-card">
          <template #header>
            <div class="card-head">
              <b>启动命令</b>
              <el-button size="small" type="primary" plain @click="copyCommand">一键复制完整命令</el-button>
            </div>
          </template>
          <div class="muted" style="margin-bottom: 8px">
            下载 jar，把 -javaagent 拼到你自己的启动命令最前面；命令已包含项目、环境与 Token，可整段复制。
          </div>
          <pre class="command-box">{{ command }}</pre>
          <div class="muted" v-if="tokenError">{{ tokenError }}</div>
          <div class="address-actions">
            <el-button size="small" @click="router.push({ path: sectionPath('settings') })">管理 Agent Token</el-button>
            <el-link :href="jarLink" target="_blank" type="primary" style="margin-left: 8px; line-height: 32px">
              下载 mock-agent.jar
            </el-link>
          </div>
        </el-card>
      </el-col>
      <el-col :span="10">
        <el-card shadow="never" class="section-card">
          <template #header>
            <div class="card-head"><b>当前环境 Agent</b></div>
          </template>
          <el-empty v-if="!environmentAgents.length" description="暂无 Agent 上报（未接入）" :image-size="60" />
          <div v-for="agent in environmentAgents" :key="agent.id" class="agent-row">
            <div class="agent-row-head">
              <b class="mono">{{ agent.agentId }}</b>
              <el-tag :type="agent.online ? 'success' : 'info'" size="small">
                {{ agent.online ? '在线' : '离线' }}
              </el-tag>
            </div>
            <div class="muted">主机：{{ agent.host || '-' }} · PID：{{ agent.pid ?? '-' }}</div>
            <div class="muted">环境：{{ agent.environment }} · 已加载规则：{{ agent.loadedRules ?? 0 }}</div>
            <div class="muted">最近心跳：{{ formatTime(agent.lastHeartbeatAt) }}</div>
            <div v-if="agent.version" class="muted">版本：{{ agent.version }}</div>
          </div>
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never" class="section-card">
      <template #header>
        <div class="card-head">
          <b>校验失败规则</b>
          <span class="muted">
            {{ invalidRules.length }} 条失败<template v-if="unverifiedRules.length"> · {{ unverifiedRules.length }} 条待校验</template>
          </span>
        </div>
      </template>
      <el-empty v-if="!invalidRules.length" description="当前环境没有校验失败的规则" :image-size="60" />
      <el-table v-else :data="invalidRules" size="small">
        <el-table-column label="类 / 方法" min-width="260">
          <template #default="{ row }">
            <div class="mono">{{ row.className }}</div>
            <div class="muted">{{ row.methodName }}</div>
          </template>
        </el-table-column>
        <el-table-column prop="validationCode" label="错误码" width="150" />
        <el-table-column prop="validationMessage" label="原因" min-width="220" show-overflow-tooltip />
        <el-table-column label="操作" width="110">
          <template #default="{ row }">
            <el-button size="small" text type="primary" @click="openRule(row)">定位规则</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>
  </div>
</template>

<style scoped>
.section-card {
  margin-bottom: 16px;
}

.card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.command-box {
  margin: 0;
  padding: 12px;
  background: var(--mp-code-bg);
  color: var(--mp-code-text);
  border-radius: 6px;
  font-family: 'SFMono-Regular', Consolas, monospace;
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-all;
}

.address-actions {
  margin-top: 12px;
  display: flex;
  align-items: center;
  flex-wrap: wrap;
}

.agent-row {
  padding: 10px 0;
  border-bottom: 1px dashed var(--mp-border-light);
}

.agent-row:last-child {
  border-bottom: none;
}

.agent-row-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 4px;
}
</style>
