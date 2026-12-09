<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useProjectStore } from '../store/project'
import { deleteCache, flushCache, getCache, listCache, setCache } from '../api/cache'
import PageHeader from '../components/ui/PageHeader.vue'
import TableToolbar from '../components/ui/TableToolbar.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'
import StatusTag from '../components/ui/StatusTag.vue'
import ProductionMockAlert from '../components/ui/ProductionMockAlert.vue'

const store = useProjectStore()
const project = computed(() => store.currentProject)
const currentEnvironment = computed(() => store.currentEnvironment)
const isProduction = computed(() => store.isProduction)
const environmentCode = computed(() => store.currentEnvironmentCode || undefined)
const envLabel = computed(() =>
  currentEnvironment.value ? `${currentEnvironment.value.name} (${currentEnvironment.value.code})` : '默认环境'
)

const entries = ref([])
const loading = ref(false)
const loadError = ref('')
const result = ref(null)
const keyword = ref('')
const formError = ref('')
const form = reactive({ key: 'demo:key', value: 'hello-cache', ttlSeconds: 0 })

const filteredEntries = computed(() => {
  const value = keyword.value.trim().toLowerCase()
  if (!value) return entries.value
  return entries.value.filter((row) =>
    [row.cacheKey, row.value].some((item) => String(item || '').toLowerCase().includes(value))
  )
})

watch(
  () => [store.currentId, store.currentEnvironmentId],
  async ([id]) => {
    entries.value = []
    result.value = null
    if (id) await loadEntries()
  },
  { immediate: true }
)

function errorText(error, fallback) {
  return error?.response?.data?.message || error?.message || fallback
}

async function loadEntries() {
  if (!store.currentId) return
  loading.value = true
  loadError.value = ''
  try {
    const { data } = await listCache(store.currentId, environmentCode.value)
    entries.value = data
  } catch (error) {
    loadError.value = errorText(error, '缓存列表加载失败')
  } finally {
    loading.value = false
  }
}

async function save() {
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止写入 Mock 缓存')
    return
  }
  formError.value = ''
  if (!form.key) {
    formError.value = '请填写 Key'
    return
  }
  if (form.value === '') {
    ElMessage.warning('请填写 Value')
    return
  }
  try {
    const { data } = await setCache(
      store.currentId,
      { key: form.key, value: form.value, ttlSeconds: form.ttlSeconds },
      environmentCode.value
    )
    result.value = { found: true, key: data.cacheKey, value: data.value, expireAt: data.expireAt }
    await loadEntries()
    ElMessage.success('已写入缓存')
  } catch (error) {
    ElMessage.error(errorText(error, '写入缓存失败'))
  }
}

async function load() {
  formError.value = ''
  if (!form.key) {
    formError.value = '请填写 Key'
    return
  }
  try {
    const { data } = await getCache(store.currentId, form.key, environmentCode.value)
    result.value = data
    if (!data.found) {
      ElMessage.info('Key 不存在或已过期')
    }
  } catch (error) {
    ElMessage.error(errorText(error, '读取缓存失败'))
  }
}

async function removeKey(key) {
  await ElMessageBox.confirm(`确定删除缓存 Key「${key}」吗？`, '删除缓存', { type: 'warning' })
  try {
    await deleteCache(store.currentId, key, environmentCode.value)
    await loadEntries()
    ElMessage.success('已删除')
  } catch (error) {
    ElMessage.error(errorText(error, '删除缓存失败'))
  }
}

function readEntry(key) {
  form.key = key
  load()
}

async function flushAll() {
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止操作 Mock 缓存')
    return
  }
  await ElMessageBox.confirm(
    `将清空环境「${envLabel.value}」的全部缓存，当前列表共 ${entries.value.length} 个 Key；其他环境不受影响，此操作不可恢复。`,
    '清空缓存',
    { type: 'warning', confirmButtonText: '清空当前环境缓存', cancelButtonText: '取消' }
  )
  try {
    const { data } = await flushCache(store.currentId, environmentCode.value)
    await loadEntries()
    ElMessage.success(`已清空 ${data.deleted} 个 Key（${envLabel.value}）`)
  } catch (error) {
    ElMessage.error(errorText(error, '清空缓存失败'))
  }
}

function formatTime(value) {
  return value ? new Date(value).toLocaleString() : '永不过期'
}

function onEntryCommand(command, row) {
  if (command === 'read') readEntry(row.cacheKey)
  if (command === 'delete') removeKey(row.cacheKey)
}
</script>

