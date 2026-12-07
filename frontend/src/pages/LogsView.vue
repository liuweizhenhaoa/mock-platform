<script setup>
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useProjectStore } from '../store/project'
import { getLog, listLogs } from '../api/logs'
import { disableRule as apiDisableRule, enableRule, requestDisable } from '../api/collaboration'
import { backendBaseUrl } from '../utils/endpoint'
import { actorLabel } from '../utils/actor'

const store = useProjectStore()
const route = useRoute()
const router = useRouter()
const project = computed(() => store.currentProject)

const logs = ref([])
const total = ref(0)
const page = ref(1)
const size = ref(20)
const type = ref('')
const matched = ref('')
const traceFilter = ref(route.query.traceId || '')
const loading = ref(false)
const detail = ref(null)
const drawerVisible = ref(false)
const actionLoading = ref(false)

// The top switcher is the single environment scope for logs as well.
watch(
  () => [store.currentId, store.currentEnvironmentId],
  async ([id]) => {
    logs.value = []
    total.value = 0
    page.value = 1
    if (!id) return
    await load()
  },
  { immediate: true }
)

watch(
  () => route.query.traceId,
  (value) => {
    traceFilter.value = value || ''
    onFilterChange()
  }
)

async function load() {
  if (!store.currentId) return
  loading.value = true
  try {
    const { data } = await listLogs(store.currentId, {
      type: type.value || undefined,
      matched: matched.value === '' ? undefined : matched.value === 'true',
      environment: store.currentEnvironmentCode || undefined,
      traceId: traceFilter.value || undefined,
      page: page.value - 1,
      size: size.value
    })
    logs.value = data.content
    total.value = data.totalElements
  } finally {
    loading.value = false
  }
}

function onFilterChange() {
  page.value = 1
  load()
}

async function openDetail(row) {
  detail.value = row
  drawerVisible.value = true
  try {
    const { data } = await getLog(store.currentId, row.id)
    if (detail.value?.id === row.id) {
      detail.value = data
    }
  } catch (error) {
    ElMessage.warning('日志详情加载失败，已显示列表中的摘要')
  }
}

function filterByTrace(traceId) {
  traceFilter.value = traceId
  onFilterChange()
}

function formatTime(value) {
  return value ? new Date(value).toLocaleString() : '-'
}

function typeTag(typeValue) {
  return { HTTP: 'success', METHOD: 'warning', MQ: 'primary', CACHE: 'info' }[typeValue] || 'info'
}

function pretty(value) {
  if (!value) return '-'
  try {
    return JSON.stringify(JSON.parse(value), null, 2)
  } catch (e) {
    return value
  }
}

const diagnostics = computed(() => {
  if (!detail.value?.diagnostics) return null
  try {
    return JSON.parse(detail.value.diagnostics)
  } catch (error) {
    return null
  }
})

function sectionPath(section) {
  return route.meta.scoped
    ? `/p/${route.params.projectCode}/e/${route.params.envCode}/${section}`
    : `/${section}`
}

const httpMockUrl = computed(() => {
  if (!detail.value || detail.value.type !== 'HTTP' || !project.value) return ''
  const path = detail.value.requestPath || detail.value.target || '/'
  const query = detail.value.requestQuery ? `?${detail.value.requestQuery}` : ''
  return `${backendBaseUrl}/mock/${project.value.code}${path}${query}`
})

function curlCommand() {
  if (!httpMockUrl.value) return ''
  const method = detail.value.httpMethod || 'GET'
  const lines = [`curl -X ${method} '${httpMockUrl.value}'`]
  const headers = (detail.value.requestHeaders || '').split('\n').filter(Boolean)
  for (const header of headers) {
    lines.push(`  -H '${header.replace(/'/g, "'\\''")}'`)
  }
  if (detail.value.requestBody && method !== 'GET' && method !== 'HEAD') {
    lines.push(`  --data-raw '${detail.value.requestBody.replace(/'/g, "'\\''")}'`)
  }
  return lines.join(' \\\n')
}

async function copyCurl() {
  const command = curlCommand()
  if (!command) return
  try {
    await navigator.clipboard.writeText(command)
    ElMessage.success('curl 已复制（敏感请求头已脱敏为 ***）')
  } catch (error) {
    ElMessage.warning('复制失败，请手动选择命令')
  }
}

function replay() {
  if (!detail.value) return
  const log = detail.value
  router.push({
    path: sectionPath('debug'),
    query: {
      method: log.httpMethod || '',
      path: log.requestPath || '',
      query: log.requestQuery || '',
      headers: log.requestHeaders || '',
      body: log.requestBody || '',
      autoSend: '1',
      traceId: log.traceId || ''
    }
  })
}

