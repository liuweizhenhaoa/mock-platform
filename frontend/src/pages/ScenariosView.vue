<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from '../element'
import { useProjectStore } from '../store/project'
import { listHttpRules } from '../api/httpRules'
import {
  createScenario,
  deleteScenario,
  listScenarios,
  setActiveScenario,
  updateScenario
} from '../api/scenarios'
import { filterEndpoints, groupByEndpoint } from '../utils/endpointCases'
import {
  CONDITION_OPS,
  buildItems,
  conditionCount,
  conditionOpNeedsValue,
  conditionText,
  extractCount,
  extractsToRows,
  memberHealth,
  memberHealthText,
  orchestrationFromScenario,
  orchestrationPayload,
  orchestrationSummary,
  pickCount,
  rowsToVars,
  selectionFromItems,
  varsToRows,
  whenToRow
} from '../utils/scenarios'
import PageHeader from '../components/ui/PageHeader.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import { formatDateTime } from '../utils/time'

const store = useProjectStore()

const project = computed(() => store.currentProject)
const environment = computed(() => store.currentEnvironment)
const environmentCode = computed(() => store.currentEnvironmentCode || undefined)
const isProduction = computed(() => store.isProduction)
const envLabel = computed(() =>
  environment.value ? `${environment.value.name} (${environment.value.code})` : '默认环境'
)

const scenarios = ref([])
const rules = ref([])
const loading = ref(false)
const loadError = ref('')
const acting = ref(false)

// 编辑器只展示「有可切换 Case」的接口：兜底规则没有名字，注入时无从选起。
const endpoints = computed(() => {
  const grouped = groupByEndpoint(rules.value, { environmentId: store.currentEnvironmentId || null })
  return grouped.filter((endpoint) => endpoint.cases.some((entry) => entry.switchable))
})

const activeScenario = computed(() => scenarios.value.find((row) => row.active) || null)
const activeHealth = computed(() =>
  activeScenario.value ? memberHealth(activeScenario.value.items || []) : null
)
const activeHealthText = computed(() => (activeHealth.value ? memberHealthText(activeHealth.value) : ''))

const dialogVisible = ref(false)
const editingId = ref(null)
const saving = ref(false)
const saveError = ref('')
const search = ref('')
const form = reactive({
  name: '', description: '', picks: {}, vars: [], extracts: {},
  orchestrationMode: 'free', loop: false, whens: {}, order: []
})
// 模板里直接写 {{ 会被 Vue 当作插值起点，占位符示例统一从这个常量渲染。
const varHint = '{{var.名称}}'
const extractHint = '{{var.orderId}}'

const visibleEndpoints = computed(() => filterEndpoints(endpoints.value, search.value))
const pickedCount = computed(() => pickCount(form.picks))
const pickedEndpoints = computed(() =>
  endpoints.value.filter((endpoint) => form.picks[endpoint.key] != null)
)
// R26：成员步骤顺序（已勾选接口按 form.order 排列；不在 order 里的已勾选接口兜底追加）。
const orderedEndpoints = computed(() => {
  const byKey = new Map(endpoints.value.map((endpoint) => [endpoint.key, endpoint]))
  const keys = []
  for (const key of form.order) {
    if (form.picks[key] != null && byKey.has(key) && !keys.includes(key)) keys.push(key)
  }
  for (const key of Object.keys(form.picks)) {
    if (form.picks[key] != null && byKey.has(key) && !keys.includes(key)) keys.push(key)
  }
  return keys.map((key) => byKey.get(key))
})
const pickedSummary = computed(() => pickedEndpoints.value
  .map((endpoint) => {
    const entry = endpoint.cases.find((c) => Number(c.id) === Number(form.picks[endpoint.key]))
    return entry ? `${endpoint.method} ${endpoint.path} → ${entry.name}` : ''
  })
  .filter(Boolean)
  .join('；'))

watch(
  () => [store.currentId, store.currentEnvironmentId],
  async ([id], old) => {
    scenarios.value = []
    rules.value = []
    if (old && old[0] !== id) closeDialog()
    if (id) await load()
  },
  { immediate: true }
)

function errorText(error, fallback) {
  return error?.response?.data?.message || error?.message || fallback
}

