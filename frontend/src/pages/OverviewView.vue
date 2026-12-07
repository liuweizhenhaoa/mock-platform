<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useProjectStore } from '../store/project'
import { getStats } from '../api/projects'
import { listHttpRules, createHttpRule } from '../api/httpRules'
import { getActiveRules } from '../api/collaboration'
import { exampleMockUrl } from '../utils/endpoint'

const store = useProjectStore()
const route = useRoute()
const router = useRouter()

const stats = ref({})
const httpRules = ref([])
const activeSummary = ref({ activeCount: 0, notMineCount: 0 })
const loading = ref(false)
const creating = ref('')

const project = computed(() => store.currentProject)
const environment = computed(() => store.currentEnvironment)
const isDemo = computed(() => project.value?.code === 'DEMO')
const environmentId = computed(() => store.currentEnvironmentId)

const environmentRules = computed(() =>
  httpRules.value.filter(
    (rule) => !environmentId.value || !rule.environmentId || rule.environmentId === environmentId.value
  )
)
const firstRule = computed(() => environmentRules.value.find((rule) => rule.enabled) || environmentRules.value[0] || null)
const exampleUrl = computed(() =>
  project.value && firstRule.value ? exampleMockUrl(project.value.code, firstRule.value.path) : ''
)

const statsCards = computed(() => [
  { label: 'HTTP Mock 规则', value: stats.value.httpRules ?? 0 },
  { label: '方法 Mock 规则', value: stats.value.methodRules ?? 0 },
  { label: '当前环境调用日志', value: stats.value.logs ?? 0 },
  { label: '命中日志', value: stats.value.matchedLogs ?? 0 }
])

const steps = computed(() => [
  {
    title: '创建项目与环境',
    description: '当前已在项目内，可继续在“项目 / 环境 / Token”中调整环境。',
    done: Boolean(project.value),
    action: '管理项目',
    to: { path: sectionPath('settings') }
  },
  {
    title: '创建第一条规则',
    description: environmentRules.value.length
      ? `当前环境已有 ${environmentRules.value.length} 条 HTTP 规则。`
      : '用下面的一键模板创建可立即访问的 HTTP Mock 规则。',
    done: environmentRules.value.length > 0,
    action: environmentRules.value.length ? '查看规则' : '去创建',
    to: { path: sectionPath('http-rules') }
  },
  {
    title: '复制地址并一键测试',
    description: exampleUrl.value
      ? '复制下面的完整地址，或直接打开调试面板发送请求。'
      : '创建规则后，这里会出现可直接调用的完整地址。',
    done: (stats.value.logs ?? 0) > 0,
    action: exampleUrl.value ? '一键测试' : '先创建规则',
    to: exampleUrl.value ? deepLinkFor(firstRule.value) : { path: sectionPath('http-rules') }
  },
  {
    title: '查看调用日志',
    description: '每次命中/未命中都会留下 trace，可从日志直接回到规则。',
    done: (stats.value.logs ?? 0) > 0,
    action: '打开日志',
    to: { path: sectionPath('logs') }
  }
])

function sectionPath(section) {
  return route.meta.scoped
    ? `/p/${route.params.projectCode}/e/${route.params.envCode}/${section}`
    : { overview: '/', settings: '/', 'active-rules': '/active-rules', 'http-rules': '/http-rules', logs: '/logs' }[section] || '/'
}

function deepLinkFor(rule) {
  return {
    path: sectionPath('debug'),
    query: {
      method: rule.method,
      path: rule.path,
      autoSend: '1'
    }
  }
}

async function load() {
  if (!store.currentId) return
  loading.value = true
  try {
    const [statsResponse, rulesResponse, activeResponse] = await Promise.all([
      getStats(store.currentId, { environment: store.currentEnvironmentCode || undefined }),
      listHttpRules(store.currentId),
      getActiveRules(store.currentId, store.currentEnvironmentCode || undefined)
    ])
    stats.value = statsResponse.data || {}
    httpRules.value = rulesResponse.data || []
    activeSummary.value = activeResponse.data || { activeCount: 0, notMineCount: 0 }
  } finally {
    loading.value = false
  }
}

watch(() => [store.currentId, store.currentEnvironmentId], load, { immediate: true })
onMounted(load)