function editRule() {
  if (!detail.value) return
  const section = detail.value.type === 'METHOD' ? 'method-rules' : 'http-rules'
  router.push({
    path: sectionPath(section),
    query: { editRuleId: detail.value.ruleId }
  })
}

function editCandidate(candidate) {
  if (!detail.value || !candidate?.ruleId) return
  const section = detail.value.type === 'METHOD' ? 'method-rules' : 'http-rules'
  router.push({
    path: sectionPath(section),
    query: { editRuleId: candidate.ruleId }
  })
}

function saveAsRule() {
  if (!detail.value) return
  const section = detail.value.type === 'METHOD' ? 'method-rules' : 'http-rules'
  if (!['HTTP', 'METHOD'].includes(detail.value.type)) {
    ElMessage.warning('只有 HTTP / 方法调用可以存为 Mock 规则')
    return
  }
  router.push({
    path: sectionPath(section),
    query: { fromLogId: detail.value.id }
  })
}

function debugSame() {
  router.push({
    path: sectionPath('debug'),
    query: {
      method: detail.value?.httpMethod || '',
      path: detail.value?.requestPath || '',
      query: detail.value?.requestQuery || '',
      autoSend: '1'
    }
  })
}

async function disableRule() {
  if (!detail.value?.ruleId) return
  const log = detail.value
  await ElMessageBox.confirm(
    log.type === 'HTTP'
      ? `停用「${log.ruleName || '#' + log.ruleId}」？HTTP 规则停用后该请求返回 404 NO_RULE，不会回落真实接口。`
      : log.type === 'METHOD'
        ? `停用「${log.ruleName || '#' + log.ruleId}」？方法规则停用后将调用真实方法。`
        : `停用「${log.ruleName || '#' + log.ruleId}」？停用后消息消费不再应用该规则。`,
    '停用规则',
    { type: 'warning' }
  )
  actionLoading.value = true
  try {
    await apiDisableRule(store.currentId, log.type, log.ruleId, '从调用日志停用')
    ElMessage.success(`已停用规则「${log.ruleName || '#' + log.ruleId}」`)
    if (detail.value?.id === log.id) {
      detail.value = { ...detail.value, ruleOwner: detail.value.ruleOwner }
    }
    await load()
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '停用规则失败')
  } finally {
    actionLoading.value = false
  }
}

async function enableOneHour() {
  if (!detail.value?.ruleId) return
  const log = detail.value
  actionLoading.value = true
  try {
    await enableRule(store.currentId, log.type, log.ruleId, { minutes: 60 })
    ElMessage.success(`已开启 1 小时：「${log.ruleName || '#' + log.ruleId}」`)
    await load()
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '开启规则失败')
  } finally {
    actionLoading.value = false
  }
}