async function load() {
  if (!store.currentId) return
  loading.value = true
  loadError.value = ''
  try {
    const [scenarioRes, ruleRes] = await Promise.all([
      listScenarios(store.currentId, environmentCode.value),
      listHttpRules(store.currentId)
    ])
    scenarios.value = scenarioRes.data || []
    rules.value = ruleRes.data || []
  } catch (error) {
    loadError.value = errorText(error, '场景列表加载失败')
  } finally {
    loading.value = false
  }
}

function healthOf(row) {
  return memberHealthText(memberHealth(row.items || []))
}

function methodType(method) {
  const value = String(method || '').toUpperCase()
  if (value === 'GET') return 'success'
  if (value === 'POST') return 'primary'
  if (value === 'PUT' || value === 'PATCH') return 'warning'
  if (value === 'DELETE') return 'danger'
  return 'info'
}

function openCreate() {
  editingId.value = null
  form.name = ''
  form.description = ''
  form.picks = {}
  form.vars = []
  form.extracts = {}
  form.orchestrationMode = 'free'
  form.loop = false
  form.whens = {}
  form.order = []
  saveError.value = ''
  search.value = ''
  dialogVisible.value = true
}

function openEdit(row) {
  editingId.value = row.id
  form.name = row.name || ''
  form.description = row.description || ''
  const { picks, detached } = selectionFromItems(row.items || [], endpoints.value)
  form.picks = picks
  form.vars = varsToRows(row.variables)
  // 抽取配置回填（R23）：按 ruleId 归组，成员掉出候选时行自然不被引用
  const extracts = {}
  for (const item of row.items || []) {
    const rows = extractsToRows(item.extract)
    if (rows.length && item.ruleId != null) extracts[Number(item.ruleId)] = rows
  }
  form.extracts = extracts
  // 编排与条件回填（R26）：成员条件按接口 key 保存，步骤顺序按 items 原顺序
  const orchestration = orchestrationFromScenario(row)
  form.orchestrationMode = orchestration.mode
  form.loop = orchestration.loop
  const ruleToEndpoint = new Map()
  for (const endpoint of endpoints.value) {
    for (const entry of endpoint.cases || []) {
      if (entry.switchable) ruleToEndpoint.set(Number(entry.id), endpoint.key)
    }
  }
  const whens = {}
  const order = []
  for (const key of Object.keys(picks)) whens[key] = { var: '', op: 'equals', value: '' }
  for (const item of row.items || []) {
    const key = ruleToEndpoint.get(Number(item.ruleId))
    if (!key || picks[key] == null) continue
    if (!order.includes(key)) order.push(key)
    if (item.when?.var) whens[key] = whenToRow(item.when)
  }
  for (const key of Object.keys(picks)) {
    if (!order.includes(key)) order.push(key)
  }
  form.whens = whens
  form.order = order
  saveError.value = detached.length
    ? `有 ${detached.length} 个成员规则已删除或不再是可切换 Case，保存前请重新勾选。`
    : ''
  search.value = ''
  dialogVisible.value = true
}

function addVarRow() {
  if (form.vars.length >= 50) return
  form.vars.push({ name: '', value: '' })
}

function removeVarRow(index) {
  form.vars.splice(index, 1)
}

/** 某成员（ruleId）当前的抽取行数组（只读视图；创建只发生在 addExtractRow，避免渲染期写状态）。 */
function extractRows(ruleId) {
  return form.extracts[Number(ruleId)] || []
}

function addExtractRow(ruleId) {
  const key = Number(ruleId)
  if (!form.extracts[key]) form.extracts[key] = []
  if (form.extracts[key].length >= 10) return
  form.extracts[key].push({ var: '', from: '' })
}

function removeExtractRow(ruleId, index) {
  extractRows(ruleId).splice(index, 1)
}

function closeDialog() {
  dialogVisible.value = false
}

function toggleEndpoint(endpoint) {
  if (form.picks[endpoint.key] != null) {
    delete form.picks[endpoint.key]
    form.order = form.order.filter((key) => key !== endpoint.key)
    delete form.whens[endpoint.key]
  } else {
    const first = endpoint.cases.find((entry) => entry.switchable)
    if (first) {
      form.picks[endpoint.key] = Number(first.id)
      if (!form.order.includes(endpoint.key)) form.order.push(endpoint.key)
      if (!form.whens[endpoint.key]) form.whens[endpoint.key] = { var: '', op: 'equals', value: '' }
    }
  }
}

