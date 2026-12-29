<script setup>
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from '../element'
import { useProjectStore } from '../store/project'
import { disableRule, emergencyRestore, emergencyStop, enableRule, getActiveRules, listEmergencyCandidates } from '../api/collaboration'
import { describeApiError } from '../api/client'
import { remainingText } from '../utils/expiry'
import { actorLabel } from '../utils/actor'
import { formatDateTime } from '../utils/time'
import { confirmAction } from '../utils/confirm'
import { candidateProgress, mergeRestoreRows, restoreDialogRows, splitRestoreIds } from '../utils/emergencyRestore'
import { useListSelection } from '../composables/useListSelection'
import PageHeader from '../components/ui/PageHeader.vue'
import PtBadge from '../components/ui/PtBadge.vue'
import PtIcon from '../components/ui/PtIcon.vue'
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
const renewing = ref(false)
const stoppingRule = ref(false)
const payload = ref({
  rules: [], activeCount: 0, notMineCount: 0, expiringSoonCount: 0, lastEmergencyStop: null
})
const renewMode = ref('1h')

const rules = computed(() => payload.value.rules || [])
const selected = computed(() => selection.selected.value)
const isProduction = computed(() => store.isProduction)
const envLabel = computed(() =>
  store.currentEnvironment
    ? `${store.currentEnvironment.name} (${store.currentEnvironment.code})`
    : '默认环境'
)

const selection = useListSelection({
  items: rules,
  getId: (rule) => `${rule.type}-${rule.ruleId}`,
  param: 'id',
  fallback: false,
  onSelect: () => {
    renewMode.value = '1h'
  }
})

const restoreHint = computed(() => {
  const last = payload.value.lastEmergencyStop
  if (!last) return ''
  if (last.restoreableCount) {
    return '只恢复最近一次应急全停停用的规则；已过期、已删除或手动启用的规则不会恢复'
  }
  if (last.tracked === false) {
    return last.candidatesCount
      ? `这次全停是升级前的历史记录，未保存规则明细；已圈出 ${last.candidatesCount} 条仍在停用、最晚改动不晚于全停时间的候选规则${
          last.candidatesTruncated
            ? `（符合条件共 ${last.candidatesTotal ?? last.candidatesCount} 条，弹窗里可加载其余）`
            : ''
        }，勾选确认后即可批量解除，不必逐条手动启用`
      : '这次全停是升级前的历史记录，未保存规则明细；当前环境下也没有处于停用状态的候选规则，无需解除'
  }
  return '本次全停停用的规则已恢复、被删除或已过期，暂无可解除项'
})

// 历史全停（无明细）走「候选勾选 → 确认恢复」，而不是把按钮禁用让用户手动逐条开。
const legacyRestore = computed(() => {
  const last = payload.value.lastEmergencyStop
  return Boolean(last && last.tracked === false && !last.restoreableCount && last.candidatesCount)
})
const restoreDialog = ref({ visible: false, rows: [], total: 0, loading: false })
const restoreProgress = computed(() =>
  candidateProgress(restoreDialog.value.rows, restoreDialog.value.total)
)

watch(
  () => [store.currentId, store.currentEnvironmentId],
  async ([id]) => {
    payload.value = {
      rules: [], activeCount: 0, notMineCount: 0, expiringSoonCount: 0, lastEmergencyStop: null
    }
    if (id) {
      await load()
    }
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
  if (!rule) return
  selection.select(rule)
  renewMode.value = '1h'
}

async function submitRenew() {
  if (renewing.value) return
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止启用 Mock 规则')
    return
  }
  const rule = selected.value
  if (!rule) return
  const permanent = renewMode.value === 'permanent'
  const minutes = renewMode.value === '1h' ? 60 : renewMode.value === '1d' ? 1440 : 10080
  renewing.value = true
  try {
    await enableRule(
      store.currentId,
      rule.type,
      rule.ruleId,
      { minutes, permanent },
      { skipGlobalError: true }
    )
    ElMessage.success(permanent ? '已设为永久有效' : '有效期已延长')
    await load()
  } catch (error) {
    ElMessage.error(describeApiError(error, '续期失败'))
  } finally {
    renewing.value = false
  }
}