async function applyDisable() {
  if (!detail.value?.ruleId) return
  const log = detail.value
  const { value } = await ElMessageBox.prompt(
    `向规则 owner「${actorLabel(log.ruleOwner)}」申请停用「${log.ruleName || '#' + log.ruleId}」，请填写原因：`,
    '申请停用',
    { inputPattern: /\S+/, inputErrorMessage: '请填写申请原因', confirmButtonText: '提交申请' }
  )
  await requestDisable(store.currentId, log.type, log.ruleId, value)
  ElMessage.success('停用申请已记录到活动流')
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <h2 class="page-title">
        调用日志
        <small>
          HTTP / 方法 / 消息 / 缓存命中记录
          <template v-if="project">· {{ project.code }}</template>
          <template v-if="store.currentEnvironment">/ {{ store.currentEnvironment.code }}</template>
        </small>
      </h2>
      <div class="toolbar">
        <el-select v-model="type" placeholder="全部类型" clearable style="width: 140px" @change="onFilterChange">
          <el-option label="HTTP" value="HTTP" />
          <el-option label="METHOD" value="METHOD" />
          <el-option label="MQ" value="MQ" />
          <el-option label="CACHE" value="CACHE" />
        </el-select>
        <el-select v-model="matched" placeholder="命中情况" clearable style="width: 130px" @change="onFilterChange">
          <el-option label="仅命中" value="true" />
          <el-option label="仅未命中" value="false" />
        </el-select>
        <el-input
          v-model="traceFilter"
          placeholder="按 trace 定位"
          clearable
          style="width: 210px"
          @keyup.enter="onFilterChange"
          @clear="onFilterChange"
        />
        <el-tag v-if="store.currentEnvironment" type="info">
          {{ store.currentEnvironment.name }} ({{ store.currentEnvironment.code }})
        </el-tag>
        <el-button @click="load">刷新</el-button>
      </div>
    </div>

    <el-alert
      v-if="!project"
      type="info"
      :closable="false"
      title="请先在「项目 / 环境」中选择或创建项目"
      style="margin-bottom: 16px"
    />

    <template v-if="project">
      <el-table :data="logs" v-loading="loading" border>
        <el-table-column prop="id" label="ID" width="70" fixed="left" />
        <el-table-column label="类型" width="92">
          <template #default="{ row }">
            <el-tag size="small" :type="typeTag(row.type)">{{ row.type }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="trace" width="170">
          <template #default="{ row }">
            <el-button v-if="row.traceId" link type="primary" class="mono" @click="filterByTrace(row.traceId)">
              {{ row.traceId }}
            </el-button>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="目标" min-width="210" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="mono">{{ row.target }}</span>
          </template>
        </el-table-column>
        <el-table-column label="规则" min-width="150" show-overflow-tooltip>
          <template #default="{ row }">
            <template v-if="row.ruleId || row.ruleName">
              <span>#{{ row.ruleId ?? '-' }}</span>
              <span v-if="row.ruleName" style="margin-left: 6px; color: #606266">{{ row.ruleName }}</span>
            </template>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="规则 owner" width="110">
          <template #default="{ row }">
            <el-tag v-if="row.ruleOwner" size="small" type="info">{{ actorLabel(row.ruleOwner) }}</el-tag>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="命中" width="74">
          <template #default="{ row }">
            <el-tag size="small" :type="row.matched ? 'success' : 'danger'">{{ row.matched ? '是' : '否' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="未命中原因" width="160" show-overflow-tooltip>
          <template #default="{ row }">
            <el-tag v-if="row.missReason" size="small" type="info">{{ row.missReason }}</el-tag>
            <span v-else>-</span>
          </template>
        </el-table-column>
        <el-table-column prop="durationMs" label="耗时(ms)" width="90" />
        <el-table-column label="时间" width="165">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="88" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openDetail(row)">定位</el-button>
          </template>
        </el-table-column>
      </el-table>

      <div style="margin-top: 12px; text-align: right">
        <el-pagination
          v-model:current-page="page"
          v-model:page-size="size"
          :total="total"
          :page-sizes="[10, 20, 50, 100]"
          layout="total, sizes, prev, pager, next"
          @current-change="load"
          @size-change="onFilterChange"
        />
      </div>

      <el-drawer v-model="drawerVisible" title="调用详情" size="62%">
        <template v-if="detail">
          <div class="detail-actions">
            <el-button v-if="detail.type === 'HTTP'" size="small" @click="replay">重放请求</el-button>
            <el-button v-if="detail.type === 'HTTP'" size="small" @click="copyCurl">复制 curl</el-button>
            <el-button
              v-if="detail.type === 'HTTP' || detail.type === 'METHOD'"
              size="small"
              type="primary"
              plain
              @click="saveAsRule"
            >
              存为规则
            </el-button>
            <el-button v-if="detail.ruleId" size="small" @click="editRule">查看规则</el-button>
            <el-button v-if="detail.ruleId" size="small" type="danger" plain :loading="actionLoading" @click="disableRule">
              停用这条规则
            </el-button>
            <el-button v-if="detail.ruleId" size="small" plain :loading="actionLoading" @click="enableOneHour">
              临时开启 1 小时
            </el-button>
            <el-button v-if="detail.ruleId" size="small" plain @click="applyDisable">申请停用</el-button>
            <el-button v-if="detail.type === 'HTTP'" size="small" plain @click="debugSame">去调试面板</el-button>
          </div>

          <el-descriptions :column="2" border>
            <el-descriptions-item label="ID">{{ detail.id }}</el-descriptions-item>
            <el-descriptions-item label="trace">
              <el-button v-if="detail.traceId" link type="primary" class="mono" @click="filterByTrace(detail.traceId)">
                {{ detail.traceId }}
              </el-button>
              <span v-else>-</span>
            </el-descriptions-item>
            <el-descriptions-item label="类型">{{ detail.type }}</el-descriptions-item>
            <el-descriptions-item label="环境">{{ detail.environment || '项目级' }}</el-descriptions-item>
            <el-descriptions-item label="方法 / 路径" :span="2">
              <span class="mono">{{ detail.httpMethod || '-' }} {{ detail.requestPath || detail.target || '-' }}</span>
            </el-descriptions-item>
            <el-descriptions-item label="命中">{{ detail.matched ? '是' : '否' }}</el-descriptions-item>
            <el-descriptions-item label="耗时">{{ detail.durationMs }} ms</el-descriptions-item>
            <el-descriptions-item label="规则 ID">{{ detail.ruleId ?? '-' }}</el-descriptions-item>
            <el-descriptions-item label="规则名称">{{ detail.ruleName || '-' }}</el-descriptions-item>
            <el-descriptions-item label="规则 owner">
              <span v-if="detail.ruleOwner">{{ actorLabel(detail.ruleOwner) }}</span>
              <span v-else class="muted">-</span>
            </el-descriptions-item>
            <el-descriptions-item label="未命中原因">{{ detail.missReason || '-' }}</el-descriptions-item>
            <el-descriptions-item label="时间">{{ formatTime(detail.createdAt) }}</el-descriptions-item>
          </el-descriptions>

          <div v-if="diagnostics" class="detail-section">
            <h4>候选规则与失败条件</h4>
            <div class="muted" style="margin-bottom: 8px">
              共 {{ diagnostics.totalCandidates ?? (diagnostics.candidates || []).length }} 条候选
              <template v-if="diagnostics.matchedRuleId">，命中规则 #{{ diagnostics.matchedRuleId }}</template>
              <template v-else-if="diagnostics.hint">，{{ diagnostics.hint }}</template>
            </div>
            <el-empty v-if="!(diagnostics.candidates || []).length" description="没有类名/方法名或路径匹配的候选规则" :image-size="60" />
            <div v-for="candidate in diagnostics.candidates || []" :key="candidate.ruleId" class="candidate">
              <div class="candidate-head">
                <span>
                  <b>#{{ candidate.ruleId }}</b>
                  <span style="margin-left: 6px">{{ candidate.ruleName }}</span>
                </span>
                <span class="candidate-actions">
                  <el-tag size="small" :type="candidate.matched ? 'success' : 'danger'">
                    {{ candidate.matched ? '命中' : '未命中' }}
                  </el-tag>
                  <el-button v-if="candidate.ruleId" link type="primary" size="small" @click="editCandidate(candidate)">
                    编辑规则
                  </el-button>
                </span>
              </div>
              <div v-if="candidate.failedConditions?.length" class="condition-list">
                <div v-for="(condition, index) in candidate.failedConditions" :key="index" class="condition">
                  <el-tag size="small" type="warning">{{ condition.type }} · {{ condition.key }}</el-tag>
                  <span class="condition-text">
                    期望：<code>{{ condition.expected ?? '-' }}</code>
                    · 实际：<code>{{ condition.actual ?? '-' }}</code>
                    · {{ condition.message }}
                  </span>
                </div>
              </div>
              <div v-else class="muted">没有失败条件</div>
            </div>
          </div>

          <div class="detail-section">
            <h4>请求地址</h4>
            <pre class="json-box">{{ httpMockUrl || '-' }}</pre>
          </div>
          <div class="detail-section">
            <h4>请求头（敏感值脱敏）</h4>
            <pre class="json-box">{{ detail.requestHeaders || '-' }}</pre>
          </div>
          <div class="detail-section">
            <h4>请求体</h4>
            <pre class="json-box">{{ pretty(detail.requestBody) }}</pre>
          </div>
          <div class="detail-section">
            <h4>请求摘要</h4>
            <pre class="json-box">{{ detail.requestSummary || '-' }}</pre>
          </div>
          <div class="detail-section">
            <h4>响应摘要</h4>
            <pre class="json-box">{{ pretty(detail.responseSummary) }}</pre>
          </div>
        </template>
      </el-drawer>
    </template>
  </div>
</template>

<style scoped>
.detail-section {
  margin-top: 18px;
}

.detail-section h4 {
  margin: 0 0 8px;
  font-size: 14px;
  color: #303133;
}

.detail-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 16px;
}

.candidate {
  padding: 10px 12px;
  border: 1px solid #ebeef5;
  border-radius: 6px;
  margin-bottom: 8px;
}

.candidate-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.candidate-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.condition-list {
  margin-top: 8px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.condition {
  display: flex;
  gap: 8px;
  align-items: flex-start;
  font-size: 12px;
}

.condition-text {
  color: #606266;
  word-break: break-all;
}

.condition-text code {
  background: #f5f7fa;
  padding: 1px 4px;
  border-radius: 3px;
}
</style>
