<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from '../element'
import { useProjectStore } from '../store/project'
import { disableRule, emergencyRestore, emergencyStop, enableRule, getActiveRules } from '../api/collaboration'
import { describeApiError } from '../api/client'
import { remainingText } from '../utils/expiry'
import { actorLabel } from '../utils/actor'
import PageHeader from '../components/ui/PageHeader.vue'
import PtBadge from '../components/ui/PtBadge.vue'
import PtIcon from '../components/ui/PtIcon.vue'
import TableToolbar from '../components/ui/TableToolbar.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'
import StatusTag from '../components/ui/StatusTag.vue'
import ProductionMockAlert from '../components/ui/ProductionMockAlert.vue'

const store = useProjectStore()
const route = useRoute()
const router = useRouter()
const loading = ref(false)
const loadError = ref('')
const stopping = ref(false)
const restoring = ref(false)
const payload = ref({
  rules: [], activeCount: 0, notMineCount: 0, expiringSoonCount: 0, lastEmergencyStop: null
})
const renewVisible = ref(false)
const renewTarget = ref(null)
const renewMode = ref('1h')
const envActionsVisible = ref(false)
const extraColumns = reactive({ updatedAt: false, lastHit: false })

const rules = computed(() => payload.value.rules || [])
const isProduction = computed(() => store.isProduction)
const envLabel = computed(() =>
  store.currentEnvironment
    ? `${store.currentEnvironment.name} (${store.currentEnvironment.code})`
    : '默认环境'
)

const restoreHint = computed(() => {
  const last = payload.value.lastEmergencyStop
  if (!last) return ''
  if (last.restoreableCount) {
    return '只恢复最近一次应急全停停用的规则；已过期、已删除或手动启用的规则不会恢复'
  }
  if (last.tracked === false) {
    return '这次全停是升级前的历史记录，未保存规则明细，无法批量解除；请在列表中手动启用。之后发起的全停可正常解除。'
  }
  return '本次全停停用的规则已恢复、被删除或已过期，暂无可解除项'
})

watch(
  () => [store.currentId, store.currentEnvironmentId],
  async ([id]) => {
    payload.value = {
      rules: [], activeCount: 0, notMineCount: 0, expiringSoonCount: 0, lastEmergencyStop: null
    }
    if (id) await load()
  },
  { immediate: true }
)

async function load() {
  if (!store.currentId) return
  loading.value = true
  loadError.value = ''
  try {
    const { data } = await getActiveRules(store.currentId, store.currentEnvironmentCode || undefined)
    payload.value = data
  } catch (error) {
    // Do not leave stale counts on screen: a failed load is not "0 active rules",
    // and the header must not offer emergency-stop against data we could not read.
    payload.value = {
      rules: [], activeCount: 0, notMineCount: 0, expiringSoonCount: 0, lastEmergencyStop: null
    }
    loadError.value = describeApiError(error, '生效中的 Mock 加载失败')
  } finally {
    loading.value = false
  }
}

function sectionPath(section) {
  return route.meta.scoped
    ? `/p/${route.params.projectCode}/e/${route.params.envCode}/${section}`
    : `/${section}`
}

function editRule(rule) {
  const section = rule.type === 'METHOD' ? 'method-rules' : 'http-rules'
  router.push({ path: sectionPath(section), query: { editRuleId: rule.ruleId, returnTo: route.fullPath } })
}

function openRenew(rule) {
  renewTarget.value = rule
  renewMode.value = '1h'
  renewVisible.value = true
}

function onRowCommand(command, rule) {
  if (command === 'renew') openRenew(rule)
  if (command === 'stop') stopRule(rule)
}

async function submitRenew() {
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止启用 Mock 规则')
    return
  }
  if (!renewTarget.value) return
  const rule = renewTarget.value
  const permanent = renewMode.value === 'permanent'
  const minutes = renewMode.value === '1h' ? 60 : renewMode.value === '1d' ? 1440 : 10080
  await enableRule(store.currentId, rule.type, rule.ruleId, { minutes, permanent })
  renewVisible.value = false
  ElMessage.success(permanent ? '已设为永久有效' : '有效期已延长')
  await load()
}

async function stopRule(rule) {
  await ElMessageBox.confirm(
    `停用「${rule.name}」？HTTP 规则停用后请求返回 404 NO_RULE，不会回落真实接口。`,
    '停用规则',
    { type: 'warning' }
  )
  await disableRule(store.currentId, rule.type, rule.ruleId, '从生效面板停用')
  ElMessage.success('已停用')
  await load()
}

async function stopAll() {
  const count = payload.value.activeCount
  if (!count) return
  await ElMessageBox.confirm(
    `将停用当前环境下 ${count} 条生效中的 Mock（含他人创建）。停用不会删除规则，可在列表中重新启用。`,
    '环境应急全停',
    { type: 'warning', confirmButtonText: '确认全停' }
  )
  envActionsVisible.value = false
  stopping.value = true
  try {
    const { data } = await emergencyStop(store.currentId, store.currentEnvironmentCode || undefined)
    ElMessage.success(`已停用 ${data.totalDisabled} 条 Mock，活动流已记录`)
    await load()
  } finally {
    stopping.value = false
  }
}