async function copyTarget() {
  if (!selected.value?.target) return
  try {
    await navigator.clipboard.writeText(selected.value.target)
    ElMessage.success('目标已复制')
  } catch (error) {
    ElMessage.error('复制失败，请手动选择内容')
  }
}

function goLogs(rule) {
  router.push({
    path: sectionPath('logs'),
    query: { type: rule.type, returnTo: route.fullPath }
  })
}

async function stopRule(rule) {
  if (!rule || stoppingRule.value) return
  stoppingRule.value = true
  try {
    const confirmed = await confirmAction(
      `停用「${rule.name}」？HTTP 规则停用后请求返回 404 NO_RULE，不会回落真实接口。`,
      '停用规则',
      { type: 'warning' }
    )
    if (!confirmed) return
    try {
      await disableRule(
        store.currentId,
        rule.type,
        rule.ruleId,
        '从生效面板停用',
        { skipGlobalError: true }
      )
      ElMessage.success('已停用')
      await load()
    } catch (error) {
      ElMessage.error(describeApiError(error, '停用规则失败'))
    }
  } finally {
    stoppingRule.value = false
  }
}

async function stopAll() {
  const count = payload.value.activeCount
  if (!count) return
  if (!(await confirmAction(
    `将停用当前环境下 ${count} 条生效中的 Mock（含他人创建）。停用不会删除规则，可在列表中重新启用。`,
    '环境应急全停',
    { type: 'warning', confirmButtonText: '确认全停' }
  ))) return
  stopping.value = true
  try {
    const { data } = await emergencyStop(
      store.currentId,
      store.currentEnvironmentCode || undefined,
      { skipGlobalError: true }
    )
    ElMessage.success(`已停用 ${data.totalDisabled} 条 Mock，活动流已记录`)
    await load()
  } catch (error) {
    ElMessage.error(describeApiError(error, '环境应急全停失败'))
  } finally {
    stopping.value = false
  }
}

async function restoreAll() {
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止启用 Mock 规则')
    return
  }
  const last = payload.value.lastEmergencyStop
  if (legacyRestore.value) {
    restoreDialog.value = {
      visible: true,
      rows: restoreDialogRows(last.candidates),
      total: last.candidatesTotal ?? (last.candidates || []).length,
      loading: false
    }
    return
  }
  const count = last?.restoreableCount
  if (!count) return
  if (!(await confirmAction(
    `将恢复本次应急全停停用的 ${count} 条 Mock。已过期、已删除或已手动启用的规则不会恢复，未停用的规则保持不动。`,
    '解除应急全停',
    { type: 'warning', confirmButtonText: '确认恢复' }
  ))) return
  restoring.value = true
  try {
    const { data } = await emergencyRestore(
      store.currentId,
      store.currentEnvironmentCode || undefined,
      { skipGlobalError: true }
    )
    ElMessage.success(data.totalRestored
      ? `已恢复 ${data.totalRestored} 条 Mock，活动流已记录`
      : '没有可恢复的规则（可能已过期或被删除）')
    await load()
  } catch (error) {
    ElMessage.error(describeApiError(error, '解除应急全停失败'))
  } finally {
    restoring.value = false
  }
}

const legacyCheckedCount = computed(
  () => restoreDialog.value.rows.filter((row) => row.checked).length
)

