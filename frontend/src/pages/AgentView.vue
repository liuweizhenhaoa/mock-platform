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
import PtIcon from '../components/ui/PtIcon.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'
import { useListSelection } from '../composables/useListSelection'
import { formatDateTime } from '../utils/time'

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

const ruleSelection = useListSelection({
  items: invalidRules,
  getId: (rule) => rule.id,
  param: 'id',
  fallback: true
})
const selectedInvalidRule = computed(() => ruleSelection.selected.value)

function handleKeydown(event) {
  ruleSelection.onKeydown(event)
}

function closeDetail() {
  ruleSelection.clear()
}

const guideRef = ref(null)

function scrollToGuide() {
  guideRef.value?.$el?.scrollIntoView({ behavior: 'smooth', block: 'start' })
}

async function copyDiagnostics() {
  const online = environmentAgents.value.filter((agent) => agent.online).length
  const lines = [
    '# Mock Platform 探针诊断',
    `项目：${project.value?.name || '-'} (${project.value?.code || '-'})`,
    `环境：${environment.value?.name || '-'} (${environmentCode.value || '-'})`,
    hasAgent.value
      ? `探针：${online} 个在线 / ${environmentAgents.value.length} 个已注册`
      : '探针：当前环境还未接入',
    `校验失败规则：${invalidRules.value.length} 条 · 待校验：${unverifiedRules.value.length} 条`,
    '',
    '启动命令：',
    command.value
  ]
  try {
    await navigator.clipboard.writeText(lines.join('\n'))
    ElMessage.success('诊断信息与启动命令已复制')
  } catch (error) {
    ElMessage.warning('复制失败，请手动选择命令文本')
  }
}

