<script setup>
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useProjectStore } from '../store/project'
import { disableRule, emergencyRestore, emergencyStop, enableRule, getActiveRules } from '../api/collaboration'
import { remainingText } from '../utils/expiry'
import { actorLabel } from '../utils/actor'

const store = useProjectStore()
const route = useRoute()
const router = useRouter()
const loading = ref(false)
const stopping = ref(false)
const restoring = ref(false)
const payload = ref({
  rules: [], activeCount: 0, notMineCount: 0, expiringSoonCount: 0, lastEmergencyStop: null
})
const renewVisible = ref(false)
const renewTarget = ref(null)
const renewMode = ref('1h')

const rules = computed(() => payload.value.rules || [])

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
  try {
    const { data } = await getActiveRules(store.currentId, store.currentEnvironmentCode || undefined)
    payload.value = data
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
  router.push({ path: sectionPath(section), query: { editRuleId: rule.ruleId } })
}

function openRenew(rule) {
  renewTarget.value = rule
  renewMode.value = '1h'
  renewVisible.value = true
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

function typeTag(type) {
  return type === 'METHOD' ? 'warning' : 'success'
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <h2 class="page-title">
        生效中的 Mock
        <small>
          当前环境 {{ store.currentEnvironment?.name || '-' }}
          <template v-if="payload.notMineCount">· 其中 {{ payload.notMineCount }} 条不是你创建的</template>
        </small>
      </h2>
      <div class="toolbar">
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
            <span v-if="!payload.lastEmergencyStop.restoreableCount" class="restore-hint">
              {{ payload.lastEmergencyStop.tracked === false ? '历史全停无法批量解除' : '暂无可解除项' }}
            </span>
          </span>
        </el-tooltip>
        <el-button type="danger" plain :loading="stopping" :disabled="!payload.activeCount" @click="stopAll">
          环境应急全停（{{ payload.activeCount }}）
        </el-button>
      </div>
    </div>

    <el-alert
      v-if="payload.notMineCount"
      type="warning"
      :closable="false"
      :title="`当前环境有 ${payload.activeCount} 条生效 Mock，其中 ${payload.notMineCount} 条不是你创建的`"
      style="margin-bottom: 12px"
    />
    <el-alert
      v-if="payload.expiringSoonCount"
      type="error"
      :closable="false"
      :title="`有 ${payload.expiringSoonCount} 条规则将在 10 分钟内到期，请及时续期`"
      style="margin-bottom: 12px"
    />

    <el-table :data="rules" v-loading="loading" border>
      <el-table-column label="类型" width="90">
        <template #default="{ row }">
          <el-tag size="small" :type="typeTag(row.type)">{{ row.type }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="name" label="规则" min-width="170" show-overflow-tooltip />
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
      <el-table-column label="Owner" width="110">
        <template #default="{ row }">
          <el-tag size="small" :type="row.notMine ? 'warning' : 'success'">{{ actorLabel(row.owner) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="更新时间" width="160">
        <template #default="{ row }">{{ formatTime(row.updatedAt) }}</template>
      </el-table-column>
      <el-table-column label="最近命中" width="160">
        <template #default="{ row }">{{ formatTime(row.lastHitAt) }}</template>
      </el-table-column>
      <el-table-column label="剩余有效期" width="150">
        <template #default="{ row }">
          <el-tag v-if="row.expiringSoon" size="small" type="danger">
            {{ remainingText(row.remainingSeconds) }}
          </el-tag>
          <span v-else :class="{ muted: !row.expiresAt }">{{ remainingText(row.remainingSeconds) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="180" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" size="small" @click="editRule(row)">编辑</el-button>
          <el-button link type="primary" size="small" @click="openRenew(row)">续期</el-button>
          <el-button link type="danger" size="small" @click="stopRule(row)">停用</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="renewVisible" title="续期" width="420px">
      <div class="muted" style="margin-bottom: 10px">{{ renewTarget?.name }}</div>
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
.restore-hint {
  font-size: 12px;
  color: var(--el-color-warning);
  white-space: nowrap;
}
</style>