async function copyAddress() {
  if (!exampleUrl.value) return
  try {
    await navigator.clipboard.writeText(exampleUrl.value)
    ElMessage.success('完整地址已复制')
  } catch (error) {
    ElMessage.warning(`复制失败，请手动选择：${exampleUrl.value}`)
  }
}

const TEMPLATES = [
  {
    key: 'hello',
    title: 'Hello 接口',
    description: 'GET /api/hello，返回环境相关的问候 JSON。',
    payload: () => ({
      name: 'Hello 示例',
      path: '/api/hello',
      method: 'GET',
      bodyMatchType: 'NONE',
      statusCode: 200,
      contentType: 'application/json',
      responseBody: JSON.stringify({
        message: 'hello from Mock Platform',
        project: project.value?.code,
        environment: store.currentEnvironmentCode || 'default'
      }, null, 2),
      delayMs: 0,
      priority: 0,
      enabled: true,
      environmentId: store.currentEnvironmentId
    })
  },
  {
    key: 'user',
    title: '用户查询',
    description: 'GET /api/users/1，模拟返回一个用户对象。',
    payload: () => ({
      name: '用户查询示例',
      path: '/api/users/1',
      method: 'GET',
      bodyMatchType: 'NONE',
      statusCode: 200,
      contentType: 'application/json',
      responseBody: JSON.stringify({ id: 1, name: 'Ada', role: 'admin' }, null, 2),
      delayMs: 0,
      priority: 0,
      enabled: true,
      environmentId: store.currentEnvironmentId
    })
  },
  {
    key: 'order',
    title: '下单成功',
    description: 'POST /api/orders，返回订单号，适合验证写接口。',
    payload: () => ({
      name: '下单示例',
      path: '/api/orders',
      method: 'POST',
      bodyMatchType: 'NONE',
      statusCode: 200,
      contentType: 'application/json',
      responseBody: JSON.stringify({ orderId: 'ORD-1001', status: 'CREATED' }, null, 2),
      delayMs: 0,
      priority: 0,
      enabled: true,
      environmentId: store.currentEnvironmentId
    })
  }
]

async function applyTemplate(template) {
  if (!store.currentId || !store.currentEnvironmentId) {
    ElMessage.warning('请先选择项目和目标环境')
    return
  }
  creating.value = template.key
  try {
    const { data } = await createHttpRule(store.currentId, template.payload())
    ElMessage.success(`已创建「${data.name}」，可直接复制地址或一键测试`)
    await load()
    router.push(deepLinkFor(data))
  } catch (error) {
    ElMessage.error(error.response?.data?.message || error.message || '创建模板失败')
  } finally {
    creating.value = ''
  }
}