async function copySignature() {
  const rule = selectedInvalidRule.value
  if (!rule) return
  const text = rule.methodSignature || `${rule.className}#${rule.methodName}`
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success('方法签名已复制')
  } catch (error) {
    ElMessage.warning('复制失败，请手动选择文本')
  }
}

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
  return value ? formatDateTime(value) : '-'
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
        <el-card ref="guideRef" shadow="never" class="section-card agent-guide-card">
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

    <div
      class="md-layout agent-diagnostics"
      :class="{ 'has-selection': Boolean(selectedInvalidRule) }"
      @keydown="handleKeydown"
    >
      <aside class="md-list-panel">
        <div class="md-list-head">
          <div class="md-list-title">
            <span>校验失败规则</span>
            <small>{{ invalidRules.length }} 条失败<template v-if="unverifiedRules.length"> · {{ unverifiedRules.length }} 条待校验</template></small>
          </div>
        </div>
        <div class="md-list-scroll">
          <EmptyState
            v-if="!invalidRules.length"
            plain
            title="当前环境没有校验失败的规则"
            description="探针下一轮上报后，失败项会自动出现在这里。也可以主动重新扫描，或复制诊断信息排查接入。"
          >
            <template #actions>
              <el-button size="small" type="primary" :loading="revalidating" @click="revalidate">重新扫描</el-button>
              <el-button size="small" @click="copyDiagnostics">复制诊断命令</el-button>
              <el-button size="small" text @click="scrollToGuide">查看接入说明</el-button>
            </template>
          </EmptyState>
          <template v-else>
            <div
              v-for="rule in invalidRules"
              :key="rule.id"
              class="md-item agent-rule-item"
              :class="{ 'is-active': selectedInvalidRule?.id === rule.id }"
              role="button"
              tabindex="0"
              @click="ruleSelection.select(rule)"
              @keydown.enter.self="ruleSelection.select(rule)"
            >
              <div class="md-item-main">
                <div class="md-item-title">
                  <span class="mono">{{ rule.className }}</span>
                </div>
                <div class="agent-rule-method mono muted">#{{ rule.methodName }}</div>
                <div class="md-item-flags">
                  <PtBadge tone="danger">{{ rule.validationCode || 'INVALID' }}</PtBadge>
                </div>
                <div class="agent-rule-reason">{{ rule.validationMessage || '探针未返回具体原因' }}</div>
              </div>
            </div>
          </template>
        </div>
        <div v-if="invalidRules.length" class="md-list-foot">
          <div class="md-kbd-hint">
            <kbd>↑</kbd><kbd>↓</kbd> 切换规则
            <span class="muted">·</span>
            <kbd>Esc</kbd> 取消选中
          </div>
        </div>
      </aside>

      <section class="md-detail-panel agent-detail-panel">
        <template v-if="selectedInvalidRule">
          <div class="md-detail-head">
            <div>
              <div class="md-detail-title mono">{{ selectedInvalidRule.className }}#{{ selectedInvalidRule.methodName }}</div>
              <div class="muted" style="margin-top: 4px">
                {{ selectedInvalidRule.validationCode || 'INVALID' }} · 最近校验 {{ formatTime(selectedInvalidRule.validatedAt) }}
              </div>
            </div>
            <div class="md-detail-actions">
              <el-button size="small" @click="copySignature">复制签名</el-button>
              <el-button size="small" type="primary" @click="openRule(selectedInvalidRule)">打开规则编辑</el-button>
            </div>
          </div>
          <div class="md-detail-body">
            <section class="md-section">
              <h4>校验失败原因</h4>
              <p class="agent-reason-full">{{ selectedInvalidRule.validationMessage || '探针没有返回具体原因。' }}</p>
              <div class="md-tag-row">
                <PtBadge tone="danger">{{ selectedInvalidRule.validationCode || 'INVALID' }}</PtBadge>
                <PtBadge tone="neutral">{{ selectedInvalidRule.environmentCode || selectedInvalidRule.environment || environmentCode || '-' }}</PtBadge>
              </div>
            </section>
            <section class="md-section">
              <h4>方法定位</h4>
              <dl class="md-fields">
                <div class="md-field">
                  <dt>类名</dt>
                  <dd class="mono">{{ selectedInvalidRule.className || '-' }}</dd>
                </div>
                <div class="md-field">
                  <dt>方法名</dt>
                  <dd class="mono">{{ selectedInvalidRule.methodName || '-' }}</dd>
                </div>
                <div class="md-field is-wide">
                  <dt>签名</dt>
                  <dd class="mono">{{ selectedInvalidRule.methodSignature || `${selectedInvalidRule.className}#${selectedInvalidRule.methodName}` }}</dd>
                </div>
                <div class="md-field">
                  <dt>规则来源</dt>
                  <dd>{{ selectedInvalidRule.source || '-' }}</dd>
                </div>
                <div class="md-field">
                  <dt>启用状态</dt>
                  <dd>{{ selectedInvalidRule.enabled ? '启用' : '停用' }}</dd>
                </div>
                <div class="md-field">
                  <dt>有效期</dt>
                  <dd>{{ selectedInvalidRule.expiresAt ? formatTime(selectedInvalidRule.expiresAt) : '永久' }}</dd>
                </div>
              </dl>
            </section>
            <section class="md-section">
              <h4>怎么处理</h4>
              <ul class="agent-fix-list">
                <li>确认应用进程确实加载了 mock-agent，且当前环境与启动参数一致。</li>
                <li>检查类名、方法名和参数类型是否与线上一致，必要时用签名复制后到 IDE 中核对。</li>
                <li>修改规则后点击上方“重新校验规则”，探针下一轮刷新（约 3 秒）会更新结果。</li>
              </ul>
            </section>
          </div>
        </template>
        <div v-else class="md-empty agent-empty">
          <div class="md-empty-icon"><PtIcon name="shield" :size="20" /></div>
          <h3>当前没有需要处理的失败规则</h3>
          <p>探针上报的校验错误会在这里展开详情。没有失败项时，可以直接重新扫描、查看接入说明，或复制诊断信息排查环境。</p>
          <div class="md-tag-row">
            <PtBadge :tone="hasAgent ? (onlineAgent ? 'ok' : 'warn') : 'neutral'">
              {{ hasAgent ? (onlineAgent ? '探针在线' : '探针心跳超时') : '当前环境未接入探针' }}
            </PtBadge>
            <PtBadge tone="neutral">待校验 {{ unverifiedRules.length }} 条</PtBadge>
          </div>
          <div class="md-empty-actions">
            <el-button type="primary" :loading="revalidating" @click="revalidate">重新扫描规则</el-button>
            <el-button @click="scrollToGuide">查看接入说明</el-button>
            <el-button @click="copyDiagnostics">复制诊断命令</el-button>
            <el-button v-if="invalidRules.length" text @click="ruleSelection.resume()">回到默认选中</el-button>
          </div>
          <div v-if="invalidRules.length" class="md-kbd-hint">
            <kbd>↑</kbd><kbd>↓</kbd> 切换规则
            <span class="muted">·</span>
            <kbd>Esc</kbd> 取消选中
          </div>
        </div>
      </section>

      <div v-if="selectedInvalidRule" class="md-scrim" @click="closeDetail" />
    </div>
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

.agent-diagnostics {
  margin-top: 16px;
}

.agent-guide-card {
  scroll-margin-top: 16px;
}

.agent-rule-item {
  align-items: flex-start;
}

.agent-rule-method {
  margin-top: 1px;
  font-size: 11px;
  line-height: 16px;
}

.agent-rule-reason {
  margin-top: 4px;
  font-size: 11px;
  line-height: 16px;
  color: var(--pt-muted);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.agent-detail-panel {
  min-height: 460px;
}

.agent-reason-full {
  margin: 0 0 10px;
  padding: 10px 12px;
  border: 1px solid var(--pt-danger-outline);
  border-radius: var(--pt-r-md);
  background: var(--pt-p0-soft);
  font-size: 12px;
  line-height: 1.7;
  color: var(--pt-danger);
}

.agent-fix-list {
  margin: 0;
  padding-left: 18px;
  font-size: 12px;
  line-height: 1.8;
  color: var(--pt-muted);
}

@media (max-width: 1100px) {
  .md-detail-panel.is-editor {
    border: none;
    border-radius: 0;
  }
}
</style>
