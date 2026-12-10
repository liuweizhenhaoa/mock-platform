<script setup>
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useProjectStore } from '../store/project'
import { getLog, listLogs, exportLogs } from '../api/logs'
import { describeApiError } from '../api/client'
import { disableRule as apiDisableRule, enableRule, requestDisable } from '../api/collaboration'
import { backendBaseUrl } from '../utils/endpoint'
import { actorLabel } from '../utils/actor'
import { exportLogParams, listLogParams } from '../utils/logQuery'
import PageHeader from '../components/ui/PageHeader.vue'
import TableToolbar from '../components/ui/TableToolbar.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'
import StatusTag from '../components/ui/StatusTag.vue'
import PtIcon from '../components/ui/PtIcon.vue'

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
const instanceFilter = ref('')
const loading = ref(false)
const exporting = ref(false)
const loadError = ref('')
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
  loadError.value = ''
  try {
    const { data } = await listLogs(store.currentId, listLogParams({
      type: type.value,
      matched: matched.value,
      environment: store.currentEnvironmentCode,
      traceId: traceFilter.value,
      instanceId: instanceFilter.value,
      page: page.value - 1,
      size: size.value
    }))
    logs.value = data.content
    total.value = data.totalElements
  } catch (error) {
    loadError.value = describeApiError(error, '调用日志加载失败')
  } finally {
    loading.value = false
  }
}

function onFilterChange() {
  page.value = 1
  load()
}

function downloadFilename(headers) {
  const disposition = headers?.['content-disposition'] || ''
  const utf8 = disposition.match(/filename\*=UTF-8''([^;]+)/i)
  if (utf8?.[1]) {
    try {
      return decodeURIComponent(utf8[1])
    } catch (error) {
      return utf8[1]
    }
  }
  const plain = disposition.match(/filename="?([^";]+)"?/i)
  return plain?.[1] || `invocation-logs-${project.value?.code || 'project'}.csv`
}

async function exportCsv() {
  if (!store.currentId) return
  exporting.value = true
  try {
    const response = await exportLogs(store.currentId, exportLogParams({
      type: type.value,
      matched: matched.value,
      environment: store.currentEnvironmentCode,
      traceId: traceFilter.value,
      instanceId: instanceFilter.value
    }))
    const blob = response.data instanceof Blob
      ? response.data
      : new Blob([response.data], { type: 'text/csv;charset=utf-8' })
    const url = URL.createObjectURL(blob)
    const anchor = document.createElement('a')
    anchor.href = url
    anchor.download = downloadFilename(response.headers)
    document.body.appendChild(anchor)
    anchor.click()
    anchor.remove()
    URL.revokeObjectURL(url)
    const count = Number(response.headers?.['x-export-count'] ?? 0)
    const truncated = response.headers?.['x-export-truncated'] === 'true'
    if (truncated) {
      ElMessage.warning(`已导出最近 ${count} 条（超过上限，较早日志未包含）`)
    } else {
      ElMessage.success(`已导出 ${count} 条调用日志`)
    }
  } catch (error) {
    ElMessage.error(describeApiError(error, '导出日志失败'))
  } finally {
    exporting.value = false
  }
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

function pad(value) {
  return String(value).padStart(2, '0')
}

function formatTime(value) {
  if (!value) return '-'
  const date = new Date(value)
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} `
    + `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
}

function shortTrace(value) {
  if (!value) return ''
  return value.length > 14 ? `${value.slice(0, 14)}…` : value
}

function typeBadgeClass(typeValue) {
  return {
    HTTP: 'pt-badge--accent',
    METHOD: 'pt-badge--purple',
    MQ: 'pt-badge--info',
    CACHE: 'pt-badge--p2'
  }[typeValue] || 'pt-badge--neutral'
}

function rowClass({ row }) {
  return row.matched ? '' : 'row-miss'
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

const returnTo = computed(() => {
  const value = route.query.returnTo
  return typeof value === 'string' && value.startsWith('/') ? value : ''
})

const origin = computed(() => route.fullPath)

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
      traceId: log.traceId || '',
      returnTo: origin.value
    }
  })
}

function editRule() {
  if (!detail.value) return
  const section = detail.value.type === 'METHOD' ? 'method-rules' : 'http-rules'
  router.push({
    path: sectionPath(section),
    query: { editRuleId: detail.value.ruleId, returnTo: origin.value }
  })
}

function editCandidate(candidate) {
  if (!detail.value || !candidate?.ruleId) return
  const section = detail.value.type === 'METHOD' ? 'method-rules' : 'http-rules'
  router.push({
    path: sectionPath(section),
    query: { editRuleId: candidate.ruleId, returnTo: origin.value }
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
    query: { fromLogId: detail.value.id, returnTo: origin.value }
  })
}