function moveMember(index, delta) {
  const keys = orderedEndpoints.value.map((endpoint) => endpoint.key)
  const target = index + delta
  if (target < 0 || target >= keys.length) return
  ;[keys[index], keys[target]] = [keys[target], keys[index]]
  form.order = keys
}

function caseNameOf(endpoint) {
  const entry = endpoint.cases.find((c) => Number(c.id) === Number(form.picks[endpoint.key]))
  return entry ? entry.name : ''
}

async function submit() {
  if (!form.name.trim()) {
    saveError.value = '请填写场景名称。'
    return
  }
  if (!pickedCount.value) {
    saveError.value = '至少勾选一个接口并选一个 Case。'
    return
  }
  const { vars, error: varsError } = rowsToVars(form.vars)
  if (varsError) {
    saveError.value = varsError
    return
  }
  const { orchestration, error: orchestrationError } = orchestrationPayload(
    form.orchestrationMode, form.loop
  )
  if (orchestrationError) {
    saveError.value = orchestrationError
    return
  }
  const whensByRule = {}
  for (const [key, row] of Object.entries(form.whens)) {
    const ruleId = form.picks[key]
    if (ruleId != null) whensByRule[Number(ruleId)] = row
  }
  const { items, error: extractError } = buildItems(
    form.picks, form.extracts, whensByRule, form.order
  )
  if (extractError) {
    saveError.value = extractError
    return
  }
  const payload = {
    environmentId: store.currentEnvironmentId,
    name: form.name.trim(),
    description: form.description.trim() || null,
    items,
    variables: Object.keys(vars).length ? vars : null,
    orchestration
  }
  saving.value = true
  try {
    if (editingId.value == null) {
      await createScenario(store.currentId, payload)
      ElMessage.success('场景已创建；点「启用」即可整套切换默认应答')
    } else {
      await updateScenario(store.currentId, editingId.value, payload)
      ElMessage.success('场景已更新')
    }
    closeDialog()
    await load()
  } catch (error) {
    saveError.value = errorText(error, '场景保存失败')
  } finally {
    saving.value = false
  }
}

async function activate(row) {
  if (acting.value) return
  acting.value = true
  try {
    await setActiveScenario(store.currentId, environmentCode.value, row.id)
    await load()
    ElMessage.success(`已启用场景「${row.name}」：无显式 X-Mock-Case 头的请求将按场景选 Case`)
  } catch (error) {
    ElMessage.error(errorText(error, '启用失败'))
  } finally {
    acting.value = false
  }
}

async function deactivate() {
  if (!activeScenario.value || acting.value) return
  acting.value = true
  try {
    await setActiveScenario(store.currentId, environmentCode.value, null)
    await load()
    ElMessage.success(`已停用场景「${activeScenario.value?.name || ''}」，各接口回到默认 Case`)
  } catch (error) {
    ElMessage.error(errorText(error, '停用失败'))
  } finally {
    acting.value = false
  }
}

async function remove(row) {
  try {
    await ElMessageBox.confirm(
      `删除场景「${row.name}」？该环境如正启用它，会同时回到「无场景」状态。`,
      '删除场景',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }
    )
  } catch (error) {
    return
  }
  try {
    await deleteScenario(store.currentId, row.id)
    if (dialogVisible.value && editingId.value === row.id) closeDialog()
    await load()
    ElMessage.success('场景已删除')
  } catch (error) {
    ElMessage.error(errorText(error, '删除失败'))
  }
}
</script>

