<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useProjectStore } from '../store/project'
import { disableRule, emergencyRestore, emergencyStop, enableRule, getActiveRules } from '../api/collaboration'
import { describeApiError } from '../api/client'
import { remainingText } from '../utils/expiry'
import { actorLabel } from '../utils/actor'
import PageHeader from '../components/ui/PageHeader.vue'
import TableToolbar from '../components/ui/TableToolbar.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'
import StatusTag from '../components/ui/StatusTag.vue'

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
const extraColumns = reactive({ updatedAt: false, lastHit: false })

const rules = computed(() => payload.value.rules || [])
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
  const count = payload.value.lastEmergencyStop?.restoreableCount
  if (!count) return
  await ElMessageBox.confirm(
    `将恢复本次应急全停停用的 ${count} 条 Mock。已过期、已删除或已手动启用的规则不会恢复，未停用的规则保持不动。`,
    '解除应急全停',
    { type: 'warning', confirmButtonText: '确认恢复' }
  )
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
        <el-tooltip
          v-if="payload.lastEmergencyStop"
          :content="restoreHint"
          placement="bottom"
          :disabled="!restoreHint"
        >
          <span class="restore-wrap">
            <el-button
              type="warning"
              plain
              :loading="restoring"
              :disabled="!payload.lastEmergencyStop.restoreableCount"
              @click="restoreAll"
            >
              解除全停（{{ payload.lastEmergencyStop.restoreableCount }}）
            </el-button>
          </span>
        </el-tooltip>
        <el-button type="danger" plain :loading="stopping" :disabled="!payload.activeCount" @click="stopAll">
          环境应急全停（{{ payload.activeCount }}）
        </el-button>
      </template>
    </PageHeader>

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

    <template v-else>
      <TableToolbar>
        <template #left>
          <span class="muted">按环境过滤，HTTP 与方法规则共用有效期策略。</span>
        </template>
        <template #right>
          <el-popover placement="bottom-end" :width="180" trigger="click">
            <template #reference>
              <el-button>列设置</el-button>
            </template>
            <div class="column-setting">
              <el-checkbox v-model="extraColumns.updatedAt">更新时间</el-checkbox>
              <el-checkbox v-model="extraColumns.lastHit">最近命中</el-checkbox>
            </div>
          </el-popover>
        </template>
      </TableToolbar>

      <ErrorState v-if="loadError" title="生效中的 Mock 加载失败" :message="loadError" @retry="load" />
      <LoadingSkeleton v-else-if="loading && !rules.length" :rows="6" />
      <EmptyState
        v-else-if="!rules.length"
        title="当前环境还没有生效中的 Mock"
        description="创建并启用 HTTP / 方法规则后，会在这里集中展示有效期与命中情况。"
      >
        <template #actions>
          <el-button type="primary" @click="router.push(sectionPath('http-rules'))">前往 HTTP Mock</el-button>
        </template>
      </EmptyState>
      <el-table v-else :data="rules" v-loading="loading" row-key="ruleId">
        <el-table-column label="类型" width="100">
          <template #default="{ row }">
            <el-tag size="small" :type="row.type === 'METHOD' ? 'warning' : 'success'">{{ row.type }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="name" label="规则" min-width="180" fixed="left" show-overflow-tooltip />
        <el-table-column label="来源" width="110">
          <template #default="{ row }">
            <el-tooltip
              v-if="row.source === 'ANNOTATION'"
              :content="`注解 ${row.annotationKey || '-'} · Agent ${row.agentId || '-'}`"
              placement="top"
            >
              <el-tag size="small" type="info">注解</el-tag>
            </el-tooltip>
            <el-tag v-else size="small" type="info" effect="plain">手工</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="目标" min-width="220" show-overflow-tooltip>
          <template #default="{ row }"><span class="mono">{{ row.target }}</span></template>
        </el-table-column>
        <el-table-column label="Owner" width="120">
          <template #default="{ row }">
            <StatusTag :status="row.notMine ? 'warning' : 'success'" :label="actorLabel(row.owner)" />
          </template>
        </el-table-column>
        <el-table-column v-if="extraColumns.updatedAt" label="更新时间" width="180">
          <template #default="{ row }">{{ formatTime(row.updatedAt) }}</template>
        </el-table-column>
        <el-table-column v-if="extraColumns.lastHit" label="最近命中" width="180">
          <template #default="{ row }">{{ formatTime(row.lastHitAt) }}</template>
        </el-table-column>
        <el-table-column label="剩余有效期" width="160">
          <template #default="{ row }">
            <StatusTag v-if="row.expiringSoon" status="danger" :label="remainingText(row.remainingSeconds)" />
            <span v-else :class="{ muted: !row.expiresAt }">{{ remainingText(row.remainingSeconds) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="160" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="editRule(row)">编辑</el-button>
            <el-dropdown trigger="click" @command="(command) => onRowCommand(command, row)">
              <el-button link>更多</el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item command="renew">续期</el-dropdown-item>
                  <el-dropdown-item command="stop" divided>停用</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </template>
        </el-table-column>
        <template #empty>
          <EmptyState title="没有匹配的规则" description="清空筛选条件后重试。" />
        </template>
      </el-table>
    </template>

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
.restore-wrap {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.notice {
  display: flex;
  align-items: center;
  gap: var(--mp-space-2);
  flex-wrap: wrap;
  padding: var(--mp-space-2) var(--mp-space-3);
  margin-bottom: var(--mp-space-3);
  background: var(--mp-danger-soft);
  border: 1px solid var(--mp-border-light);
  border-radius: var(--mp-radius);
}

.column-setting {
  display: flex;
  flex-direction: column;
  gap: var(--mp-space-1);
}

.renew-target {
  margin-bottom: var(--mp-space-3);
}
</style>
