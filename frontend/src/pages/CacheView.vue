<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from '../element'
import { useProjectStore } from '../store/project'
import { deleteCache, flushCache, getCache, listCache, setCache } from '../api/cache'
import PageHeader from '../components/ui/PageHeader.vue'
import TableToolbar from '../components/ui/TableToolbar.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'
import StatusTag from '../components/ui/StatusTag.vue'
import ProductionMockAlert from '../components/ui/ProductionMockAlert.vue'
import PtIcon from '../components/ui/PtIcon.vue'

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
const operation = ref('SET')
const resultOp = ref('SET')
const form = reactive({ key: '', value: '', ttlSeconds: 0 })

const commandPreview = computed(() => {
  const key = (form.key || '').trim() || '<key>'
  if (operation.value === 'GET') return `GET ${key}`
  if (operation.value === 'DEL') return `DEL ${key}`
  const value = form.value === '' ? '<value>' : JSON.stringify(form.value)
  const ttl = form.ttlSeconds > 0 ? ` EX ${form.ttlSeconds}` : ''
  return `SET ${key} ${value}${ttl}`
})

const resultTitle = computed(() => {
  if (resultOp.value === 'SET') return '已写入缓存'
  if (resultOp.value === 'DEL') return 'Key 已删除'
  return result.value?.found ? '已读取缓存' : 'Key 不存在'
})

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
    resultOp.value = 'SET'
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
    resultOp.value = 'GET'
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
    resultOp.value = 'DEL'
    result.value = { found: false, key, deleted: true }
    await loadEntries()
    ElMessage.success('已删除')
  } catch (error) {
    ElMessage.error(errorText(error, '删除缓存失败'))
  }
}

function runOperation() {
  if (operation.value === 'GET') {
    load()
    return
  }
  if (operation.value === 'DEL') {
    if (!form.key) {
      formError.value = '请填写 Key'
      return
    }
    removeKey(form.key)
    return
  }
  save()
}

function readEntry(key) {
  operation.value = 'GET'
  form.key = key
  load()
}

function editEntry(row) {
  operation.value = 'SET'
  form.key = row.cacheKey
  form.value = row.value
  form.ttlSeconds = 0
  formError.value = ''
}

function prettyValue(value) {
  if (value === null || value === undefined) return ''
  try {
    return JSON.stringify(JSON.parse(value), null, 2)
  } catch (error) {
    return String(value)
  }
}

async function copyCommand() {
  try {
    await navigator.clipboard.writeText(commandPreview.value)
    ElMessage.success('命令已复制')
  } catch (error) {
    ElMessage.error('复制失败，请手动选择内容')
  }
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
  if (command === 'edit') editEntry(row)
  if (command === 'delete') removeKey(row.cacheKey)
}

function onTableCommand(command) {
  if (command === 'flush') flushAll()
}

function fillSample() {
  operation.value = 'SET'
  form.key = 'demo:key'
  form.value = 'hello-cache'
  form.ttlSeconds = 0
  formError.value = ''
}
</script>

