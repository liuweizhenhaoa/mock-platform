<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useProjectStore } from '../store/project'
import { deleteCache, flushCache, getCache, listCache, setCache } from '../api/cache'

const store = useProjectStore()
const project = computed(() => store.currentProject)
const currentEnvironment = computed(() => store.currentEnvironment)
const environmentCode = computed(() => store.currentEnvironmentCode || undefined)

const entries = ref([])
const loading = ref(false)
const result = ref(null)
const form = reactive({ key: 'demo:key', value: 'hello-cache', ttlSeconds: 0 })

watch(
  () => [store.currentId, store.currentEnvironmentId],
  async ([id]) => {
    entries.value = []
    result.value = null
    if (id) await loadEntries()
  },
  { immediate: true }
)

async function loadEntries() {
  if (!store.currentId) return
  loading.value = true
  try {
    const { data } = await listCache(store.currentId, environmentCode.value)
    entries.value = data
  } finally {
    loading.value = false
  }
}

async function save() {
  if (!form.key || form.value === '') {
    ElMessage.warning('请填写 Key 和 Value')
    return
  }
  const { data } = await setCache(store.currentId, {
    key: form.key,
    value: form.value,
    ttlSeconds: form.ttlSeconds
  }, environmentCode.value)
  result.value = { found: true, key: data.cacheKey, value: data.value, expireAt: data.expireAt }
  await loadEntries()
  ElMessage.success('已写入缓存')
}

async function load() {
  if (!form.key) {
    ElMessage.warning('请填写 Key')
    return
  }
  const { data } = await getCache(store.currentId, form.key, environmentCode.value)
  result.value = data
  if (!data.found) {
    ElMessage.info('Key 不存在或已过期')
  }
}

async function removeKey(key) {
  await ElMessageBox.confirm(`确定删除缓存 Key「${key}」吗？`, '删除缓存', { type: 'warning' })
  await deleteCache(store.currentId, key, environmentCode.value)
  await loadEntries()
  ElMessage.success('已删除')
}

async function flushAll() {
  const envLabel = currentEnvironment.value
    ? `${currentEnvironment.value.name} (${currentEnvironment.value.code})`
    : '默认环境'
  await ElMessageBox.confirm(
    `将清空环境「${envLabel}」的全部缓存，当前列表共 ${entries.value.length} 个 Key；其他环境不受影响，此操作不可恢复。`,
    '清空缓存',
    { type: 'warning', confirmButtonText: '清空当前环境缓存', cancelButtonText: '取消' }
  )
  const { data } = await flushCache(store.currentId, environmentCode.value)
  await loadEntries()
  ElMessage.success(`已清空 ${data.deleted} 个 Key（${envLabel}）`)
}

function formatTime(value) {
  return value ? new Date(value).toLocaleString() : '永不过期'
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <h2 class="page-title">
        缓存 Mock
        <small v-if="project">
          {{ project.name }} ({{ project.code }}) · {{ currentEnvironment ? currentEnvironment.name + ' (' + currentEnvironment.code + ')' : '默认环境' }} · 模拟 Redis key/value 与 TTL
        </small>
        <small v-else>模拟 Redis key/value 与 TTL</small>
      </h2>
      <div class="toolbar">
        <el-button @click="loadEntries">刷新</el-button>
        <el-button type="danger" plain :disabled="!project" @click="flushAll">清空缓存</el-button>
      </div>
    </div>

    <el-alert
      v-if="!project"
      type="info"
      :closable="false"
      title="请先在「项目 / 环境」中选择或创建项目"
      style="margin-bottom: 16px"
    />
    <el-alert
      v-if="project"
      type="warning"
      :closable="false"
      title="缓存 Key 按环境隔离：同名 Key 可在不同环境保存不同值，读写与清空只作用于当前环境。"
      style="margin-bottom: 16px"
    />

    <el-row v-if="project" :gutter="16">
      <el-col :span="9">
        <el-card shadow="never">
          <h4 style="margin-top: 0">读写操作</h4>
          <el-form label-width="90px">
            <el-form-item label="Key" required>
              <el-input v-model="form.key" />
            </el-form-item>
            <el-form-item label="Value">
              <el-input v-model="form.value" type="textarea" :rows="4" class="mono" />
            </el-form-item>
            <el-form-item label="TTL(秒)">
              <el-input-number v-model="form.ttlSeconds" :min="0" :max="8640000" style="width: 100%" />
              <div class="muted">0 表示永不过期</div>
            </el-form-item>
            <el-form-item>
              <el-button type="primary" @click="save">SET</el-button>
              <el-button @click="load">GET</el-button>
            </el-form-item>
          </el-form>
          <div v-if="result" class="json-box">{{ JSON.stringify(result, null, 2) }}</div>
        </el-card>
      </el-col>
      <el-col :span="15">
        <el-card shadow="never">
          <h4 style="margin-top: 0">当前环境缓存</h4>
          <el-table :data="entries" v-loading="loading" border size="small">
            <el-table-column prop="cacheKey" label="Key" min-width="160" />
            <el-table-column prop="value" label="Value" min-width="180" show-overflow-tooltip />
            <el-table-column label="过期时间" width="180">
              <template #default="{ row }">{{ formatTime(row.expireAt) }}</template>
            </el-table-column>
            <el-table-column label="操作" width="130">
              <template #default="{ row }">
                <el-button size="small" @click="form.key = row.cacheKey; load()">读取</el-button>
                <el-button size="small" type="danger" plain @click="removeKey(row.cacheKey)">删除</el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-card>
      </el-col>
    </el-row>
  </div>
</template>
