<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage } from '../element'
import { listRecycle, purgeRecycleItem, restoreRecycleItem } from '../api/collaboration'
import { describeApiError } from '../api/client'
import { confirmAction } from '../utils/confirm'
import { useProjectStore } from '../store/project'
import { actorLabel } from '../utils/actor'
import PageHeader from '../components/ui/PageHeader.vue'
import PtBadge from '../components/ui/PtBadge.vue'
import PtIcon from '../components/ui/PtIcon.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'
import { useListSelection } from '../composables/useListSelection'

const store = useProjectStore()
const loading = ref(false)
const loadError = ref('')
const rows = ref([])
const restoring = ref(false)
const purging = ref(false)

const selection = useListSelection({
  items: rows,
  getId: (row) => row.id,
  param: 'id',
  fallback: true
})
const selected = computed(() => selection.selected.value)

watch(
  () => store.currentId,
  async (id) => {
    rows.value = []
    if (id) await load()
  },
  { immediate: true }
)

async function load() {
  if (!store.currentId) return
  loading.value = true
  loadError.value = ''
  try {
    const { data } = await listRecycle(store.currentId)
    rows.value = data || []
  } catch (error) {
    rows.value = []
    loadError.value = describeApiError(error, '回收站加载失败')
  } finally {
    loading.value = false
  }
}

async function restore(row) {
  if (!row || restoring.value || purging.value) return
  restoring.value = true
  try {
    const confirmed = await confirmAction(
      `恢复「${row.name}」？将按删除时的配置重新创建一条规则（新 ID，历史版本不恢复）。`,
      '恢复规则',
      { type: 'info' }
    )
    if (!confirmed) return
    try {
      const { data } = await restoreRecycleItem(store.currentId, row.id, { skipGlobalError: true })
      if (data.restoredAsDisabled) {
        ElMessage.warning(`已恢复「${data.name}」：${data.message}`)
      } else {
        ElMessage.success(`已恢复「${data.name}」`)
      }
      await load()
    } catch (error) {
      ElMessage.error(describeApiError(error, '恢复规则失败'))
    }
  } finally {
    restoring.value = false
  }
}

async function purge(row) {
  if (!row || restoring.value || purging.value) return
  purging.value = true
  try {
    const confirmed = await confirmAction(`彻底删除「${row.name}」？此操作不可撤销。`, '彻底删除', {
      type: 'warning',
      confirmButtonText: '彻底删除'
    })
    if (!confirmed) return
    try {
      await purgeRecycleItem(store.currentId, row.id, { skipGlobalError: true })
      ElMessage.success('已彻底删除')
      await load()
    } catch (error) {
      ElMessage.error(describeApiError(error, '彻底删除失败'))
    }
  } finally {
    purging.value = false
  }
}