<template>
  <div class="page">
    <PageHeader title="缓存 Mock" :subtitle="`模拟 Redis key/value 与 TTL · 当前环境 ${envLabel}`" />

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
      <section class="panel command-panel">
        <header class="panel-head">
          <div>
            <h3 class="panel-title">读写操作</h3>
            <p class="panel-hint">SET / GET / DEL 都只作用于当前环境</p>
          </div>
          <PtBadge tone="neutral">{{ entries.length }} keys</PtBadge>
        </header>

        <el-radio-group v-model="operation" size="small" class="op-switch">
          <el-radio-button label="SET">SET</el-radio-button>
          <el-radio-button label="GET">GET</el-radio-button>
          <el-radio-button label="DEL">DEL</el-radio-button>
        </el-radio-group>

        <el-form label-position="top" @submit.prevent>
          <el-form-item label="Key" required :error="formError">
            <el-input
              v-model="form.key"
              class="mono"
              placeholder="demo:key"
              @input="formError = ''"
              @keyup.enter="runOperation"
            />
          </el-form-item>
          <template v-if="operation === 'SET'">
            <el-form-item label="Value">
              <el-input v-model="form.value" type="textarea" :rows="4" class="mono" />
            </el-form-item>
            <el-form-item label="TTL(秒)">
              <el-input-number v-model="form.ttlSeconds" :min="0" :max="8640000" class="full-width" />
              <div class="field-hint">0 表示永不过期</div>
            </el-form-item>
          </template>
          <div v-else class="op-hint">
            <PtIcon :name="operation === 'GET' ? 'search' : 'alert'" :size="14" />
            <span v-if="operation === 'GET'">按 Key 读取当前环境的值，不存在的 Key 返回未找到。</span>
            <span v-else>删除当前环境的这个 Key，其他环境的同名 Key 不受影响。</span>
          </div>
        </el-form>

        <div class="command-preview">
          <div class="command-head">
            <span>即将执行</span>
            <button type="button" class="copy-command" @click="copyCommand">复制命令</button>
          </div>
          <pre class="command-code mono">{{ commandPreview }}</pre>
        </div>

        <div class="panel-actions">
          <el-button
            type="primary"
            :disabled="operation === 'SET' && isProduction"
            @click="runOperation"
          >
            {{ operation === 'SET' ? '执行 SET' : operation === 'GET' ? '执行 GET' : '执行 DEL' }}
          </el-button>
          <span class="action-hint muted">回车也可执行；生产环境只能读取</span>
        </div>

        <div v-if="result" class="result-card" :class="{ 'is-miss': resultOp === 'GET' && !result.found }">
          <div class="result-head">
            <PtBadge :tone="resultOp === 'GET' && !result.found ? 'warn' : 'ok'">{{ resultOp }}</PtBadge>
            <b>{{ resultTitle }}</b>
            <span class="mono muted">{{ result.key || form.key }}</span>
          </div>
          <pre v-if="resultOp === 'GET' && result.found" class="result-value mono">{{ prettyValue(result.value) }}</pre>
          <p v-else-if="resultOp === 'GET'" class="result-miss">
            Key 不存在或已过期。切到 SET 写入后立即 GET 可验证。
          </p>
          <div v-if="resultOp !== 'DEL'" class="result-meta">
            过期时间：{{ result.expireAt ? formatTime(result.expireAt) : '永不过期' }}
          </div>
        </div>
      </section>

      <section class="panel">
        <header class="panel-head">
          <div>
            <h3 class="panel-title">当前环境缓存</h3>
            <p class="panel-hint">同名 Key 可在不同环境保存不同值</p>
          </div>
          <PtBadge tone="neutral">共 {{ entries.length }} 个</PtBadge>
        </header>
        <TableToolbar dense>
          <template #left>
            <el-input v-model="keyword" placeholder="搜索 Key 或 Value" clearable class="filter-input" />
          </template>
          <template #right>
            <el-button @click="loadEntries">刷新</el-button>
            <el-dropdown trigger="click" @command="onTableCommand">
              <el-button>更多</el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item command="flush" :disabled="isProduction || !entries.length">
                    清空当前环境缓存
                  </el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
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
            <el-button type="primary" :disabled="isProduction" @click="fillSample">载入示例 Key</el-button>
          </template>
        </EmptyState>
        <template v-else>
          <el-table :data="filteredEntries" row-key="cacheKey">
            <el-table-column prop="cacheKey" label="Key" min-width="140" fixed="left">
              <template #default="{ row }"><span class="mono value-preview" :title="row.cacheKey">{{ row.cacheKey }}</span></template>
            </el-table-column>
            <el-table-column label="Value" min-width="110">
              <template #default="{ row }">
                <div class="value-preview" :title="row.value">{{ row.value }}</div>
              </template>
            </el-table-column>
            <el-table-column label="过期时间" width="150" show-overflow-tooltip>
              <template #default="{ row }">
                <span v-if="row.expireAt" class="mono">{{ formatTime(row.expireAt) }}</span>
                <StatusTag v-else status="info" label="永不过期" />
              </template>
            </el-table-column>
            <el-table-column label="操作" width="150" fixed="right">
              <template #default="{ row }">
                <el-button link type="primary" @click="readEntry(row.cacheKey)">读取</el-button>
                <el-button link type="primary" @click="editEntry(row)">载入</el-button>
                <el-dropdown trigger="click" @command="(command) => onEntryCommand(command, row)">
                  <el-button link>更多</el-button>
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item command="read">读取到左侧</el-dropdown-item>
                      <el-dropdown-item command="edit">载入并编辑</el-dropdown-item>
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
  grid-template-columns: 420px minmax(0, 1fr);
  gap: var(--pt-space-4);
  align-items: stretch;
}