async function restoreAll() {
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止启用 Mock 规则')
    return
  }
  const count = payload.value.lastEmergencyStop?.restoreableCount
  if (!count) return
  await ElMessageBox.confirm(
    `将恢复本次应急全停停用的 ${count} 条 Mock。已过期、已删除或已手动启用的规则不会恢复，未停用的规则保持不动。`,
    '解除应急全停',
    { type: 'warning', confirmButtonText: '确认恢复' }
  )
  envActionsVisible.value = false
  restoring.value = true
  try {
    const { data } = await emergencyRestore(store.currentId, store.currentEnvironmentCode || undefined)
    ElMessage.success(data.totalRestored
      ? `已恢复 ${data.totalRestored} 条 Mock，活动流已记录`
      : '没有可恢复的规则（可能已过期或被删除）')
    await load()
  } finally {
    restoring.value = false
  }
}

function formatTime(value) {
  return value ? new Date(value).toLocaleString() : '-'
}

function typeBadgeClass(type) {
  return type === 'METHOD' ? 'pt-badge--purple' : 'pt-badge--accent'
}

function rowClass({ row }) {
  return row.expiringSoon ? 'row-expiring' : ''
}

function ownerInitial(owner) {
  return actorLabel(owner).slice(0, 1).toUpperCase()
}
</script>

