<script setup>
import { computed, ref, watch } from 'vue'
import { useProjectStore } from '../store/project'
import { listLogs } from '../api/logs'
import { listEnvironments } from '../api/projects'

const store = useProjectStore()
const project = computed(() => store.currentProject)

const logs = ref([])
const total = ref(0)
const page = ref(1)
const size = ref(20)
const type = ref('')
const matched = ref('')
const environment = ref('')
const environments = ref([])
const loading = ref(false)
const detail = ref(null)
const drawerVisible = ref(false)

watch(
  () => store.currentId,
  async (id) => {
    logs.value = []
    environments.value = []
    total.value = 0
    page.value = 1
    environment.value = ''
    if (!id) return
    const { data } = await listEnvironments(id)
    environments.value = data || []
    await load()
  },
  { immediate: true }
)

async function load() {
  if (!store.currentId) return
  loading.value = true
  try {
    const { data } = await listLogs(store.currentId, {
      type: type.value || undefined,
      matched: matched.value === '' ? undefined : matched.value === 'true',
      environment: environment.value || undefined,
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

function openDetail(row) {
  detail.value = row
  drawerVisible.value = true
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
</script>

<template>
  <div class="page">
    <div class="page-head">
      <h2 class="page-title">调用日志 <small>HTTP / 方法 / 消息 / 缓存命中记录</small></h2>
      <div class="toolbar">
        <el-select v-model="type" placeholder="全部类型" clearable style="width: 150px" @change="onFilterChange">
          <el-option label="HTTP" value="HTTP" />
          <el-option label="METHOD" value="METHOD" />
          <el-option label="MQ" value="MQ" />
          <el-option label="CACHE" value="CACHE" />
        </el-select>
        <el-select v-model="matched" placeholder="命中情况" clearable style="width: 140px" @change="onFilterChange">
          <el-option label="仅命中" value="true" />
          <el-option label="仅未命中" value="false" />
        </el-select>
        <el-select v-model="environment" placeholder="全部环境" clearable style="width: 170px" @change="onFilterChange">
          <el-option
            v-for="env in environments"
            :key="env.id"
            :label="`${env.name} (${env.code})`"
            :value="env.code"
          />
        </el-select>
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
      <el-alert
        type="info"
        :closable="false"
        title="HTTP / 方法日志带环境字段并可筛选；MQ 与缓存是项目级能力，日志环境为空，不随环境隔离。"
        style="margin-bottom: 12px"
      />
      <el-table :data="logs" v-loading="loading" border>
        <el-table-column prop="id" label="ID" width="70" />
        <el-table-column label="类型" width="100">
          <template #default="{ row }">
            <el-tag size="small" :type="typeTag(row.type)">{{ row.type }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="环境" width="110">
          <template #default="{ row }">
            <span v-if="row.environment" class="mono">{{ row.environment }}</span>
            <span v-else class="muted">项目级</span>
          </template>
        </el-table-column>
        <el-table-column prop="target" label="目标" min-width="220" show-overflow-tooltip />
        <el-table-column label="规则" min-width="150" show-overflow-tooltip>
          <template #default="{ row }">
            <template v-if="row.ruleId || row.ruleName">
              <span>#{{ row.ruleId ?? '-' }}</span>
              <span v-if="row.ruleName" style="margin-left: 6px; color: #606266">{{ row.ruleName }}</span>
            </template>
            <span v-else>-</span>
          </template>
        </el-table-column>
        <el-table-column label="命中" width="80">
          <template #default="{ row }">
            <el-tag size="small" :type="row.matched ? 'success' : 'danger'">{{ row.matched ? '是' : '否' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="未命中原因" width="170" show-overflow-tooltip>
          <template #default="{ row }">
            <el-tag v-if="row.missReason" size="small" type="info">{{ row.missReason }}</el-tag>
            <span v-else>-</span>
          </template>
        </el-table-column>
        <el-table-column prop="durationMs" label="耗时(ms)" width="100" />
        <el-table-column label="时间" width="180">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="90" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openDetail(row)">详情</el-button>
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

      <el-drawer v-model="drawerVisible" title="调用详情" size="60%">
        <template v-if="detail">
          <el-descriptions :column="2" border>
            <el-descriptions-item label="ID">{{ detail.id }}</el-descriptions-item>
            <el-descriptions-item label="类型">{{ detail.type }}</el-descriptions-item>
            <el-descriptions-item label="环境">{{ detail.environment || '项目级' }}</el-descriptions-item>
            <el-descriptions-item label="目标" :span="2">{{ detail.target || '-' }}</el-descriptions-item>
            <el-descriptions-item label="命中">{{ detail.matched ? '是' : '否' }}</el-descriptions-item>
            <el-descriptions-item label="耗时">{{ detail.durationMs }} ms</el-descriptions-item>
            <el-descriptions-item label="规则 ID">{{ detail.ruleId ?? '-' }}</el-descriptions-item>
            <el-descriptions-item label="规则名称">{{ detail.ruleName || '-' }}</el-descriptions-item>
            <el-descriptions-item label="未命中原因">{{ detail.missReason || '-' }}</el-descriptions-item>
            <el-descriptions-item label="时间">{{ formatTime(detail.createdAt) }}</el-descriptions-item>
          </el-descriptions>

          <div class="detail-section">
            <h4>请求头</h4>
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
</style>