// 面板预览每类最多 50 条；这里按整表顺序把剩余候选全部补齐（每页 200，页间去重），
// 已有行的勾选状态保持不变，新出现的行默认勾选。
async function loadMoreCandidates() {
  if (restoreDialog.value.loading || restoreProgress.value.complete) return
  restoreDialog.value.loading = true
  try {
    let page = 0
    for (;;) {
      const { data } = await listEmergencyCandidates(
        store.currentId,
        store.currentEnvironmentCode || undefined,
        page,
        200
      )
      restoreDialog.value.rows = mergeRestoreRows(restoreDialog.value.rows, data.content)
      restoreDialog.value.total = data.totalElements ?? restoreDialog.value.total
      page += 1
      const loadedThrough = page * 200
      if (loadedThrough >= (data.totalElements ?? 0) || !(data.content || []).length) break
    }
  } catch (error) {
    ElMessage.error(describeApiError(error, '加载其余候选失败'))
  } finally {
    restoreDialog.value.loading = false
  }
}

async function submitLegacyRestore() {
  if (restoring.value) return
  if (!legacyCheckedCount.value) {
    ElMessage.info('先勾选至少一条要恢复的规则')
    return
  }
  restoring.value = true
  try {
    const { data } = await emergencyRestore(
      store.currentId,
      store.currentEnvironmentCode || undefined,
      { skipGlobalError: true },
      splitRestoreIds(restoreDialog.value.rows.filter((row) => row.checked))
    )
    ElMessage.success(data.totalRestored
      ? `已恢复 ${data.totalRestored} 条 Mock${data.skipped ? `（跳过 ${data.skipped} 条已不适用的候选）` : ''}，活动流已记录`
      : '没有可恢复的规则（候选可能刚被启用或过期），刷新后可再确认')
    restoreDialog.value.visible = false
    await load()
  } catch (error) {
    ElMessage.error(describeApiError(error, '解除历史应急全停失败'))
  } finally {
    restoring.value = false
  }
}