function typeLabel(type) {
  return { HTTP_RULE: 'HTTP', METHOD_RULE: '方法', MQ_RULE: 'MQ' }[type] || type || '-'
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

function prettySnapshot(value) {
  if (!value) return ''
  try {
    return JSON.stringify(JSON.parse(value), null, 2)
  } catch (error) {
    return value
  }
}

async function copySnapshot() {
  const row = selected.value
  if (!row) return
  try {
    await navigator.clipboard.writeText(prettySnapshot(row.snapshot))
    ElMessage.success('规则快照已复制')
  } catch (error) {
    ElMessage.warning('复制失败，请手动选择文本')
  }
}

function handleKeydown(event) {
  selection.onKeydown(event)
}

function closeDetail() {
  selection.clear()
}
</script>

<template>
  <div class="page">
    <PageHeader
      title="回收站"
      subtitle="删除的规则保留 30 天，期间可按删除时配置恢复（生成新 ID，不恢复历史版本）。"
    >
      <template #actions>
        <el-button @click="load">刷新</el-button>
      </template>
    </PageHeader>

    <div class="data-panel recycle-note-panel">
      <div class="panel-toolbar recycle-note">
        <span class="recycle-note-dot" aria-hidden="true">i</span>
        <span>快照不包含账号、密码等敏感信息；恢复后相关配置按当前项目重新生效。</span>
      </div>
    </div>

    <div v-if="loadError" class="data-panel recycle-state">
      <ErrorState title="回收站加载失败" :message="loadError" @retry="load" />
    </div>
    <div v-else-if="loading && !rows.length" class="data-panel recycle-state">
      <LoadingSkeleton :rows="5" />
    </div>
    <div v-else-if="!rows.length" class="data-panel recycle-state">
      <EmptyState
        plain
        title="回收站是空的"
        description="删除的规则会在这里保留 30 天，期间可以恢复或彻底删除。"
        icon="box"
      />
    </div>

    <div
      v-else
      class="md-layout recycle-layout"
      :class="{ 'has-selection': Boolean(selected) }"
      @keydown="handleKeydown"
    >
      <aside class="md-list-panel">
        <div class="md-list-head">
          <div class="md-list-title">
            <span>已删除规则</span>
            <small>{{ rows.length }} 条</small>
          </div>
        </div>
        <div class="md-list-scroll" v-loading="loading">
          <div
            v-for="row in rows"
            :key="row.id"
            class="md-item recycle-item"
            :class="{ 'is-active': selected?.id === row.id }"
            role="button"
            tabindex="0"
            @click="selection.select(row)"
            @keydown.enter.self="selection.select(row)"
          >
            <div class="md-item-main">
              <div class="md-item-title"><span>{{ row.name }}</span></div>
              <div class="md-item-meta">
                <span>{{ typeLabel(row.type) }}</span>
                <span>·</span>
                <span>{{ row.environmentCode || '项目级' }}</span>
                <span>·</span>
                <span>{{ actorLabel(row.deletedBy) }}</span>
              </div>
              <div class="recycle-item-time mono">{{ formatTime(row.deletedAt) }}</div>
            </div>
            <div class="md-item-flags recycle-item-flags">
              <PtBadge :tone="row.remainingDays <= 3 ? 'danger' : 'neutral'">{{ row.remainingDays }} 天</PtBadge>
              <PtBadge :tone="row.source === 'ANNOTATION' ? 'warn' : 'neutral'">
                {{ row.source === 'ANNOTATION' ? '注解' : '手工' }}
              </PtBadge>
            </div>
          </div>
        </div>
        <div class="md-list-foot">
          <div class="md-kbd-hint">
            <kbd>↑</kbd><kbd>↓</kbd> 切换记录
            <span class="muted">·</span>
            <kbd>Esc</kbd> 取消选中
          </div>
        </div>
      </aside>

      <section class="md-detail-panel recycle-detail">
        <button type="button" class="md-detail-close" aria-label="关闭详情" @click="closeDetail">
          <PtIcon name="x" :size="16" />
        </button>
        <template v-if="selected">
          <div class="md-detail-head">
            <div>
              <div class="md-detail-title">{{ selected.name }}</div>
              <div class="recycle-detail-sub">
                <span class="pt-badge pt-badge--neutral">{{ typeLabel(selected.type) }}</span>
                <span class="mono">{{ selected.environmentCode || '项目级' }}</span>
                <span>剩余 {{ selected.remainingDays }} 天</span>
              </div>
            </div>
            <div class="md-detail-actions">
              <el-button size="small" @click="copySnapshot">复制快照</el-button>
              <el-button
                size="small"
                type="primary"
                :loading="restoring"
                :disabled="restoring || purging"
                @click="restore(selected)"
              >恢复</el-button>
              <el-button
                size="small"
                type="danger"
                plain
                :loading="purging"
                :disabled="restoring || purging"
                @click="purge(selected)"
              >彻底删除</el-button>
            </div>
          </div>
          <div class="md-detail-body">
            <section class="md-section">
              <h4>删除信息</h4>
              <dl class="md-fields">
                <div class="md-field">
                  <dt>删除人</dt>
                  <dd>{{ actorLabel(selected.deletedBy) }}</dd>
                </div>
                <div class="md-field">
                  <dt>删除时间</dt>
                  <dd>{{ formatTime(selected.deletedAt) }}</dd>
                </div>
                <div class="md-field">
                  <dt>到期时间</dt>
                  <dd>{{ formatTime(selected.expiresAt) }}</dd>
                </div>
                <div class="md-field">
                  <dt>原规则 ID</dt>
                  <dd class="mono">#{{ selected.resourceId || '-' }}</dd>
                </div>
                <div class="md-field">
                  <dt>规则来源</dt>
                  <dd>{{ selected.source === 'ANNOTATION' ? '注解' : '手工创建' }}</dd>
                </div>
                <div class="md-field">
                  <dt>环境</dt>
                  <dd>{{ selected.environmentCode || '项目级' }}</dd>
                </div>
                <div v-if="selected.annotationKey" class="md-field is-wide">
                  <dt>注解 Key</dt>
                  <dd class="mono">{{ selected.annotationKey }}</dd>
                </div>
                <div v-if="selected.agentId" class="md-field is-wide">
                  <dt>探针</dt>
                  <dd class="mono">{{ selected.agentId }}</dd>
                </div>
              </dl>
            </section>
            <section class="md-section">
              <h4>规则快照</h4>
              <p class="recycle-warning">恢复会按此快照创建一条新 ID 的规则，不会恢复历史版本；已过期规则恢复后默认停用。</p>
              <pre class="md-json">{{ prettySnapshot(selected.snapshot) }}</pre>
            </section>
          </div>
        </template>
        <div v-else class="md-empty">
          <div class="md-empty-icon"><PtIcon name="box" :size="20" /></div>
          <h3>选择一条已删除规则</h3>
          <p>点左侧任意记录即可在右侧查看删除快照，并直接恢复或彻底删除。</p>
          <div class="md-empty-actions">
            <el-button :disabled="!rows.length" @click="selection.resume()">回到默认选中</el-button>
          </div>
          <div class="md-kbd-hint">
            <kbd>↑</kbd><kbd>↓</kbd> 切换记录
            <span class="muted">·</span>
            <kbd>Esc</kbd> 取消选中
          </div>
        </div>
      </section>

      <div v-if="selected" class="md-scrim" @click="closeDetail" />
    </div>
  </div>
</template>

<style scoped>
.recycle-note {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-muted);
}