<template>
  <div class="page">
    <PageHeader
      title="生效中的 Mock"
      :subtitle="loadError
        ? `${envLabel} · 列表加载失败（不代表没有生效规则）`
        : `${envLabel} · 共 ${payload.activeCount} 条生效${payload.notMineCount ? `，其中 ${payload.notMineCount} 条不是你创建的` : ''}`"
    >
      <template #actions>
        <el-button @click="load">刷新</el-button>
        <el-popover
          v-model:visible="envActionsVisible"
          placement="bottom-end"
          :width="300"
          trigger="click"
        >
          <template #reference>
            <el-button>环境操作</el-button>
          </template>
          <div class="env-actions">
            <div class="env-actions-title">环境级批量操作</div>
            <p class="env-actions-desc">
              影响当前环境下的全部规则，操作会记录到活动流。
            </p>
            <el-button
              v-if="payload.lastEmergencyStop"
              type="warning"
              plain
              class="env-action-btn"
              :loading="restoring"
              :disabled="!payload.lastEmergencyStop.restoreableCount || isProduction"
              @click="restoreAll"
            >
              解除全停（{{ payload.lastEmergencyStop.restoreableCount }}）
            </el-button>
            <p v-if="restoreHint" class="env-actions-hint">{{ restoreHint }}</p>
            <el-button
              type="danger"
              plain
              class="env-action-btn"
              :loading="stopping"
              :disabled="!payload.activeCount"
              @click="stopAll"
            >
              环境应急全停（{{ payload.activeCount }}）
            </el-button>
            <p class="env-actions-hint">
              应急全停不会删除规则，确认面板停止后可在列表中逐条启用。
            </p>
          </div>
        </el-popover>
      </template>
    </PageHeader>

    <ProductionMockAlert :environment="store.currentEnvironment" />

    <div v-if="payload.expiringSoonCount" class="notice">
      <StatusTag status="danger" :label="`${payload.expiringSoonCount} 条规则将在 10 分钟内到期`" />
      <span class="muted">请及时续期，避免调用回落到真实接口或真实方法。</span>
    </div>

    <EmptyState
      v-if="!store.currentId"
      title="还没有可用的项目"
      description="生效中的 Mock 归属项目与环境，先创建或加入一个项目。"
    >
      <template #actions>
        <el-button type="primary" @click="$router.push('/projects')">前往项目与成员</el-button>
      </template>
    </EmptyState>

    <div v-else class="data-panel">
      <div class="panel-toolbar">
        <TableToolbar dense>
          <template #left>
            <span class="muted">HTTP 与方法规则共用有效期策略，按剩余时间排序。</span>
          </template>
          <template #right>
            <el-popover placement="bottom-end" :width="180" trigger="click">
              <template #reference>
                <el-button size="small">列设置</el-button>
              </template>
              <div class="column-setting">
                <el-checkbox v-model="extraColumns.updatedAt">更新时间</el-checkbox>
                <el-checkbox v-model="extraColumns.lastHit">最近命中</el-checkbox>
              </div>
            </el-popover>
          </template>
        </TableToolbar>
      </div>

      <div v-if="loadError" class="panel-body">
        <ErrorState title="生效中的 Mock 加载失败" :message="loadError" @retry="load" />
      </div>
      <div v-else-if="loading && !rules.length" class="panel-body">
        <LoadingSkeleton :rows="6" />
      </div>
      <EmptyState
        v-else-if="!rules.length"
        plain
        title="当前环境还没有生效中的 Mock"
        description="创建并启用 HTTP / 方法规则后，会在这里集中展示有效期与命中情况。"
        icon="activity"
      >
        <template #actions>
          <el-button type="primary" @click="router.push(sectionPath('http-rules'))">前往 HTTP Mock</el-button>
        </template>
      </EmptyState>
      <el-table v-else :data="rules" v-loading="loading" row-key="ruleId" :row-class-name="rowClass" @row-click="editRule">
        <el-table-column label="类型" width="104">
          <template #default="{ row }">
            <span class="pt-badge" :class="typeBadgeClass(row.type)">{{ row.type }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="name" label="规则" min-width="180" fixed="left" show-overflow-tooltip />
        <el-table-column label="来源" width="92">
          <template #default="{ row }">
            <el-tooltip
              v-if="row.source === 'ANNOTATION'"
              :content="`注解 ${row.annotationKey || '-'} · 探针 ${row.agentId || '-'}`"
              placement="top"
            >
              <PtBadge tone="accent">注解</PtBadge>
            </el-tooltip>
            <PtBadge v-else tone="neutral">手工</PtBadge>
          </template>
        </el-table-column>
        <el-table-column label="目标" min-width="220" show-overflow-tooltip>
          <template #default="{ row }"><span class="mono">{{ row.target }}</span></template>
        </el-table-column>
        <el-table-column label="所有者" width="126">
          <template #default="{ row }">
            <span class="owner-cell">
              <span class="pt-avatar" :class="{ me: !row.notMine }">{{ ownerInitial(row.owner) }}</span>
              <span class="owner-name">{{ actorLabel(row.owner) }}</span>
            </span>
          </template>
        </el-table-column>
        <el-table-column v-if="extraColumns.updatedAt" label="更新时间" width="168">
          <template #default="{ row }"><span class="time-cell">{{ formatTime(row.updatedAt) }}</span></template>
        </el-table-column>
        <el-table-column v-if="extraColumns.lastHit" label="最近命中" width="168">
          <template #default="{ row }"><span class="time-cell">{{ formatTime(row.lastHitAt) }}</span></template>
        </el-table-column>
        <el-table-column label="剩余有效期" width="150">
          <template #default="{ row }">
            <span class="pt-pill" :class="{ 'is-danger': row.expiringSoon, 'is-warn': row.expiresAt && !row.expiringSoon && row.remainingSeconds < 86400 }">
              {{ remainingText(row.remainingSeconds) }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="146" fixed="right">
          <template #default="{ row }">
            <div class="row-actions" @click.stop>
              <el-button link type="primary" @click="editRule(row)">编辑</el-button>
              <el-dropdown trigger="click" @command="(command) => onRowCommand(command, row)">
                <el-button link>更多</el-button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item command="renew" :disabled="isProduction">续期</el-dropdown-item>
                    <el-dropdown-item command="stop" divided>停用</el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
              <button type="button" class="row-chev-btn" aria-label="编辑规则" @click="editRule(row)">
                <PtIcon name="chev" :size="14" class="row-chev" />
              </button>
            </div>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <el-dialog v-model="renewVisible" title="续期" width="420px">
      <div class="muted renew-target">{{ renewTarget?.name }}</div>
      <el-radio-group v-model="renewMode">
        <el-radio value="1h">1 小时</el-radio>
        <el-radio value="1d">1 天</el-radio>
        <el-radio value="7d">7 天</el-radio>
        <el-radio value="permanent">永久</el-radio>
      </el-radio-group>
      <template #footer>
        <el-button @click="renewVisible = false">取消</el-button>
        <el-button type="primary" @click="submitRenew">确定续期</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.env-actions-title {
  font-size: var(--pt-font-base);
  font-weight: 600;
  color: var(--pt-text);
}

.env-actions-desc {
  margin: var(--pt-space-1) 0 var(--pt-space-3);
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-muted);
}

.env-action-btn {
  width: 100%;
}

.env-actions-hint {
  margin: var(--pt-space-1) 0 var(--pt-space-3);
  font-size: 11px;
  line-height: 16px;
  color: var(--pt-muted);
}

.time-cell {
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.owner-cell {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  min-width: 0;
}

.owner-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12px;
  color: var(--pt-muted);
}

:deep(.el-table__row) {
  cursor: pointer;
}

.row-actions {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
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

.notice {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  flex-wrap: wrap;
  padding: var(--pt-space-2) var(--pt-space-3);
  margin-bottom: var(--pt-space-3);
  background: var(--pt-p0-soft);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
}

.column-setting {
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-1);
}

.renew-target {
  margin-bottom: var(--pt-space-3);
}
</style>