<template>
  <div class="page">
    <PageHeader
      title="场景切换"
      :subtitle="`把多个接口的 Case 打包成一套，一键切换当前环境的默认应答 · ${envLabel}`"
    >
      <template #actions>
        <el-button :loading="loading" @click="load">刷新</el-button>
        <el-button type="primary" :disabled="!endpoints.length" @click="openCreate">新建场景</el-button>
      </template>
    </PageHeader>

    <div class="scenario-tip">
      <strong>怎么生效</strong>
      ：启用后，<code>/mock/**</code> 上<strong>没带</strong> <code>X-Mock-Case</code> 头的请求会按场景为每个接口
      选定的 Case 应答；带了显式头的请求仍以头为准，SDK/插件手动选 Case 的行为不变。停用或成员规则被停用/过期时，
      对应接口自然回落到默认 Case，不会 404。场景变量（<code>{{ varHint }}</code>）会在命中时渲染进
      成员响应的 Body 与自定义响应头；给成员配「响应字段抽取」后，该接口命中时会从响应里按路径
      （如 <code>data.order.id</code>）抽标量进场景变量，后续接口命中即用 <code>{{ extractHint }}</code>
      读到最新值——动态值覆盖同名静态值，停用/重新启用场景后清空。开启<strong>顺序编排</strong>后成员必须按
      列表顺序依次命中（可选循环回到第 1 步）；给成员加<strong>条件</strong>后只有场景变量满足条件才会注入
      该 Case，否则回落默认应答（响应头 <code>X-Mock-Scenario-Step</code> 说明是第几步、轮没轮到）。
      <span v-if="isProduction" class="prod">生产环境不允许启用场景。</span>
    </div>

    <section v-if="activeScenario" class="active-banner">
      <div class="active-head">
        <el-tag type="success" effect="dark">当前生效</el-tag>
        <strong>{{ activeScenario.name }}</strong>
        <small>
          {{ (activeScenario.items || []).length }} 个接口
          <template v-if="activeScenario.variables && Object.keys(activeScenario.variables).length">
            · 变量 {{ Object.keys(activeScenario.variables).length }} 个
          </template>
          <template v-if="extractCount(activeScenario.items)">
            · 抽取 {{ extractCount(activeScenario.items) }} 个字段
          </template>
          <template v-if="orchestrationSummary(activeScenario)">
            · {{ orchestrationSummary(activeScenario) }}
          </template>
          <template v-if="conditionCount(activeScenario.items)">
            · 条件 {{ conditionCount(activeScenario.items) }} 个
          </template>
          <span v-if="activeHealthText"> · {{ activeHealthText }}</span>
        </small>
        <el-button size="small" :loading="acting" @click="deactivate">停用场景</el-button>
      </div>
      <div class="active-items">
        <span
          v-for="(item, idx) in activeScenario.items || []"
          :key="item.ruleId"
          class="item-chip"
          :class="{ warn: !item.enabled || item.expired }"
          :title="item.enabled && !item.expired ? '场景将回答该 Case' : '成员已停用/过期：该接口回落默认 Case'"
        >
          <b v-if="activeScenario.orchestration && activeScenario.orchestration.mode === 'ordered'" class="step-no">{{ idx + 1 }}.</b>
          <el-tag size="small" :type="methodType(item.method)" disable-transitions>{{ item.method }}</el-tag>
          <code>{{ item.path }}</code>
          → <b>{{ item.caseName }}</b>
          <em v-if="item.extract && item.extract.length" class="extract-tag"
              :title="`命中后抽取：${item.extract.map((e) => `${e.var} ← ${e.from}`).join('，')}`">
            抽取 {{ item.extract.length }} 个
          </em>
          <em v-if="item.when && item.when.var" class="cond-tag" :title="`仅当 ${conditionText(item.when)} 时才注入`">
            当 {{ conditionText(item.when) }}
          </em>
          <i v-if="item.expired">已过期</i>
          <i v-else-if="!item.enabled">已停用</i>
        </span>
      </div>
    </section>

    <ErrorState v-if="loadError" title="场景列表加载失败" :message="loadError" @retry="load" />

    <EmptyState
      v-else-if="!scenarios.length && !loading"
      plain
      title="当前环境还没有场景"
      :description="endpoints.length
        ? '先给接口建好几个可切换的 Case（HTTP Mock 页），再来这里把「登录成功→下单→支付失败」这类组合打包成一套。'
        : '当前环境还没有可切换的 Case：先到 HTTP Mock 页给接口添加带 X-Mock-Case 标记的规则。'"
    >
      <template #actions>
        <el-button size="small" type="primary" :disabled="!endpoints.length" @click="openCreate">
          新建场景
        </el-button>
      </template>
    </EmptyState>

    <section v-else class="scenario-list" v-loading="loading">
      <article v-for="row in scenarios" :key="row.id" class="scenario-card" :class="{ 'is-active': row.active }">
        <header>
          <div class="name">
            <strong>{{ row.name }}</strong>
            <el-tag v-if="row.active" size="small" type="success" effect="dark">生效中</el-tag>
            <el-tag v-if="row.active && healthOf(row)" size="small" type="warning">{{ healthOf(row) }}</el-tag>
          </div>
          <div class="ops">
            <el-button
              v-if="!row.active"
              size="small"
              type="primary"
              :disabled="isProduction || acting"
              :title="isProduction ? '生产环境禁止启用场景' : ''"
              @click="activate(row)"
            >
              启用
            </el-button>
            <el-button size="small" @click="openEdit(row)">编辑</el-button>
            <el-button size="small" type="danger" plain :disabled="acting" @click="remove(row)">删除</el-button>
          </div>
        </header>
        <p v-if="row.description" class="desc">{{ row.description }}</p>
        <ul class="members">
          <li v-for="(item, idx) in row.items || []" :key="item.ruleId" :class="{ warn: !item.enabled || item.expired }">
            <b v-if="row.orchestration && row.orchestration.mode === 'ordered'" class="step-no">{{ idx + 1 }}.</b>
            <el-tag size="small" :type="methodType(item.method)" disable-transitions>{{ item.method }}</el-tag>
            <code>{{ item.path }}</code>
            → <b>{{ item.caseName }}</b>
            <span class="rule-name">{{ item.ruleName }}</span>
            <em v-if="item.extract && item.extract.length" class="extract-tag"
                :title="`命中后抽取：${item.extract.map((e) => `${e.var} ← ${e.from}`).join('，')}`">
              抽取 {{ item.extract.length }} 个
            </em>
            <em v-if="item.when && item.when.var" class="cond-tag" :title="`仅当 ${conditionText(item.when)} 时才注入`">
              当 {{ conditionText(item.when) }}
            </em>
            <i v-if="item.expired">已过期</i>
            <i v-else-if="!item.enabled">已停用</i>
          </li>
        </ul>
        <footer>
          <small>
            {{ (row.items || []).length }} 个成员
            <template v-if="row.variables && Object.keys(row.variables).length">
              · 变量 {{ Object.keys(row.variables).length }} 个
            </template>
            <template v-if="extractCount(row.items)">
              · 抽取 {{ extractCount(row.items) }} 个字段
            </template>
            <template v-if="orchestrationSummary(row)">
              · {{ orchestrationSummary(row) }}
            </template>
            <template v-if="conditionCount(row.items)">
              · 条件 {{ conditionCount(row.items) }} 个
            </template>
            · 更新于 {{ formatDateTime(row.updatedAt) }}
          </small>
        </footer>
      </article>
    </section>

    <el-dialog
      v-model="dialogVisible"
      :title="editingId == null ? '新建场景' : '编辑场景'"
      width="720px"
      :close-on-click-modal="false"
      class="scenario-dialog"
    >
      <el-form label-position="top" @submit.prevent>
        <el-form-item label="场景名称">
          <el-input v-model="form.name" maxlength="128" placeholder="如：登录成功→下单→支付失败" show-word-limit />
        </el-form-item>
        <el-form-item label="说明（可选）">
          <el-input v-model="form.description" type="textarea" :rows="2" maxlength="512" show-word-limit />
        </el-form-item>
        <el-form-item>
          <template #label>
            选择接口并各定一个 Case
            <small class="pick-hint">已选 {{ pickedCount }} 个接口 · 同一接口只能选一个 Case</small>
          </template>
          <el-input v-model="search" size="small" placeholder="按接口路径或 Case 名过滤" clearable class="pick-search" />
          <div class="pick-list">
            <div v-for="endpoint in visibleEndpoints" :key="endpoint.key" class="pick-row">
              <el-checkbox
                :model-value="form.picks[endpoint.key] != null"
                @change="toggleEndpoint(endpoint)"
              >
                <el-tag size="small" :type="methodType(endpoint.method)" disable-transitions>
                  {{ endpoint.method }}
                </el-tag>
                <code>{{ endpoint.path }}</code>
              </el-checkbox>
              <el-radio-group
                v-if="form.picks[endpoint.key] != null"
                :model-value="form.picks[endpoint.key]"
                size="small"
                class="case-radios"
                @update:model-value="(value) => (form.picks[endpoint.key] = Number(value))"
              >
                <el-radio
                  v-for="entry in endpoint.cases.filter((c) => c.switchable)"
                  :key="entry.id"
                  :value="Number(entry.id)"
                  border
                >
                  {{ entry.name }}
                  <i v-if="!entry.enabled || entry.expired" class="stale">
                    {{ entry.expired ? '已过期' : '已停用' }}
                  </i>
                </el-radio>
              </el-radio-group>
              <!-- 响应字段抽取（R23）：该成员命中时从响应体抽标量进场景变量 -->
              <div v-if="form.picks[endpoint.key] != null" class="extract-block">
                <div
                  v-for="(row, index) in extractRows(form.picks[endpoint.key])"
                  :key="index"
                  class="extract-row"
                >
                  <el-input v-model="row.var" size="small" placeholder="目标变量，如 orderId" class="extract-var" />
                  <el-input v-model="row.from" size="small" placeholder="来源路径，如 data.order.id" class="extract-from" />
                  <el-button size="small" text type="danger" @click="removeExtractRow(form.picks[endpoint.key], index)">
                    移除
                  </el-button>
                </div>
                <el-button
                  v-if="!extractRows(form.picks[endpoint.key]).length"
                  size="small"
                  plain
                  class="extract-add"
                  @click="addExtractRow(form.picks[endpoint.key])"
                >
                  响应字段抽取
                </el-button>
                <small v-else class="extract-hint">
                  命中该 Case 后按路径抽取（点号字段 + 数字下标，如 items[0].sku）·
                  {{ extractRows(form.picks[endpoint.key]).length }}/10
                  <el-button size="small" text type="primary" @click="addExtractRow(form.picks[endpoint.key])">
                    再加一条
                  </el-button>
                </small>
              </div>
            </div>
            <p v-if="!visibleEndpoints.length" class="pick-empty">
              {{ endpoints.length ? '没有匹配的接口，换个关键词试试。' : '当前环境还没有可切换的 Case 规则。' }}
            </p>
          </div>
        </el-form-item>
        <el-form-item>
          <template #label>
            步骤编排与成员条件（可选）
            <small class="pick-hint">
              自由模式任意成员随时命中；顺序编排按下方顺序依次命中，未轮到/已走过时回落默认 Case
            </small>
          </template>
          <div class="orchestration-bar">
            <el-radio-group v-model="form.orchestrationMode" size="small">
              <el-radio-button value="free">自由（默认）</el-radio-button>
              <el-radio-button value="ordered">按步骤顺序</el-radio-button>
            </el-radio-group>
            <el-checkbox v-model="form.loop" :disabled="form.orchestrationMode !== 'ordered'">
              循环（走完最后一步回到第 1 步）
            </el-checkbox>
          </div>
          <div v-if="form.orchestrationMode === 'ordered'" class="step-list">
            <div v-for="(endpoint, index) in orderedEndpoints" :key="endpoint.key" class="step-row">
              <span class="step-index">{{ index + 1 }}</span>
              <el-tag size="small" :type="methodType(endpoint.method)" disable-transitions>{{ endpoint.method }}</el-tag>
              <code>{{ endpoint.path }}</code>
              <span class="step-case">→ {{ caseNameOf(endpoint) }}</span>
              <el-button size="small" text :disabled="index === 0" @click="moveMember(index, -1)">上移</el-button>
              <el-button size="small" text :disabled="index === orderedEndpoints.length - 1"
                @click="moveMember(index, 1)">下移</el-button>
            </div>
            <p v-if="!orderedEndpoints.length" class="pick-empty">先在上方勾选接口成员，再调整步骤顺序。</p>
          </div>
          <div v-if="orderedEndpoints.length" class="when-list">
            <div class="when-title">成员条件：满足才注入该成员的 Case（留空表示无条件）</div>
            <div v-for="endpoint in orderedEndpoints" :key="endpoint.key" class="when-row">
              <code class="when-member">{{ endpoint.method }} {{ endpoint.path }} → {{ caseNameOf(endpoint) }}</code>
              <el-input v-model="form.whens[endpoint.key].var" size="small" placeholder="变量名，如 orderId" class="when-var" />
              <el-select v-model="form.whens[endpoint.key].op" size="small" class="when-op">
                <el-option v-for="op in CONDITION_OPS" :key="op.value" :value="op.value" :label="op.label" />
              </el-select>
              <el-input v-if="conditionOpNeedsValue(form.whens[endpoint.key].op)"
                v-model="form.whens[endpoint.key].value" size="small" placeholder="比较值，如 gold" class="when-value" />
              <span v-else class="when-na">无需比较值</span>
            </div>
          </div>
        </el-form-item>
        <el-form-item>
          <template #label>
            场景变量（可选）
            <small class="pick-hint">
              成员响应用 {{ varHint }} 占位，启用场景后命中时替换到 Body 与自定义响应头
            </small>
          </template>
          <div class="var-list">
            <div v-for="(row, index) in form.vars" :key="index" class="var-row">
              <el-input v-model="row.name" size="small" placeholder="名称，如 orderId" class="var-name" />
              <el-input v-model="row.value" size="small" placeholder="值，如 O-20261231" class="var-value" />
              <el-button size="small" text type="danger" @click="removeVarRow(index)">移除</el-button>
            </div>
            <el-button size="small" plain :disabled="form.vars.length >= 50" @click="addVarRow">
              添加变量（{{ form.vars.length }}/50）
            </el-button>
          </div>
        </el-form-item>
      </el-form>
      <el-alert v-if="saveError" type="error" :closable="false" :title="saveError" class="dialog-error" />
      <template #footer>
        <span class="dialog-footer">
          <small v-if="pickedSummary" class="picked-summary">{{ pickedSummary }}</small>
          <el-button @click="closeDialog">取消</el-button>
          <el-button type="primary" :loading="saving" @click="submit">
            {{ editingId == null ? '创建场景' : '保存修改' }}
          </el-button>
        </span>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.scenario-tip {
  margin: 0 0 14px;
  padding: 10px 14px;
  border: 1px solid var(--pt-border, #e4e7ed);
  border-radius: 10px;
  background: var(--pt-bg-soft, #f7f8fa);
  font-size: 13px;
  line-height: 1.7;
  color: var(--pt-text-2, #4b5563);
}
.scenario-tip code {
  padding: 1px 5px;
  border-radius: 4px;
  background: rgba(0, 0, 0, 0.05);
}
.scenario-tip .prod {
  color: var(--el-color-danger);
  font-weight: 600;
}
.active-banner {
  margin-bottom: 14px;
  padding: 12px 14px;
  border: 1px solid var(--el-color-success-light-5, #b3e19d);
  border-radius: 12px;
  background: var(--el-color-success-light-9, #f0f9eb);
}
.active-head {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.active-head small {
  color: var(--pt-text-2, #4b5563);
}
.active-head .el-button {
  margin-left: auto;
}
.active-items {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 10px;
}
.item-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 3px 10px;
  border-radius: 999px;
  background: #fff;
  border: 1px solid var(--el-border-color-light, #e4e7ed);
  font-size: 12px;
}
.item-chip.warn {
  border-color: var(--el-color-warning-light-5, #f3d19e);
  background: #fdf6ec;
}
.item-chip code {
  font-size: 12px;
}
.item-chip i {
  font-style: normal;
  color: var(--el-color-warning);
}
.scenario-list {
  display: grid;
  gap: 12px;
}
.scenario-card {
  padding: 14px 16px;
  border: 1px solid var(--pt-border, #e4e7ed);
  border-radius: 12px;
  background: var(--pt-bg, #fff);
}
.scenario-card.is-active {
  border-color: var(--el-color-success-light-5, #b3e19d);
  box-shadow: inset 3px 0 0 var(--el-color-success);
}
.scenario-card header {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.scenario-card .name {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 15px;
}
.scenario-card .ops {
  margin-left: auto;
  display: flex;
  gap: 8px;
}
.scenario-card .desc {
  margin: 8px 0 0;
  font-size: 13px;
  color: var(--pt-text-2, #4b5563);
}
.scenario-card .members {
  list-style: none;
  margin: 10px 0 0;
  padding: 0;
  display: grid;
  gap: 6px;
}
.scenario-card .members li {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
}
.scenario-card .members li.warn {
  color: var(--el-color-warning);
}
.scenario-card .members .rule-name {
  color: var(--pt-text-3, #9ca3af);
  font-size: 12px;
}
.scenario-card .members i {
  font-style: normal;
  font-size: 12px;
  color: var(--el-color-warning);
}
.scenario-card footer {
  margin-top: 10px;
  color: var(--pt-text-3, #9ca3af);
}
.pick-hint {
  margin-left: 8px;
  color: var(--pt-text-3, #9ca3af);
}
.pick-search {
  width: 320px;
  margin-bottom: 8px;
}
.pick-list {
  width: 100%;
  max-height: 320px;
  overflow: auto;
  border: 1px solid var(--el-border-color-lighter, #ebeef5);
  border-radius: 10px;
  padding: 8px 12px;
}
.pick-row {
  padding: 6px 0;
  border-bottom: 1px dashed var(--el-border-color-lighter, #ebeef5);
}
.pick-row:last-child {
  border-bottom: none;
}
.pick-row code {
  margin-left: 6px;
}
.case-radios {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin: 6px 0 0 24px;
}
.case-radios .stale {
  font-style: normal;
  color: var(--el-color-warning);
  font-size: 12px;
}
.pick-empty {
  margin: 8px 0;
  color: var(--pt-text-3, #9ca3af);
  font-size: 13px;
}
.var-list {
  width: 100%;
  display: grid;
  gap: 6px;
}
.var-row {
  display: flex;
  align-items: center;
  gap: 8px;
}
.var-name {
  width: 220px;
}
.var-value {
  flex: 1;
}
.extract-block {
  margin: 6px 0 2px 24px;
  display: grid;
  gap: 6px;
}
.extract-row {
  display: flex;
  align-items: center;
  gap: 8px;
}
.extract-var {
  width: 180px;
}
.extract-from {
  flex: 1;
}
.extract-add {
  justify-self: start;
}
.extract-hint {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  color: var(--pt-text-3, #9ca3af);
  font-size: 12px;
}
.extract-tag {
  font-style: normal;
  font-size: 12px;
  color: var(--el-color-primary);
  white-space: nowrap;
}
.dialog-error {
  margin-top: 4px;
}
.dialog-footer {
  display: flex;
  align-items: center;
  gap: 10px;
  justify-content: flex-end;
}
.picked-summary {
  margin-right: auto;
  color: var(--pt-text-3, #9ca3af);
  max-width: 380px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.step-no {
  font-size: 12px;
  color: var(--pt-text-2, #4b5563);
  margin-right: 2px;
}
.cond-tag {
  font-style: normal;
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--el-color-primary-light-9, #ecf5ff);
  color: var(--el-color-primary, #409eff);
}
.orchestration-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
  margin-bottom: 8px;
}
.step-list,
.when-list {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 8px 10px;
  border: 1px solid var(--pt-border, #e4e7ed);
  border-radius: 8px;
  background: var(--pt-bg-soft, #f7f8fa);
}
.step-row,
.when-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 12px;
}
.step-index {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 20px;
  height: 20px;
  border-radius: 50%;
  background: var(--el-color-primary, #409eff);
  color: #fff;
  font-size: 11px;
  font-weight: 600;
}
.step-case {
  color: var(--pt-text-2, #4b5563);
}
.when-list {
  margin-top: 8px;
}
.when-title {
  font-size: 12px;
  color: var(--pt-text-2, #4b5563);
}
.when-member {
  min-width: 190px;
  font-size: 11.5px;
}
.when-var {
  width: 150px;
}
.when-op {
  width: 120px;
}
.when-value {
  width: 140px;
}
.when-na {
  font-size: 11px;
  color: var(--pt-faint, #9ca3af);
}
</style>