<template>
  <div class="page">
    <PageHeader title="缓存 Mock" :subtitle="`模拟 Redis key/value 与 TTL · 当前环境 ${envLabel}`">
      <template #actions>
        <el-button type="danger" plain :disabled="!project || isProduction" @click="flushAll">清空缓存</el-button>
      </template>
    </PageHeader>

    <ProductionMockAlert :environment="currentEnvironment" />

    <EmptyState
      v-if="!project"
      title="还没有可用的项目"
      description="缓存 Key 归属项目并按环境隔离，先创建或加入一个项目。"
    >
      <template #actions>
        <el-button type="primary" @click="$router.push('/projects')">前往项目与成员</el-button>
      </template>
    </EmptyState>

    <div v-else class="cache-grid">
      <section class="panel">
        <h3 class="panel-title">读写操作</h3>
        <p class="panel-hint">同名 Key 可在不同环境保存不同值，读写与清空只作用于当前环境。</p>
        <el-form label-position="top" @submit.prevent>
          <el-form-item label="Key" required :error="formError">
            <el-input v-model="form.key" class="mono" placeholder="demo:key" @input="formError = ''" />
          </el-form-item>
          <el-form-item label="Value">
            <el-input v-model="form.value" type="textarea" :rows="4" class="mono" />
          </el-form-item>
          <el-form-item label="TTL(秒)">
            <el-input-number v-model="form.ttlSeconds" :min="0" :max="8640000" class="full-width" />
            <div class="field-hint">0 表示永不过期</div>
          </el-form-item>
          <div class="panel-actions">
            <el-button type="primary" :disabled="isProduction" @click="save">SET</el-button>
            <el-button @click="load">GET</el-button>
          </div>
        </el-form>
        <div v-if="result" class="result-block">
          <div class="result-label">操作结果</div>
          <pre class="json-box">{{ JSON.stringify(result, null, 2) }}</pre>
        </div>
      </section>

      <section class="panel">
        <div class="entries-head">
          <h3 class="panel-title">当前环境缓存</h3>
          <span class="muted">共 {{ entries.length }} 个 Key</span>
        </div>
        <TableToolbar dense>
          <template #left>
            <el-input v-model="keyword" placeholder="搜索 Key 或 Value" clearable class="filter-input" />
          </template>
          <template #right>
            <el-button @click="loadEntries">刷新</el-button>
          </template>
        </TableToolbar>

        <ErrorState v-if="loadError" title="缓存加载失败" :message="loadError" @retry="loadEntries" />
        <LoadingSkeleton v-else-if="loading" :rows="5" />
        <EmptyState
          v-else-if="!entries.length"
          title="当前环境还没有缓存"
          description="在左侧写入一个 Key，或从其他环境复制数据后写入。"
        >
          <template #actions>
            <el-button type="primary" :disabled="isProduction" @click="save">写入示例缓存</el-button>
          </template>
        </EmptyState>
        <template v-else>
          <el-table :data="filteredEntries" row-key="cacheKey">
            <el-table-column prop="cacheKey" label="Key" min-width="160" fixed="left">
              <template #default="{ row }"><span class="mono">{{ row.cacheKey }}</span></template>
            </el-table-column>
            <el-table-column label="Value" min-width="180">
              <template #default="{ row }">
                <div class="value-preview" :title="row.value">{{ row.value }}</div>
              </template>
            </el-table-column>
            <el-table-column label="过期时间" width="180">
              <template #default="{ row }">
                <span v-if="row.expireAt" class="mono">{{ formatTime(row.expireAt) }}</span>
                <StatusTag v-else status="info" label="永不过期" />
              </template>
            </el-table-column>
            <el-table-column label="操作" width="160" fixed="right">
              <template #default="{ row }">
                <el-button link type="primary" @click="readEntry(row.cacheKey)">读取</el-button>
                <el-dropdown trigger="click" @command="(command) => onEntryCommand(command, row)">
                  <el-button link>更多</el-button>
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item command="read">读取到左侧</el-dropdown-item>
                      <el-dropdown-item command="delete" divided>删除</el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
              </template>
            </el-table-column>
            <template #empty>
              <EmptyState title="没有匹配的 Key" description="换个关键词，或清空搜索条件。" />
            </template>
          </el-table>
        </template>
      </section>
    </div>
  </div>
</template>

<style scoped>
.cache-grid {
  display: grid;
  grid-template-columns: 380px minmax(0, 1fr);
  gap: var(--mp-space-4);
  align-items: start;
}

@media (max-width: 1080px) {
  .cache-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

.panel {
  padding: var(--mp-space-4);
  background: var(--mp-surface);
  border: 1px solid var(--mp-border-light);
  border-radius: var(--mp-radius);
}

.panel-title {
  margin: 0 0 var(--mp-space-2);
  font-size: var(--mp-font-md);
  line-height: var(--mp-line-md);
  font-weight: 600;
  color: var(--mp-text);
}

.panel-hint {
  margin: 0 0 var(--mp-space-3);
  font-size: var(--mp-font-xs);
  line-height: var(--mp-line-xs);
  color: var(--mp-text-secondary);
}

.panel-actions {
  display: flex;
  gap: var(--mp-space-2);
}

.entries-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--mp-space-2);
}

.full-width {
  width: 100%;
}

.field-hint {
  margin-top: var(--mp-space-1);
  font-size: var(--mp-font-xs);
  line-height: var(--mp-line-xs);
  color: var(--mp-text-secondary);
}

.result-block {
  margin-top: var(--mp-space-4);
}

.result-label {
  margin-bottom: var(--mp-space-1);
  font-size: var(--mp-font-xs);
  color: var(--mp-text-secondary);
}

.filter-input {
  width: 220px;
}

.value-preview {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--mp-font-mono);
  font-size: var(--mp-font-xs);
  color: var(--mp-text-secondary);
}
</style>