.recycle-note-dot {
  width: 16px;
  height: 16px;
  flex: none;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 50%;
  background: var(--pt-accent-soft);
  color: var(--pt-accent-text);
  font-size: 10px;
  font-weight: 700;
  font-style: normal;
}

.time-cell {
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.row-actions {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  white-space: nowrap;
}

.recycle-note-panel {
  margin-bottom: 12px;
}

.recycle-note-panel > .panel-toolbar {
  border-bottom: none;
}

.recycle-state {
  margin-bottom: 12px;
}

.recycle-state > .panel-body {
  padding: 14px;
}

.recycle-layout {
  margin-top: 0;
}

.recycle-item {
  align-items: flex-start;
}

.recycle-item-time {
  margin-top: 3px;
  font-size: 10.5px;
  line-height: 16px;
  color: var(--pt-faint);
}

.recycle-item-flags {
  flex-direction: column;
  align-items: flex-end;
  gap: 4px;
}

.recycle-detail-sub {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: 6px;
  font-size: 11px;
  color: var(--pt-muted);
}

.recycle-warning {
  margin: 0 0 10px;
  padding: 8px 10px;
  border: 1px solid var(--pt-warn-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-warn-soft);
  font-size: 11px;
  line-height: 1.6;
  color: var(--pt-warn);
}

@media (max-width: 1100px) {
  .md-detail-panel.is-editor {
    border: none;
    border-radius: 0;
  }
}
</style>