function formatTime(value) {
  return value ? formatDateTime(value) : '-'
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
        <el-button
          v-if="payload.lastEmergencyStop"
          type="warning"
          plain
          :loading="restoring"
          :disabled="(!payload.lastEmergencyStop.restoreableCount && !legacyRestore) || isProduction"
          data-testid="ar-restore"
          @click="restoreAll"
        >
          {{ payload.lastEmergencyStop.restoreableCount
            ? `解除全停（${payload.lastEmergencyStop.restoreableCount}）`
            : `解除全停（历史 · ${payload.lastEmergencyStop.candidatesCount || 0} 条候选）` }}
        </el-button>
        <el-button
          type="danger"
          plain
          :loading="stopping"
          :disabled="!payload.activeCount"
          @click="stopAll"
        >
          环境应急全停（{{ payload.activeCount }}）
        </el-button>
      </template>
    </PageHeader>

    <div class="env-action-hints">
      <span class="env-hint-title">环境级批量操作</span>
      <span>影响当前环境下的全部规则，操作会记录到活动流。</span>
      <span v-if="restoreHint">{{ restoreHint }}</span>
      <span>应急全停不会删除规则，确认面板停止后可在列表中逐条启用。</span>
    </div>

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

    <div
      v-else
      class="md-layout"
      :class="{ 'has-selection': Boolean(selected) }"
      @keydown="selection.onKeydown"
    >
      <aside class="md-list-panel">
        <div class="md-list-head">
          <div class="md-list-title">
            <span>生效规则</span>
            <small>{{ payload.activeCount }} 条</small>
          </div>
          <p class="muted rule-list-hint">按剩余有效期排序，过期后会自动停用。</p>
        </div>

        <div class="md-list-scroll">
          <div v-if="loadError" class="panel-body">
            <ErrorState title="生效中的 Mock 加载失败" :message="loadError" @retry="load" />
          </div>
          <LoadingSkeleton v-else-if="loading && !rules.length" :rows="6" />
          <EmptyState
            v-else-if="!rules.length"
            plain
            title="还没有生效中的 Mock"
            description="创建并启用 HTTP / 方法规则后，会在这里集中展示有效期与命中情况。"
            icon="activity"
          >
            <template #actions>
              <el-button size="small" type="primary" @click="router.push(sectionPath('http-rules'))">前往 HTTP Mock</el-button>
            </template>
          </EmptyState>
          <template v-else>
            <button
              v-for="rule in rules"
              :key="`${rule.type}-${rule.ruleId}`"
              type="button"
              class="md-item"
              :class="{ 'is-active': String(selection.selectedId.value) === String(`${rule.type}-${rule.ruleId}`) }"
              @click="selection.select(rule)"
            >
              <span class="md-item-main">
                <span class="md-item-title">
                  <span>{{ rule.name || `#${rule.ruleId}` }}</span>
                </span>
                <span class="md-item-meta">
                  <span class="mono">{{ rule.type }} · {{ rule.target }}</span>
                </span>
                <span class="md-item-meta">
                  <span>{{ remainingText(rule.remainingSeconds) }}</span>
                  <span v-if="rule.expiringSoon" class="danger-text">· 即将到期</span>
                </span>
              </span>
              <span class="md-item-flags">
                <span class="pt-badge" :class="typeBadgeClass(rule.type)">{{ rule.type }}</span>
              </span>
            </button>
          </template>
        </div>

        <div class="md-list-foot">
          <div class="md-kbd-hint"><kbd>↑</kbd><kbd>↓</kbd> 切换 · <kbd>Esc</kbd> 收起</div>
        </div>
      </aside>

      <button type="button" class="md-scrim" aria-label="关闭详情" @click="selection.clear()" />

      <section v-if="selected" class="md-detail-panel">
        <button type="button" class="md-detail-close" aria-label="关闭详情" @click="selection.clear()">
          <PtIcon name="x" :size="16" />
        </button>

        <header class="md-detail-head">
          <div class="md-detail-title">
            <div class="md-tag-row">
              <span class="pt-badge" :class="typeBadgeClass(selected.type)">{{ selected.type }}</span>
              <StatusTag
                :status="selected.expiringSoon ? 'danger' : 'success'"
                :label="selected.expiringSoon ? '即将到期' : '生效中'"
              />
              <PtBadge v-if="selected.source === 'ANNOTATION'" tone="accent">注解</PtBadge>
              <span class="mono">#{{ selected.ruleId }}</span>
            </div>
            <h2>{{ selected.name || '未命名规则' }}</h2>
            <p class="mono active-target">{{ selected.target }}</p>
          </div>
        </header>

        <div class="md-detail-actions active-detail-actions">
          <el-button size="small" @click="copyTarget">复制目标</el-button>
          <el-button size="small" @click="goLogs(selected)">查看调用日志</el-button>
          <el-button size="small" type="primary" plain @click="editRule(selected)">打开编辑器</el-button>
          <el-button
            size="small"
            type="danger"
            plain
            :loading="stoppingRule"
            :disabled="stoppingRule || renewing"
            @click="stopRule(selected)"
          >停用</el-button>
        </div>

        <div class="md-detail-body">
          <section class="md-section">
            <div class="md-section-title">有效期</div>
            <dl class="md-fields">
              <div class="md-field">
                <dt>剩余有效期</dt>
                <dd>
                  <span class="pt-pill" :class="{ 'is-danger': selected.expiringSoon }">
                    {{ remainingText(selected.remainingSeconds) }}
                  </span>
                </dd>
              </div>
              <div class="md-field">
                <dt>到期时间</dt>
                <dd class="mono">{{ formatTime(selected.expiresAt) }}</dd>
              </div>
              <div class="md-field">
                <dt>更新时间</dt>
                <dd class="mono">{{ formatTime(selected.updatedAt) }}</dd>
              </div>
              <div class="md-field">
                <dt>最近命中</dt>
                <dd class="mono">{{ formatTime(selected.lastHitAt) }}</dd>
              </div>
            </dl>
          </section>

          <section class="md-section">
            <div class="md-section-title">规则归属</div>
            <dl class="md-fields">
              <div class="md-field">
                <dt>所有者</dt>
                <dd>
                  <span class="owner-cell">
                    <span class="pt-avatar" :class="{ me: !selected.notMine }">{{ ownerInitial(selected.owner) }}</span>
                    <span class="owner-name">{{ actorLabel(selected.owner) }}</span>
                  </span>
                </dd>
              </div>
              <div class="md-field">
                <dt>来源</dt>
                <dd>{{ selected.source === 'ANNOTATION' ? '代码注解同步' : '手工创建' }}</dd>
              </div>
              <div v-if="selected.annotationKey" class="md-field is-wide">
                <dt>注解</dt>
                <dd class="mono">{{ selected.annotationKey }}</dd>
              </div>
              <div v-if="selected.agentId" class="md-field is-wide">
                <dt>探针</dt>
                <dd class="mono">{{ selected.agentId }}</dd>
              </div>
            </dl>
          </section>

          <section class="md-section">
            <div class="md-section-title">续期</div>
            <div class="renew-inline">
              <el-radio-group v-model="renewMode" :disabled="isProduction || renewing || stoppingRule">
                <el-radio-button value="1h">1 小时</el-radio-button>
                <el-radio-button value="1d">1 天</el-radio-button>
                <el-radio-button value="7d">7 天</el-radio-button>
                <el-radio-button value="permanent">永久</el-radio-button>
              </el-radio-group>
              <el-button :loading="renewing" :disabled="isProduction || renewing || stoppingRule" @click="submitRenew">确认续期</el-button>
            </div>
            <p class="field-hint">{{ isProduction ? '生产环境禁止启用 Mock 规则。' : '续期只延长当前规则有效期，不修改匹配条件和返回值。' }}</p>
          </section>

          <section class="md-section">
            <div class="md-section-title">说明</div>
            <p class="muted active-note">
              这里是跨规则的生效视图。完整编辑（匹配条件、返回值等）会打开规则所属的 HTTP Mock / 方法 Mock 编辑器，避免两套表单产生差异；右侧仍可直接续期、停用、复制目标和查看日志。
            </p>
          </section>
        </div>
      </section>

      <section v-else class="md-detail-panel">
        <div class="md-empty">
          <div class="md-empty-icon"><PtIcon name="activity" :size="20" /></div>
          <h3>选择一条生效规则</h3>
          <p>右侧会展示有效期、归属、最近命中，并可以直接续期、停用或复制目标。</p>
          <div class="md-empty-actions">
            <el-button @click="router.push(sectionPath('http-rules'))">前往 HTTP Mock</el-button>
          </div>
          <div class="md-kbd-hint"><kbd>↑</kbd><kbd>↓</kbd> 切换规则 · <kbd>Esc</kbd> 取消选中</div>
        </div>
      </section>
    </div>

    <el-dialog
      v-model="restoreDialog.visible"
      title="解除历史应急全停（按候选确认）"
      width="640px"
      class="ar-restore-dialog"
    >
      <p class="ar-restore-lead">
        这次全停发生在升级前，记录里没有保存规则明细。下面是当前环境仍在停用、且最晚改动不晚于全停时间的规则——全停能停掉的只有这些。
      </p>
      <ul class="ar-restore-assure">
        <li>只会启用你勾选的候选，其余规则一律不动；</li>
        <li>已删除、已过期、已恢复启用的规则不在列表里；</li>
        <li>候选里也可能混有全停前你自己停用过的规则，不确定就先取消勾选，之后仍可在列表逐条启用。</li>
      </ul>
      <div class="ar-restore-count" data-testid="ar-restore-count">
        已列 {{ restoreProgress.listed }} / 共 {{ restoreProgress.total }} 条候选
        <span v-if="!restoreProgress.complete" class="ar-restore-count-hint">
          （面板预览每类最多 50 条，其余未列出）
        </span>
      </div>
      <div class="ar-restore-list" data-testid="ar-restore-list">
        <label v-for="row in restoreDialog.rows" :key="`${row.type}-${row.ruleId}`" class="ar-restore-row">
          <el-checkbox v-model="row.checked" />
          <span class="pt-badge" :class="typeBadgeClass(row.type)">{{ row.type }}</span>
          <span class="ar-restore-name">{{ row.name || '未命名规则' }}</span>
          <span class="mono ar-restore-target">{{ row.target }}</span>
          <span class="ar-restore-time">停用于 {{ formatTime(row.updatedAt) }} 或更早</span>
        </label>
      </div>
      <template #footer>
        <el-button
          v-if="!restoreProgress.complete"
          :loading="restoreDialog.loading"
          data-testid="ar-restore-load-more"
          @click="loadMoreCandidates"
        >
          加载其余 {{ restoreProgress.remaining }} 条候选
        </el-button>
        <el-button @click="restoreDialog.visible = false">取消</el-button>
        <el-button
          type="warning"
          :loading="restoring"
          :disabled="!legacyCheckedCount"
          data-testid="ar-restore-confirm"
          @click="submitLegacyRestore"
        >
          恢复勾选的 {{ legacyCheckedCount }} 条
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.ar-restore-lead {
  margin: 0 0 var(--pt-space-2);
  color: var(--pt-text-secondary);
  font-size: var(--pt-font-sm);
}
.ar-restore-assure {
  margin: 0 0 var(--pt-space-3);
  padding-left: 1.2em;
  color: var(--pt-text-secondary);
  font-size: var(--pt-font-sm);
}
.ar-restore-count {
  margin: 0 0 var(--pt-space-2);
  color: var(--pt-text-primary);
  font-size: var(--pt-font-sm);
  font-weight: 600;
}
.ar-restore-count-hint {
  color: var(--pt-text-secondary);
  font-weight: 400;
}
.ar-restore-list {
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-1);
  max-height: 320px;
  overflow: auto;
  border: 1px solid var(--pt-border);
  border-radius: var(--pt-radius-md);
  padding: var(--pt-space-2);
}
.ar-restore-row {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  font-size: var(--pt-font-sm);
}
.ar-restore-name {
  font-weight: 600;
}
.ar-restore-target {
  color: var(--pt-text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 220px;
}
.ar-restore-time {
  margin-left: auto;
  color: var(--pt-text-tertiary);
  white-space: nowrap;
}
.env-action-hints {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  align-items: baseline;
  gap: 2px var(--pt-space-3);
  max-width: 640px;
  margin: calc(-1 * var(--pt-space-2)) 0 var(--pt-space-3) auto;
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-muted);
}

.env-hint-title {
  font-weight: 600;
  color: var(--pt-text);
}

@media (max-width: 760px) {
  .env-action-hints {
    justify-content: flex-start;
    max-width: none;
    margin: 0 0 var(--pt-space-3);
  }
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

.rule-list-hint {
  margin: 0;
  font-size: var(--pt-font-xs);
  line-height: 1.55;
}

.active-target {
  overflow-wrap: anywhere;
}

.active-detail-actions {
  padding: 10px var(--pt-space-5);
  border-bottom: 1px solid var(--pt-line-soft);
  background: var(--pt-panel);
}

.renew-inline {
  display: flex;
  align-items: center;
  gap: var(--pt-space-3);
  flex-wrap: wrap;
}

.field-hint {
  margin: 8px 0 0;
  font-size: var(--pt-font-xs);
  line-height: 1.6;
  color: var(--pt-muted);
}

.active-note {
  margin: 0;
  font-size: var(--pt-font-sm);
  line-height: 1.75;
}

@media (max-width: 760px) {
  .active-detail-actions {
    padding-left: var(--pt-space-4);
    padding-right: var(--pt-space-4);
  }
}
</style>
