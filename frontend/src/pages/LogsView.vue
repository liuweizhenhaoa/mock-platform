<script setup>
import { computed, ref, watch } from 'vue'
import { useProjectStore } from '../store/project'
import { listLogs } from '../api/logs'

const store = useProjectStore()
const project = computed(() => store.currentProject)

const logs = ref([])
const total = ref(0)
const page = ref(1)
const size = ref(20)
const type = ref('')
const loading = ref(false)

watch(
  () => store.currentId,
  async (id) => {
    logs.value = []
    total.value = 0
    page.value = 1
    if (id) await load()
  },
  { immediate: true }
)

async function load() {
  if (!store.currentId) return
  loading.value = true
  try {
    const { data } = await listLogs(store.currentId, {
      type: type.value || undefined,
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

function formatTime(value) {
  return value ? new Date(value).toLocaleString() : '-'
}

function typeTag(typeValue) {
  return { HTTP: 'success', METHOD: 'warning', MQ: 'primary', CACHE: 'info' }[typeValue] || 'info'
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
        <el-table-column type="expand">
          <template #default="{ row }">
            <div style="padding: 8px 16px">
              <div><b>请求摘要</b></div>
              <div class="json-box">{{ row.requestSummary || '-' }}</div>
              <div style="margin-top: 8px"><b>响应摘要</b></div>
              <div class="json-box">{{ row.responseSummary || '-' }}</div>
            </div>
          </template>
        </el-table-column>
        <el-table-column prop="id" label="ID" width="70" />
        <el-table-column label="类型" width="100">
          <template #default="{ row }">
            <el-tag size="small" :type="typeTag(row.type)">{{ row.type }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="target" label="目标" min-width="220" show-overflow-tooltip />
        <el-table-column label="命中" width="80">
          <template #default="{ row }">
            <el-tag size="small" :type="row.matched ? 'success' : 'danger'">{{ row.matched ? '是' : '否' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="durationMs" label="耗时(ms)" width="100" />
        <el-table-column label="时间" width="180">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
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
    </template>
  </div>
</template>