function openStep(step) {
  router.push(step.to)
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <h2 class="page-title">
        概览
        <small v-if="project">
          {{ project.name }} ({{ project.code }})
          <template v-if="environment">/ {{ environment.name }} ({{ environment.code }})</template>
        </small>
      </h2>
      <div class="toolbar">
        <el-tag v-if="isDemo" type="warning" effect="plain">示例项目</el-tag>
        <el-button size="small" :loading="loading" @click="load">刷新</el-button>
      </div>
    </div>

    <el-alert
      v-if="activeSummary.activeCount"
      :type="activeSummary.notMineCount ? 'warning' : 'info'"
      :closable="false"
      style="margin-bottom: 12px"
    >
      <template #title>
        当前环境有 {{ activeSummary.activeCount }} 条生效 Mock<template
          v-if="activeSummary.notMineCount"
        >，其中 {{ activeSummary.notMineCount }} 条不是你创建的</template>
        <el-link type="primary" :underline="false" style="margin-left: 8px" @click="router.push({ path: sectionPath('active-rules') })">
          查看生效规则
        </el-link>
      </template>
    </el-alert>

    <el-row :gutter="16">
      <el-col v-for="card in statsCards" :key="card.label" :span="6">
        <el-card shadow="never" class="stat-card">
          <div class="muted">{{ card.label }}</div>
          <div class="stat-value">{{ card.value }}</div>
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never" class="section-card">
      <template #header>
        <div class="card-head">
          <b>新手 4 步</b>
          <span class="muted">每步都有可直接点的下一步，不需要先看文档</span>
        </div>
      </template>
      <div class="step-list">
        <div v-for="(step, index) in steps" :key="step.title" class="step-item">
          <div class="step-index" :class="{ done: step.done }">{{ step.done ? '✓' : index + 1 }}</div>
          <div class="step-body">
            <div class="step-title">{{ step.title }}</div>
            <div class="muted">{{ step.description }}</div>
          </div>
          <el-button size="small" :type="step.done ? 'default' : 'primary'" plain @click="openStep(step)">
            {{ step.action }}
          </el-button>
        </div>
      </div>
    </el-card>

    <el-row :gutter="16">
      <el-col :span="14">
        <el-card shadow="never" class="section-card">
          <template #header>
            <div class="card-head">
              <b>可调用地址</b>
              <span class="muted">当前环境第一条 HTTP 规则</span>
            </div>
          </template>
          <el-empty v-if="!firstRule" description="当前环境还没有 HTTP 规则，下面的一键模板可以立即创建">
            <el-button type="primary" @click="router.push({ path: sectionPath('http-rules') })">去创建规则</el-button>
          </el-empty>
          <template v-else>
            <div class="address-line">
              <el-tag size="small">{{ firstRule.method }}</el-tag>
              <code class="mono url-text">{{ exampleUrl }}</code>
            </div>
            <div class="muted" style="margin-top: 8px">
              规则「{{ firstRule.name }}」；调试面板会自动带上环境请求头 X-Mock-Env: {{ store.currentEnvironmentCode }}。
            </div>
            <div class="address-actions">
              <el-button size="small" @click="copyAddress">复制完整地址</el-button>
              <el-button size="small" type="primary" @click="router.push(deepLinkFor(firstRule))">一键测试</el-button>
              <el-button size="small" plain @click="router.push({ path: sectionPath('logs') })">查看日志</el-button>
            </div>
          </template>
        </el-card>
      </el-col>
      <el-col :span="10">
        <el-card shadow="never" class="section-card">
          <template #header>
            <div class="card-head">
              <b>一键模板</b>
              <span class="muted">创建后立刻出现在 HTTP Mock</span>
            </div>
          </template>
          <div class="template-list">
            <div v-for="template in TEMPLATES" :key="template.key" class="template-item">
              <div>
                <b>{{ template.title }}</b>
                <div class="muted">{{ template.description }}</div>
              </div>
              <el-button size="small" :loading="creating === template.key" @click="applyTemplate(template)">
                使用
              </el-button>
            </div>
          </div>
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never" class="section-card">
      <template #header>
        <div class="card-head">
          <b>Agent 与方法 Mock</b>
          <span class="muted">方法 Mock 需要业务 JVM 挂载 Java Agent</span>
        </div>
      </template>
      <div class="muted">
        当前环境的方法规则与 Agent 心跳可在专门页面查看。没有 Agent 时不会显示为“校验失败”，只有真正上报失败才提示。
      </div>
      <div class="address-actions">
        <el-button size="small" @click="router.push({ path: sectionPath('agent') })">打开 Agent 接入</el-button>
        <el-button size="small" plain @click="router.push({ path: sectionPath('method-rules') })">查看方法 Mock</el-button>
      </div>
    </el-card>
  </div>
</template>

<style scoped>
.stat-value {
  margin-top: 6px;
  font-size: 26px;
  font-weight: 600;
}

.section-card {
  margin-top: 16px;
}

.card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.step-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.step-item {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 10px 12px;
  border: 1px solid #ebeef5;
  border-radius: 6px;
}

.step-index {
  width: 28px;
  height: 28px;
  line-height: 28px;
  border-radius: 50%;
  text-align: center;
  background: #ecf5ff;
  color: #409eff;
  font-weight: 600;
  flex: none;
}

.step-index.done {
  background: #f0f9eb;
  color: #67c23a;
}

.step-body {
  flex: 1;
  min-width: 0;
}

.step-title {
  font-weight: 600;
  margin-bottom: 2px;
}

.address-line {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.url-text {
  padding: 4px 8px;
  background: #f5f7fa;
  border-radius: 4px;
  word-break: break-all;
}

.address-actions {
  margin-top: 12px;
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.template-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.template-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding-bottom: 10px;
  border-bottom: 1px dashed #ebeef5;
}

.template-item:last-child {
  border-bottom: none;
  padding-bottom: 0;
}
</style>
