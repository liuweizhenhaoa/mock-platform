<script setup>
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from '../element'
import { useProjectStore } from '../store/project'
import {
  agentJarUrl,
  listAgents,
  revalidateAgents
} from '../api/projects'
import { listMethodRules } from '../api/methodRules'
import { describeApiError } from '../api/client'
import { agentCommand, backendBaseUrl } from '../utils/endpoint'
import PageHeader from '../components/ui/PageHeader.vue'
import PtBadge from '../components/ui/PtBadge.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'

const store = useProjectStore()
const route = useRoute()
const router = useRouter()

const agents = ref([])
const rules = ref([])
const loading = ref(false)
const loadError = ref('')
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
  return `java ${agentCommand({
    projectCode: project.value?.code,
    environmentCode: environmentCode.value,
    server: backendBaseUrl
  })} -jar your-application.jar`
})

const jarLink = computed(() => (store.currentId ? agentJarUrl(store.currentId) : '#'))

async function load() {
  if (!store.currentId) return
  loading.value = true
  loadError.value = ''
  try {
    const [agentResponse, ruleResponse] = await Promise.all([
      listAgents(store.currentId),
      listMethodRules(store.currentId)
    ])
    agents.value = agentResponse.data || []
    rules.value = ruleResponse.data || []
  } catch (error) {
    agents.value = []
    rules.value = []
    loadError.value = describeApiError(error, '探针状态加载失败')
  } finally {
    loading.value = false
  }
}

watch(() => [store.currentId, store.currentEnvironmentId], load, { immediate: true })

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
        ? `已请求重新校验 ${data.requested} 条规则，探针下一轮刷新（约 3 秒）后更新`
        : `已标记 ${data.requested} 条规则待校验；当前环境无探针，接入后自动上报`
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
    <PageHeader
      title="探针接入"
      :subtitle="project
        ? `${project.name} (${project.code})${environment ? ` / ${environment.name} (${environment.code})` : ''}`
        : '通过 javaagent 上报心跳并校验方法规则'"
    >
      <template #actions>
        <el-button :loading="loading" @click="load">刷新</el-button>
        <el-button type="primary" :loading="revalidating" @click="revalidate">重新校验规则</el-button>
      </template>
    </PageHeader>

    <ErrorState
      v-if="loadError"
      title="探针状态加载失败"
      :message="loadError"
      @retry="load"
      style="margin-bottom: 16px"
    />
    <LoadingSkeleton v-else-if="loading && !agents.length && !rules.length" :rows="4" style="margin-bottom: 16px" />

    <template v-else>
    <el-alert
      v-if="!hasAgent"
      type="info"
      :closable="false"
      show-icon
      title="当前环境还没有探针心跳"
      description="这不等于规则校验失败。启动下面的 javaagent 后，规则状态会自动变为已校验。"
      style="margin-bottom: 16px"
    />
    <el-alert
      v-else-if="!onlineAgent"
      type="warning"
      :closable="false"
      show-icon
      title="探针最近心跳已超时"
      description="规则不会显示为永久“待验证”，可点击“重新校验规则”在探针恢复后重试。"
      style="margin-bottom: 16px"
    />

    <el-row :gutter="16">
      <el-col :xs="24" :md="14">
        <el-card shadow="never" class="section-card">
          <template #header>
            <div class="card-head">
              <b>启动命令</b>
              <el-button size="small" type="primary" plain @click="copyCommand">一键复制完整命令</el-button>
            </div>
          </template>
          <div class="muted" style="margin-bottom: 8px">
            下载 jar，把 -javaagent 拼到你自己的启动命令最前面；命令已包含项目与环境，可整段复制。
          </div>
          <pre class="command-box">{{ command }}</pre>
          <div class="address-actions">
            <el-link :href="jarLink" target="_blank" type="primary" style="line-height: 32px">
              下载 mock-agent.jar
            </el-link>
          </div>
        </el-card>
      </el-col>
      <el-col :xs="24" :md="10">
        <el-card shadow="never" class="section-card">
          <template #header>
            <div class="card-head"><b>当前环境探针</b></div>
          </template>
          <EmptyState v-if="!environmentAgents.length" plain title="暂无探针上报" description="启动启动命令中的 javaagent 后，这里会出现心跳信息。" />
          <div v-for="agent in environmentAgents" :key="agent.id" class="agent-row">
            <div class="agent-row-head">
              <b class="mono">{{ agent.agentId }}</b>
              <PtBadge :tone="agent.online ? 'ok' : 'neutral'">
                {{ agent.online ? '在线' : '离线' }}
              </PtBadge>
              <PtBadge v-if="agent.offlineReason === 'SHUTDOWN'" tone="warn">已停机</PtBadge>
            </div>
            <div class="muted">实例：<span class="mono">{{ agent.instanceId || '-' }}</span></div>
            <div class="muted">主机：{{ agent.host || '-' }} · 来源 IP：{{ agent.remoteIp || '-' }} · PID：{{ agent.pid ?? '-' }}</div>
            <div class="muted">环境：{{ agent.environment }} · 已加载规则：{{ agent.loadedRules ?? 0 }}</div>
            <div class="muted">最近心跳：{{ formatTime(agent.lastHeartbeatAt) }}</div>
            <div v-if="!agent.online" class="muted">离线原因：{{ agent.offlineReason || '-' }}</div>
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
      <EmptyState v-if="!invalidRules.length" plain title="当前环境没有校验失败的规则" />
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
    </template>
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
  background: var(--pt-code-bg);
  color: var(--pt-code-text);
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
  border-bottom: 1px dashed var(--pt-line-soft);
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