function debugSame() {
  router.push({
    path: sectionPath('debug'),
    query: {
      method: detail.value?.httpMethod || '',
      path: detail.value?.requestPath || '',
      query: detail.value?.requestQuery || '',
      autoSend: '1',
      returnTo: origin.value
    }
  })
}

function onRowCommand(command, row) {
  detail.value = row
  if (command === 'replay') replay()
  else if (command === 'save') saveAsRule()
  else if (command === 'curl') copyCurl()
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
    <PageHeader title="调用日志" :subtitle="`HTTP / 方法 / 消息 / 缓存命中记录 · 当前环境 ${store.currentEnvironment ? store.currentEnvironment.name + ' (' + store.currentEnvironment.code + ')' : '默认环境'}`">
      <template #actions>
        <el-button v-if="returnTo" @click="router.push(returnTo)">返回来源</el-button>
      </template>
    </PageHeader>

    <EmptyState
      v-if="!project"
      title="还没有可用的项目"
      description="调用日志归属项目并按环境过滤，先创建或加入一个项目。"
    >
      <template #actions>
        <el-button type="primary" @click="$router.push('/projects')">前往项目与成员</el-button>
      </template>
    </EmptyState>

    <div v-else class="data-panel">
      <div class="panel-toolbar">
        <TableToolbar dense>
          <template #left>
            <el-select v-model="type" placeholder="全部类型" clearable class="filter-select" @change="onFilterChange">
              <el-option label="HTTP" value="HTTP" />
              <el-option label="METHOD" value="METHOD" />
              <el-option label="MQ" value="MQ" />
              <el-option label="CACHE" value="CACHE" />
            </el-select>
            <el-select v-model="matched" placeholder="命中情况" clearable class="filter-select" @change="onFilterChange">
              <el-option label="仅命中" value="true" />
              <el-option label="仅未命中" value="false" />
            </el-select>
            <el-input
              v-model="traceFilter"
              placeholder="按 Trace ID 定位"
              clearable
              class="trace-filter"
              @keyup.enter="onFilterChange"
              @clear="onFilterChange"
            />
            <el-input
              v-model="instanceFilter"
              placeholder="按实例筛选"
              clearable
              class="instance-filter"
              @keyup.enter="onFilterChange"
              @clear="onFilterChange"
            />
          </template>
          <template #right>
            <span class="result-count">{{ total }} 条记录</span>
            <el-button size="small" :loading="exporting" @click="exportCsv">导出 CSV</el-button>
            <el-button size="small" @click="load">刷新</el-button>
          </template>
        </TableToolbar>
      </div>

      <div v-if="loadError" class="panel-body">
        <ErrorState title="调用日志加载失败" :message="loadError" @retry="load" />
      </div>
      <div v-else-if="loading && !logs.length" class="panel-body">
        <LoadingSkeleton :rows="6" />
      </div>
      <EmptyState
        v-else-if="!logs.length"
        plain
        title="当前筛选条件下没有调用日志"
        description="发起一次 Mock 调用，或清空筛选条件后重试。"
        icon="file"
      >
        <template #actions>
          <el-button type="primary" @click="router.push(sectionPath('debug'))">前往调试台</el-button>
        </template>
      </EmptyState>
      <template v-else>
        <el-table :data="logs" v-loading="loading" row-key="id" :row-class-name="rowClass">
          <el-table-column label="类型" width="82">
            <template #default="{ row }">
              <span class="pt-badge" :class="typeBadgeClass(row.type)">{{ row.type }}</span>
            </template>
          </el-table-column>
          <el-table-column label="Trace ID" width="158">
            <template #default="{ row }">
              <el-tooltip v-if="row.traceId" :content="row.traceId" placement="top">
                <el-button link type="primary" class="mono trace-link" @click="filterByTrace(row.traceId)">
                  {{ shortTrace(row.traceId) }}
                </el-button>
              </el-tooltip>
              <span v-else class="muted">-</span>
            </template>
          </el-table-column>
          <el-table-column label="目标" min-width="200" show-overflow-tooltip>
            <template #default="{ row }">
              <span class="mono">{{ row.target }}</span>
            </template>
          </el-table-column>
          <el-table-column label="来源 IP" width="132">
            <template #default="{ row }">
              <span v-if="row.remoteIp" class="mono">{{ row.remoteIp }}</span>
              <span v-else class="muted">-</span>
            </template>
          </el-table-column>
          <el-table-column label="规则" min-width="150" show-overflow-tooltip>
            <template #default="{ row }">
              <template v-if="row.ruleId || row.ruleName">
                <span class="rule-id">#{{ row.ruleId ?? '-' }}</span>
                <span v-if="row.ruleName" class="rule-label">{{ row.ruleName }}</span>
              </template>
              <span v-else class="muted">-</span>
            </template>
          </el-table-column>
          <el-table-column label="命中" width="78">
            <template #default="{ row }">
              <StatusTag :status="row.matched ? 'success' : 'danger'" :label="row.matched ? '命中' : '未命中'" />
            </template>
          </el-table-column>
          <el-table-column label="未命中原因" width="140" show-overflow-tooltip>
            <template #default="{ row }">
              <span v-if="row.missReason" class="pt-badge pt-badge--neutral">{{ row.missReason }}</span>
              <span v-else class="muted">-</span>
            </template>
          </el-table-column>
          <el-table-column label="耗时" width="88">
            <template #default="{ row }">
              <span class="num-cell">{{ row.durationMs }}<small v-if="row.durationMs != null"> ms</small></span>
            </template>
          </el-table-column>
          <el-table-column label="时间" width="172">
            <template #default="{ row }"><span class="time-cell">{{ formatTime(row.createdAt) }}</span></template>
          </el-table-column>
          <el-table-column label="操作" width="124" fixed="right">
            <template #default="{ row }">
              <div class="row-actions">
                <el-button link type="primary" @click="openDetail(row)">详情</el-button>
                <el-dropdown trigger="click" @command="(command) => onRowCommand(command, row)">
                  <el-button link>更多</el-button>
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item v-if="row.type === 'HTTP'" command="replay">重放请求</el-dropdown-item>
                      <el-dropdown-item v-if="row.type === 'HTTP'" command="curl">复制 curl</el-dropdown-item>
                      <el-dropdown-item
                        v-if="['HTTP', 'METHOD'].includes(row.type)"
                        command="save"
                        :divided="row.type === 'HTTP'"
                      >存为规则</el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
                <button type="button" class="row-chev-btn" aria-label="查看详情" @click="openDetail(row)">
                  <PtIcon name="chev" :size="14" class="row-chev" />
                </button>
              </div>
            </template>
          </el-table-column>
        </el-table>

        <div class="pager pagination-row">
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
      </template>

      <el-drawer v-model="drawerVisible" title="调用详情" size="62%">
        <template v-if="detail">
          <div class="detail-summary">
            <span class="pt-badge" :class="typeBadgeClass(detail.type)">{{ detail.type }}</span>
            <StatusTag :status="detail.matched ? 'success' : 'danger'" :label="detail.matched ? '命中规则' : '未命中'" />
            <span v-if="detail.traceId" class="mono detail-trace" :title="detail.traceId">{{ detail.traceId }}</span>
            <span class="detail-meta">{{ formatTime(detail.createdAt) }} · {{ detail.durationMs }} ms</span>
          </div>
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

          <el-descriptions :column="2" class="detail-desc">
            <el-descriptions-item label="ID">{{ detail.id }}</el-descriptions-item>
            <el-descriptions-item label="Trace ID">
              <el-button v-if="detail.traceId" link type="primary" class="mono" @click="filterByTrace(detail.traceId)">
                {{ detail.traceId }}
              </el-button>
              <span v-else>-</span>
            </el-descriptions-item>
            <el-descriptions-item label="类型">{{ detail.type }}</el-descriptions-item>
            <el-descriptions-item label="环境">{{ detail.environment || '项目级' }}</el-descriptions-item>
            <el-descriptions-item label="实例">
              <span v-if="detail.instanceId" class="mono">{{ detail.instanceId }}</span>
              <span v-else class="muted">-</span>
            </el-descriptions-item>
            <el-descriptions-item label="来源 IP（TCP）">
              <span v-if="detail.remoteIp" class="mono">{{ detail.remoteIp }}</span>
              <span v-else class="muted">-</span>
            </el-descriptions-item>
            <el-descriptions-item label="方法 / 路径" :span="2">
              <span class="mono">{{ detail.httpMethod || '-' }} {{ detail.requestPath || detail.target || '-' }}</span>
            </el-descriptions-item>
            <el-descriptions-item label="命中">{{ detail.matched ? '是' : '否' }}</el-descriptions-item>
            <el-descriptions-item label="耗时">{{ detail.durationMs }} ms</el-descriptions-item>
            <el-descriptions-item label="规则 ID">{{ detail.ruleId ?? '-' }}</el-descriptions-item>
            <el-descriptions-item label="规则名称">{{ detail.ruleName || '-' }}</el-descriptions-item>
            <el-descriptions-item label="规则所有者">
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
            <EmptyState
              v-if="!(diagnostics.candidates || []).length"
              plain
              icon="search"
              title="没有候选规则"
              description="没有类名/方法名或路径匹配的候选规则。"
            />
            <div v-for="candidate in diagnostics.candidates || []" :key="candidate.ruleId" class="candidate">
              <div class="candidate-head">
                <span>
                  <b>#{{ candidate.ruleId }}</b>
                  <span style="margin-left: 6px">{{ candidate.ruleName }}</span>
                </span>
                <span class="candidate-actions">
                  <StatusTag :status="candidate.matched ? 'success' : 'danger'" :label="candidate.matched ? '命中' : '未命中'" />
                  <el-button v-if="candidate.ruleId" link type="primary" size="small" @click="editCandidate(candidate)">
                    编辑规则
                  </el-button>
                </span>
              </div>
              <div v-if="candidate.failedConditions?.length" class="condition-list">
                <div v-for="(condition, index) in candidate.failedConditions" :key="index" class="condition">
                  <span class="pt-badge pt-badge--warn">{{ condition.type }} · {{ condition.key }}</span>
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
    </div>
  </div>
</template>

<style scoped>
.filter-select {
  width: 132px;
}

.trace-filter {
  width: 210px;
}

.instance-filter {
  width: 170px;
}

.trace-link {
  max-width: 132px;
  overflow: hidden;
  font-size: var(--mp-font-xs);
}

.trace-link :deep(span) {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.result-count {
  margin-right: 2px;
  font-size: 11.5px;
  color: var(--pt-faint);
  font-variant-numeric: tabular-nums;
}

.row-actions {
  display: flex;
  align-items: center;
  gap: var(--mp-space-2);
  white-space: nowrap;
}

.row-chev-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 20px;
  height: 20px;
  padding: 0;
  border: none;
  border-radius: 5px;
  background: transparent;
  color: var(--pt-faint);
  cursor: pointer;
}

.row-chev-btn:hover {
  background: var(--pt-panel-2);
  color: var(--pt-accent-text);
}

.detail-summary {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  padding: 10px 12px;
  margin-bottom: 14px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 9px;
  background: var(--pt-row-hover);
}

.detail-trace {
  max-width: 260px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--pt-accent-text);
  font-size: 11.5px;
}

