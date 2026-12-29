<script setup>
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { onBeforeRouteLeave, useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from '../element'
import { useProjectStore } from '../store/project'
import { deleteCache, flushCache, getCache, listCache, setCache } from '../api/cache'
import { useListSelection } from '../composables/useListSelection'
import { useJsonFormat } from '../composables/useJsonFormat'
import PageHeader from '../components/ui/PageHeader.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'
import StatusTag from '../components/ui/StatusTag.vue'
import PtBadge from '../components/ui/PtBadge.vue'
import ProductionMockAlert from '../components/ui/ProductionMockAlert.vue'
import PtIcon from '../components/ui/PtIcon.vue'
import { formatDateTime } from '../utils/time'
import { confirmAction } from '../utils/confirm'
import {
  backfillTtlSeconds,
  cacheFilterHidesDirtyEntry,
  filterCacheEntries
} from '../utils/cacheEntry'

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
const keywordInput = ref('')
const formError = ref('')
const valueError = ref('')
const opError = ref('')
const operation = ref('SET')
const resultOp = ref('SET')
const form = reactive({ key: '', value: '', ttlSeconds: 0 })

// 日志重放行「到缓存工作台看这个 key」深链：?key= 直接落进搜索框（挂载即生效，此时无脏草稿）。
const route = useRoute()
const seededKey = typeof route.query.key === 'string' ? route.query.key.trim() : ''
if (seededKey) {
  keyword.value = seededKey
  keywordInput.value = seededKey
}

const jsonFormat = useJsonFormat()
const valueJson = jsonFormat.bind(
  () => form.value,
  (text) => { form.value = text },
  'Value'
)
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

const filteredEntries = computed(() => filterCacheEntries(entries.value, keyword.value))
// Absolute expiry of the entry loaded into the form, so the editor can show it
// and warn before a TTL change turns an expiring key into a permanent one.
const entryExpireAt = ref(null)

const creating = ref(false)
const saving = ref(false)
const deletingKey = ref(false)
const flushing = ref(false)
const writeBusy = computed(() => saving.value || deletingKey.value || flushing.value)
const operationLoading = computed(() => {
  if (operation.value === 'SET') return saving.value
  if (operation.value === 'DEL') return deletingKey.value
  return false
})
const selection = useListSelection({
  items: filteredEntries,
  getId: (row) => row.cacheKey,
  param: 'key',
  fallback: false,
  onSelect: (row) => loadEntry(row),
  onClear: () => {
    if (!creating.value) resetEditor()
  }
})
const selectedEntry = computed(() => selection.selected.value)
const detailOpen = computed(() => Boolean(selectedEntry.value) || creating.value)

// Cache edits are plain form fields, so track a baseline to match the dirty
// guard used by the rule/template editors when closing the drawer or switching.
const cacheBaseline = ref('')
function cacheSnapshot() {
  return JSON.stringify({ key: form.key, value: form.value, ttlSeconds: form.ttlSeconds })
}
function markCacheClean() {
  cacheBaseline.value = cacheSnapshot()
}
const cacheDirty = computed(() =>
  detailOpen.value && cacheBaseline.value !== '' && cacheSnapshot() !== cacheBaseline.value
)

function handleBeforeUnload(event) {
  if (!cacheDirty.value) return
  event.preventDefault()
  event.returnValue = ''
}

if (typeof window !== 'undefined') {
  window.addEventListener('beforeunload', handleBeforeUnload)
}

onBeforeRouteLeave(async () => {
  if (!cacheDirty.value) return true
  return confirmDiscard('当前缓存 Key 的修改尚未保存，离开后会丢弃。')
})

onBeforeUnmount(() => {
  if (typeof window !== 'undefined') {
    window.removeEventListener('beforeunload', handleBeforeUnload)
  }
})

watch(
  () => [store.currentId, store.currentEnvironmentId],
  async ([id]) => {
    entries.value = []
    result.value = null
    creating.value = false
    if (id) {
      await loadEntries()
    }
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
  if (writeBusy.value) return
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止写入 Mock 缓存')
    return
  }
  formError.value = ''
  valueError.value = ''
  opError.value = ''
  if (!form.key) {
    formError.value = '请填写 Key'
    return
  }
  if (form.value === '') {
    valueError.value = '请填写 Value'
    ElMessage.warning('请填写 Value')
    return
  }
  const ttlSeconds = Number(form.ttlSeconds) > 0 ? Number(form.ttlSeconds) : 0
  saving.value = true
  try {
    if (entryExpireAt.value && ttlSeconds === 0) {
      const confirmed = await confirmAction(
        `该 Key 当前有过期时间（${formatDateTime(entryExpireAt.value)}），TTL=0 会改为永不过期。`,
        '改为永不过期',
        { type: 'warning', confirmButtonText: '改为永不过期', cancelButtonText: '继续编辑' }
      )
      if (!confirmed) return
    }
    try {
      const { data } = await setCache(
        store.currentId,
        { key: form.key, value: form.value, ttlSeconds },
        environmentCode.value
      )
      resultOp.value = 'SET'
      result.value = { found: true, key: data.cacheKey, value: data.value, expireAt: data.expireAt }
      creating.value = false
      await loadEntries()
      const row = entries.value.find((item) => item.cacheKey === data.cacheKey)
      if (row) selection.select(row)
      entryExpireAt.value = row?.expireAt || data.expireAt || null
      markCacheClean()
      ElMessage.success('已写入缓存')
    } catch (error) {
      opError.value = errorText(error, '写入缓存失败')
      ElMessage.error(opError.value)
    }
  } finally {
    saving.value = false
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
  if (!key || writeBusy.value) return
  deletingKey.value = true
  try {
    const confirmed = await confirmAction(`确定删除缓存 Key「${key}」吗？`, '删除缓存', { type: 'warning' })
    if (!confirmed) return
    try {
      await deleteCache(store.currentId, key, environmentCode.value)
      resultOp.value = 'DEL'
      result.value = { found: false, key, deleted: true }
      if (selectedEntry.value?.cacheKey === key) {
        resetEditor()
        selection.clear()
      }
      await loadEntries()
      ElMessage.success('已删除')
    } catch (error) {
      ElMessage.error(errorText(error, '删除缓存失败'))
    }
  } finally {
    deletingKey.value = false
  }
}

function runOperation() {
  if (writeBusy.value) return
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

function loadEntry(row) {
  creating.value = false
  operation.value = 'SET'
  result.value = null
  form.key = row.cacheKey
  form.value = row.value
  form.ttlSeconds = backfillTtlSeconds(row.expireAt)
  entryExpireAt.value = row.expireAt || null
  formError.value = ''
  markCacheClean()
}

function resetEditor() {
  operation.value = 'SET'
  result.value = null
  form.key = ''
  form.value = ''
  form.ttlSeconds = 0
  entryExpireAt.value = null
  formError.value = ''
  markCacheClean()
}

let confirmingDiscard = false

async function confirmDiscard(message, confirmButtonText = '放弃修改') {
  if (confirmingDiscard) return false
  confirmingDiscard = true
  try {
    await ElMessageBox.confirm(message, '放弃修改', {
      type: 'warning',
      confirmButtonText,
      cancelButtonText: '继续编辑'
    })
    return true
  } catch (error) {
    return false
  } finally {
    confirmingDiscard = false
  }
}

async function handleKeywordChange(nextValue) {
  const next = nextValue ?? ''
  keywordInput.value = next
  if (next === keyword.value) return
  if (cacheFilterHidesDirtyEntry({
    entry: selectedEntry.value,
    dirty: cacheDirty.value,
    nextKeyword: next
  })) {
    if (!(await confirmDiscard('当前 Key 的修改尚未保存，修改搜索条件隐藏后将丢弃。', '放弃并搜索'))) return
    // Discard the draft explicitly, especially when the next filter matches
    // nothing and the selection fallback will not run to replace the editor.
    if (!filterCacheEntries(entries.value, next).length) {
      selection.clear({ history: 'replace' })
      resetEditor()
    }
  }
  keyword.value = next
}

async function chooseEntry(row) {
  if (!row || selection.selectedId.value === row.cacheKey) return
  if (cacheDirty.value && !(await confirmDiscard('当前 Key 的修改尚未保存，切换后会丢弃。'))) return
  selection.select(row)
}

async function startCreate() {
  if (cacheDirty.value && !(await confirmDiscard('当前 Key 的修改尚未保存，新建会丢弃。'))) return false
  selection.clear()
  creating.value = true
  resetEditor()
  return true
}

async function closeDetail() {
  if (cacheDirty.value && !(await confirmDiscard('当前缓存 Key 的修改尚未保存，关闭后会丢弃。'))) return
  selection.clear()
  creating.value = false
  resetEditor()
}

function readEntry(key) {
  selection.select({ cacheKey: key })
  operation.value = 'GET'
  form.key = key
  load()
  markCacheClean()
}

function editEntry(row) {
  selection.select(row)
  loadEntry(row)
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
  if (writeBusy.value) return
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止操作 Mock 缓存')
    return
  }
  flushing.value = true
  try {
    const confirmed = await confirmAction(
      `将清空环境「${envLabel.value}」的全部缓存，当前列表共 ${entries.value.length} 个 Key；其他环境不受影响，此操作不可恢复。`,
      '清空缓存',
      { type: 'warning', confirmButtonText: '清空当前环境缓存', cancelButtonText: '取消' }
    )
    if (!confirmed) return
    try {
      const { data } = await flushCache(store.currentId, environmentCode.value)
      resetEditor()
      selection.clear()
      creating.value = false
      await loadEntries()
      ElMessage.success(`已清空 ${data.deleted} 个 Key（${envLabel.value}）`)
    } catch (error) {
      ElMessage.error(errorText(error, '清空缓存失败'))
    }
  } finally {
    flushing.value = false
  }
}

function formatTime(value) {
  return value ? formatDateTime(value) : '永不过期'
}

function onEntryCommand(command, row) {
  if (command === 'read') readEntry(row.cacheKey)
  if (command === 'edit') editEntry(row)
  if (command === 'delete') removeKey(row.cacheKey)
}

function onTableCommand(command) {
  if (command === 'flush') flushAll()
}

async function fillSample() {
  if (!creating.value && !(await startCreate())) return
  operation.value = 'SET'
  form.key = 'demo:key'
  form.value = 'hello-cache'
  form.ttlSeconds = 0
  formError.value = ''
}

function handleKeydown(event) {
  if (event.key === 'Escape' && detailOpen.value) {
    event.preventDefault()
    closeDetail()
    return
  }
  selection.onKeydown(event)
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

    <div
      v-else
      class="md-layout cache-layout"
      :class="{ 'has-selection': detailOpen }"
      @keydown="handleKeydown"
    >
      <aside class="md-list-panel">
        <div class="md-list-head">
          <div class="md-list-title">
            <span>缓存 Key</span>
            <small>{{ entries.length }} 个</small>
          </div>
          <el-input
            :model-value="keywordInput"
            placeholder="搜索 Key 或 Value"
            clearable
            size="small"
            class="md-list-search"
            @update:model-value="handleKeywordChange"
          />
          <div class="cache-list-actions">
            <el-button size="small" :disabled="isProduction || writeBusy" @click="startCreate">新建 Key</el-button>
            <el-button size="small" @click="loadEntries">刷新</el-button>
          </div>
        </div>

        <div class="md-list-scroll">
          <ErrorState v-if="loadError" title="缓存加载失败" :message="loadError" @retry="loadEntries" />
          <LoadingSkeleton v-else-if="loading && !entries.length" :rows="5" />
          <EmptyState
            v-else-if="!entries.length"
            plain
            title="当前环境还没有缓存"
            description="新建一个 Key，或从其他环境复制数据后写入。"
          >
            <template #actions>
              <el-button size="small" type="primary" :disabled="isProduction" @click="fillSample">载入示例 Key</el-button>
            </template>
          </EmptyState>
          <template v-else>
            <button
              v-for="row in filteredEntries"
              :key="row.cacheKey"
              type="button"
              class="md-item cache-item"
              :class="{ 'is-active': selection.selectedId.value === row.cacheKey }"
              :title="`${row.cacheKey} = ${row.value}`"
              @click="chooseEntry(row)"
            >
              <span class="md-item-main">
                <span class="md-item-title">
                  <span class="mono cache-key">{{ row.cacheKey }}</span>
                </span>
                <span class="md-item-meta">
                  <span class="cache-value-preview">{{ row.value }}</span>
                </span>
              </span>
              <span class="md-item-flags">
                <span v-if="row.expireAt" class="cache-ttl">{{ formatTime(row.expireAt) }}</span>
                <StatusTag v-else status="info" label="永久" />
              </span>
            </button>
          </template>
        </div>

        <div class="md-list-foot cache-list-foot">
          <span class="muted">{{ filteredEntries.length }} / {{ entries.length }} 个 Key</span>
          <el-button
            size="small"
            text
            type="danger"
            :loading="flushing"
            :disabled="isProduction || !entries.length || writeBusy"
            @click="flushAll"
          >清空当前环境</el-button>
        </div>
      </aside>

      <button type="button" class="md-scrim" aria-label="关闭详情" @click="closeDetail" />

      <section v-if="detailOpen" class="md-detail-panel">
        <button type="button" class="md-detail-close" aria-label="关闭详情" @click="closeDetail">
          <PtIcon name="x" :size="16" />
        </button>

        <div class="cache-editor">
          <header class="md-detail-head">
            <div class="md-detail-title">
              <div class="md-tag-row">
                <PtBadge tone="neutral">{{ creating ? 'NEW' : 'KEY' }}</PtBadge>
                <span class="mono">{{ environmentCode || '项目级' }}</span>
              </div>
              <h2 class="mono cache-detail-title">{{ creating ? '新建缓存 Key' : (selectedEntry?.cacheKey || form.key) }}</h2>
              <p>{{ creating ? '写入只作用于当前环境，同名 Key 可在不同环境保存不同值。' : '左侧选中即载入，下方可直接改值；GET / DEL 会立即请求后端。' }}</p>
            </div>
          </header>

          <div class="md-detail-actions cache-detail-actions">
            <el-button size="small" :disabled="!form.key" @click="readEntry(form.key)">读取当前值</el-button>
            <el-button size="small" :disabled="!form.key || isProduction" @click="copyCommand">复制命令</el-button>
            <el-button
              v-if="!creating && form.key"
              size="small"
              type="danger"
              plain
              :loading="deletingKey"
              :disabled="writeBusy"
              @click="removeKey(form.key)"
            >删除 Key</el-button>
          </div>

          <div class="cache-editor-body">
            <el-radio-group v-model="operation" size="small" class="op-switch" :disabled="writeBusy">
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
                <el-form-item label="Value" required :error="valueError">
                  <div class="json-format-tools">
                    <el-button
                      size="small"
                      link
                      title="格式化为 2 空格缩进；失焦或粘贴时也会自动格式化"
                      @mousedown.prevent
                      @click="valueJson.format"
                    >格式化</el-button>
                  </div>
                  <el-input
                    v-model="form.value"
                    type="textarea"
                    :rows="5"
                    class="mono"
                    @input="valueError = ''"
                    @blur="valueJson.onBlur"
                    @paste="valueJson.onPaste"
                  />
                </el-form-item>
                <el-form-item label="TTL(秒)">
                  <el-input-number v-model="form.ttlSeconds" :min="0" :max="8640000" class="full-width" />
                  <div v-if="entryExpireAt" class="field-hint">
                    当前过期时间：{{ formatDateTime(entryExpireAt) }}（已回填剩余 TTL；改为 0 才会永不过期）
                  </div>
                  <div v-else class="field-hint">0 表示永不过期</div>
                </el-form-item>
              </template>
              <div v-else class="op-hint">
                <PtIcon :name="operation === 'GET' ? 'search' : 'alert'" :size="14" />
                <span v-if="operation === 'GET'">按 Key 读取当前环境的值，不存在的 Key 返回未找到。</span>
                <span v-else>删除当前环境的这个 Key，其他环境的同名 Key 不受影响。</span>
              </div>
            </el-form>

            <el-alert
              v-if="opError"
              class="cache-op-error"
              type="error"
              show-icon
              :closable="true"
              title="操作没有完成"
              :description="opError"
              @close="opError = ''"
            />

            <div class="command-preview">
              <div class="command-head">
                <span>即将执行</span>
                <button type="button" class="copy-command" @click="copyCommand">复制命令</button>
              </div>
              <pre class="command-code mono">{{ commandPreview }}</pre>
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
          </div>

          <footer class="cache-editor-footer">
            <span class="muted">{{ isProduction ? '生产环境只能读取' : '回车也可执行' }}</span>
            <div class="md-detail-footer-actions">
              <el-button @click="creating ? resetEditor() : loadEntry(selectedEntry)">重置</el-button>
              <el-button
                type="primary"
                :loading="operationLoading"
                :disabled="writeBusy || (operation === 'SET' && isProduction)"
                @click="runOperation"
              >
                {{ operation === 'SET' ? '执行 SET' : operation === 'GET' ? '执行 GET' : '执行 DEL' }}
              </el-button>
            </div>
          </footer>
        </div>
      </section>

      <section v-else class="md-detail-panel">
        <div class="md-empty">
          <div class="md-empty-icon"><PtIcon name="box" :size="20" /></div>
          <h3>选择一个缓存 Key</h3>
          <p>左侧选中 Key 后会载入右侧编辑区，可以读取、改写、设置 TTL 或删除；也可以新建一个 Key。</p>
          <div class="md-empty-actions">
            <el-button :disabled="isProduction" @click="startCreate">新建 Key</el-button>
          </div>
          <div class="md-kbd-hint"><kbd>↑</kbd><kbd>↓</kbd> 切换 Key · <kbd>Esc</kbd> 取消选中</div>
        </div>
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

.cache-op-error {
  margin-bottom: var(--pt-space-3);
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

<style scoped>
.cache-list-actions {
  display: flex;
  gap: var(--pt-space-2);
  margin-top: var(--pt-space-2);
}

.cache-layout {
  grid-template-columns: clamp(400px, 30vw, 480px) minmax(0, 1fr);
}

.cache-item {
  align-items: center;
  gap: 8px;
  height: 32px;
  padding: 0 8px;
  overflow: hidden;
}

.cache-item .md-item-main {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.cache-item .md-item-title {
  flex: 0 1 auto;
  max-width: 48%;
  display: block;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.cache-item .md-item-meta {
  flex: 1 1 60px;
  display: block;
  min-width: 0;
  margin-top: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.cache-list-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-2);
  font-size: 11px;
}

.cache-key {
  font-size: 12px;
  color: var(--pt-text);
}

.cache-value-preview {
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--pt-mono);
  font-size: 11px;
  color: var(--pt-faint);
}

.cache-ttl {
  font-size: 10px;
  color: var(--pt-faint);
  white-space: nowrap;
}

.cache-editor {
  display: flex;
  flex-direction: column;
  min-height: 0;
}

.cache-detail-title {
  font-size: 17px;
  overflow-wrap: anywhere;
}

.cache-detail-actions {
  padding: 10px var(--pt-space-5);
  border-bottom: 1px solid var(--pt-line-soft);
  background: var(--pt-panel);
}

.cache-editor-body {
  padding: var(--pt-space-4) var(--pt-space-5);
}

.cache-editor-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-3);
  padding: 11px var(--pt-space-5);
  border-top: 1px solid var(--pt-line-soft);
  background: var(--pt-panel);
}

@media (max-width: 1100px) {
  .cache-editor {
    height: 100dvh;
  }

  .cache-editor-body {
    flex: 1;
    overflow: auto;
    padding-bottom: 24px;
  }
}

@media (max-width: 760px) {
  .cache-detail-actions,
  .cache-editor-body,
  .cache-editor-footer {
    padding-left: var(--pt-space-4);
    padding-right: var(--pt-space-4);
  }
}
</style>