.cache-grid > .panel {
  display: flex;
  flex-direction: column;
}

.cache-grid > .panel > .pt-empty,
.cache-grid > .panel > .ui-empty {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
}

@media (max-width: 1400px) {
  .cache-grid {
    grid-template-columns: 340px minmax(0, 1fr);
  }
}

@media (max-width: 1100px) {
  .cache-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

.panel {
  padding: var(--pt-space-4);
  background: var(--pt-panel);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
}

.panel-title {
  margin: 0 0 var(--pt-space-2);
  font-size: var(--pt-font-md);
  line-height: var(--pt-lh-md);
  font-weight: 600;
  color: var(--pt-text);
}

.panel-hint {
  margin: 0 0 var(--pt-space-3);
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-muted);
}

.panel-actions {
  display: flex;
  gap: var(--pt-space-2);
}

.entries-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--pt-space-2);
}

.full-width {
  width: 100%;
}

.field-hint {
  margin-top: var(--pt-space-1);
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-muted);
}

.result-block {
  margin-top: var(--pt-space-4);
}

.result-label {
  margin-bottom: var(--pt-space-1);
  font-size: var(--pt-font-xs);
  color: var(--pt-muted);
}

.filter-input {
  width: 220px;
}

.value-preview {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--pt-mono);
  font-size: var(--pt-font-xs);
  color: var(--pt-muted);
}

.panel-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--pt-space-3);
  margin-bottom: var(--pt-space-3);
}

.panel-head .panel-title {
  margin-bottom: 2px;
}

.panel-head .panel-hint {
  margin-bottom: 0;
}

.command-panel {
  position: sticky;
  top: 16px;
}

.op-switch {
  display: flex;
  width: 100%;
  margin-bottom: 14px;
}

.op-switch :deep(.el-radio-button) {
  flex: 1;
}

.op-switch :deep(.el-radio-button__inner) {
  width: 100%;
  font-family: var(--pt-mono);
  font-size: 11.5px;
  font-weight: 650;
  letter-spacing: 0.02em;
}

.op-hint {
  display: flex;
  align-items: flex-start;
  gap: 7px;
  margin: 0 0 14px;
  padding: 9px 10px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 7px;
  background: var(--pt-panel-2);
  font-size: 11px;
  line-height: 16px;
  color: var(--pt-muted);
}

.command-preview {
  margin-top: 2px;
  padding: 9px 11px;
  border: 1px solid var(--pt-code-line);
  border-radius: 8px;
  background: var(--pt-code-bg);
}

.command-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 6px;
  font-size: 10px;
  color: var(--pt-faint);
}

.copy-command {
  padding: 0;
  border: none;
  background: transparent;
  color: var(--pt-accent-text);
  font-size: 10.5px;
  cursor: pointer;
}

.copy-command:hover {
  text-decoration: underline;
}

.command-code {
  margin: 0;
  color: var(--pt-code-text);
  font-size: 11px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-all;
}

.action-hint {
  align-self: center;
  font-size: 10.5px;
}

.result-card {
  margin-top: 14px;
  padding: 11px 12px;
  border: 1px solid var(--pt-ok-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-ok-soft);
}

.result-card.is-miss {
  border-color: var(--pt-warn-line);
  background: var(--pt-warn-soft);
}

.result-head {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
  font-size: 11.5px;
  color: var(--pt-text);
}

.result-head .muted {
  font-size: 10.5px;
  word-break: break-all;
}

.result-value {
  margin: 8px 0 0;
  padding: 9px 10px;
  max-height: 180px;
  overflow: auto;
  border: 1px solid var(--pt-code-line);
  border-radius: 7px;
  background: var(--pt-code-bg);
  color: var(--pt-code-text);
  font-size: 10.5px;
  line-height: 1.65;
  white-space: pre-wrap;
  word-break: break-all;
}

.result-miss {
  margin: 7px 0 0;
  font-size: 11px;
  line-height: 16px;
  color: var(--pt-muted);
}

.result-meta {
  margin-top: 7px;
  font-size: 10.5px;
  color: var(--pt-muted);
}

.value-preview {
  display: block;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

@media (max-width: 1080px) {
  .command-panel {
    position: static;
  }
}
</style>