.detail-meta {
  margin-left: auto;
  font-size: 11.5px;
  color: var(--pt-faint);
  font-variant-numeric: tabular-nums;
}

.rule-id {
  color: var(--mp-text-secondary);
}

.rule-label {
  margin-left: 6px;
  color: var(--mp-text-secondary);
}

.num-cell {
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.num-cell small {
  color: var(--mp-text-secondary);
}

.time-cell {
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.pagination-row {
  display: flex;
  justify-content: flex-end;
}

.detail-desc {
  padding: 2px 14px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 9px;
  background: var(--pt-panel);
}

.detail-desc :deep(.el-descriptions__cell) {
  padding: 8px 12px 8px 0;
  border-bottom: 1px solid var(--pt-line-soft);
  vertical-align: top;
}

.detail-desc :deep(.el-descriptions__label) {
  width: 104px;
  padding-right: 12px;
  font-size: 11.5px;
  font-weight: 500;
  color: var(--pt-faint);
}

.detail-desc :deep(.el-descriptions__content) {
  font-size: 12.5px;
  color: var(--pt-text);
}

.detail-section {
  margin-top: var(--mp-space-4);
}

.detail-section h4 {
  margin: 0 0 var(--mp-space-2);
  font-size: 10.5px;
  font-weight: 700;
  letter-spacing: 0.06em;
  text-transform: uppercase;
  color: var(--pt-faint);
}

.detail-actions {
  display: flex;
  gap: var(--mp-space-2);
  flex-wrap: wrap;
  margin-bottom: var(--mp-space-4);
}

.candidate {
  padding: var(--mp-space-3);
  border: 1px solid var(--mp-border-light);
  border-radius: var(--mp-radius);
  margin-bottom: var(--mp-space-2);
}

.candidate-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--mp-space-3);
}

.candidate-actions {
  display: flex;
  align-items: center;
  gap: var(--mp-space-2);
}

.condition-list {
  margin-top: var(--mp-space-2);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.condition {
  display: flex;
  gap: var(--mp-space-2);
  align-items: flex-start;
  font-size: var(--mp-font-xs);
}

.condition-text {
  color: var(--mp-text-secondary);
  word-break: break-all;
}

.condition-text code {
  background: var(--mp-surface-hover);
  padding: 1px 4px;
  border-radius: var(--mp-radius-sm);
}
</style>
