<script setup>
import { computed, nextTick, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox, ElNotification } from 'element-plus'
import { useProjectStore } from '../store/project'
import {
  consumeMessages,
  createMqRule,
  createTopic,
  deleteMqRule,
  deleteTopic,
  listMessages,
  listMqRules,
  listTopics,
  publishMessage,
  updateMqRule
} from '../api/mq'
import { restoreRecycleItem } from '../api/collaboration'
import { EXPIRY_OPTIONS, EXPIRY_OPTIONS_WITH_KEEP, expiryPayload, formatExpiry } from '../utils/expiry'
import { actorLabel } from '../utils/actor'
import RuleHistoryDrawer from '../components/RuleHistoryDrawer.vue'
import PageHeader from '../components/ui/PageHeader.vue'
import TableToolbar from '../components/ui/TableToolbar.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'
import StatusTag from '../components/ui/StatusTag.vue'
import DrawerForm from '../components/ui/DrawerForm.vue'
import ProductionMockAlert from '../components/ui/ProductionMockAlert.vue'

const store = useProjectStore()
const route = useRoute()
const router = useRouter()
const project = computed(() => store.currentProject)
const currentEnvironment = computed(() => store.currentEnvironment)
const isProduction = computed(() => store.isProduction)
const envLabel = computed(() =>
  currentEnvironment.value ? `${currentEnvironment.value.name} (${currentEnvironment.value.code})` : '默认环境'
)

const topics = ref([])
const selectedTopicId = ref(null)
const rules = ref([])
const messages = ref([])
const activeTab = ref('publish')

const topicsLoading = ref(false)
const topicsError = ref('')
const rulesLoading = ref(false)
const rulesError = ref('')
const messagesLoading = ref(false)
const messagesError = ref('')

const ruleKeyword = ref('')
const messageKeyword = ref('')
const extraColumns = reactive({ owner: false, expiry: false, delay: false })
const messageExtra = reactive({ headers: false, ruleId: false })

const topicDialog = ref(false)
const topicForm = reactive({ name: '', description: '' })
const topicErrors = reactive({ name: '' })

const ruleDrawer = ref(false)
const editingRuleId = ref(null)
const nameInputRef = ref(null)
const matchInputRef = ref(null)
const replyInputRef = ref(null)
const ruleErrors = reactive({ name: '', matchValue: '', replyBody: '' })
const ruleSnapshot = ref('')
const ruleForm = reactive({
  name: '',
  matchType: 'ANY',
  matchValue: '',
  replyBody: '{\n  "ack": true\n}',
  delayMs: 0,
  enabled: true
})

const publishForm = reactive({ content: '{"orderId":"1001"}', headersText: '{}' })
const publishResult = ref(null)
const consumeResult = ref(null)
const expiryMode = ref('permanent')
const historyVisible = ref(false)
const historyRule = ref(null)

const ruleDirty = computed(
  () => ruleDrawer.value && JSON.stringify({ ...ruleForm, expiry: expiryMode.value }) !== ruleSnapshot.value
)
const ruleDrawerTitle = computed(() => `${editingRuleId.value ? '编辑' : '新建'}自动回复规则`)
const ruleDrawerSubtitle = computed(() => {
  const topic = topics.value.find((item) => item.id === selectedTopicId.value)
  return `${envLabel.value}${topic ? ` · ${topic.name}` : ''}`
})

const filteredRules = computed(() => {
  const keyword = ruleKeyword.value.trim().toLowerCase()
  if (!keyword) return rules.value
  return rules.value.filter((row) =>
    [row.name, row.matchType, row.matchValue, row.replyBody].some((value) =>
      String(value || '').toLowerCase().includes(keyword)
    )
  )
})

const filteredMessages = computed(() => {
  const keyword = messageKeyword.value.trim().toLowerCase()
  if (!keyword) return messages.value
  return messages.value.filter((row) =>
    [row.content, row.headers, row.direction].some((value) =>
      String(value || '').toLowerCase().includes(keyword)
    )
  )
})

watch(
  () => store.currentId,
  async () => {
    await loadTopics()
  },
  { immediate: true }
)

watch(
  () => store.currentEnvironmentId,
  async () => {
    publishResult.value = null
    if (selectedTopicId.value) {
      await loadRules()
    }
  }
)

watch(selectedTopicId, async (id) => {
  rules.value = []
  messages.value = []
  rulesError.value = ''
  messagesError.value = ''
  publishResult.value = null
  consumeResult.value = null
  if (!id) return
  await Promise.all([loadRules(), loadMessages()])
})

function errorText(error, fallback) {
  return error?.response?.data?.message || error?.message || fallback
}

async function loadTopics() {
  topics.value = []
  selectedTopicId.value = null
  topicsError.value = ''
  if (!store.currentId) return
  topicsLoading.value = true
  try {
    const { data } = await listTopics(store.currentId)
    topics.value = data
    if (data.length) {
      selectedTopicId.value = data[0].id
    }
  } catch (error) {
    topicsError.value = errorText(error, 'Topic 列表加载失败')
  } finally {
    topicsLoading.value = false
  }
}

async function loadRules() {
  if (!selectedTopicId.value) return
  rulesLoading.value = true
  rulesError.value = ''
  try {
    const { data } = await listMqRules(selectedTopicId.value, store.currentEnvironmentCode || undefined)
    rules.value = data
  } catch (error) {
    rulesError.value = errorText(error, '规则加载失败')
  } finally {
    rulesLoading.value = false
  }
}

async function loadMessages() {
  if (!selectedTopicId.value) return
  messagesLoading.value = true
  messagesError.value = ''
  try {
    const { data } = await listMessages(selectedTopicId.value)
    messages.value = data
  } catch (error) {
    messagesError.value = errorText(error, '消息记录加载失败')
  } finally {
    messagesLoading.value = false
  }
}

function openCreateTopic() {
  topicForm.name = ''
  topicForm.description = ''
  topicErrors.name = ''
  topicDialog.value = true
}

watch(
  () => route.query.newTopic,
  (value) => {
    if (value !== '1' || !store.currentId) return
    openCreateTopic()
    const query = { ...route.query }
    delete query.newTopic
    router.replace({ query })
  },
  { immediate: true }
)

async function saveTopic() {
  topicErrors.name = topicForm.name ? '' : '请填写 Topic 名称'
  if (topicErrors.name) return
  try {
    await createTopic(store.currentId, { ...topicForm })
  } catch (error) {
    ElMessage.error(errorText(error, 'Topic 创建失败'))
    return
  }
  topicDialog.value = false
  await loadTopics()
  ElMessage.success('Topic 已创建')
}

async function removeTopic() {
  const topic = topics.value.find((item) => item.id === selectedTopicId.value)
  if (!topic) return
  await ElMessageBox.confirm(`确定删除 Topic ${topic.name} 及其规则和消息吗？`, '删除 Topic', { type: 'warning' })
  await deleteTopic(topic.id)
  await loadTopics()
  ElMessage.success('已删除')
}

function parseHeaders(text) {
  if (!text || !text.trim()) return null
  let parsed
  try {
    parsed = JSON.parse(text)
  } catch (error) {
    throw new Error('Headers 不是合法 JSON')
  }
  if (parsed === null || Array.isArray(parsed) || typeof parsed !== 'object') {
    throw new Error('Headers 必须是 JSON 对象')
  }
  return parsed
}

async function publish() {
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止发送 Mock 消息')
    return
  }
  if (!publishForm.content) {
    ElMessage.warning('请填写消息内容')
    return
  }
  let headers
  try {
    headers = parseHeaders(publishForm.headersText)
  } catch (error) {
    ElMessage.error(error.message)
    return
  }
  try {
    const { data } = await publishMessage(
      selectedTopicId.value,
      { content: publishForm.content, headers },
      store.currentEnvironmentCode || undefined
    )
    publishResult.value = data
    await loadMessages()
    ElMessage.success(data.replies?.length ? '已发送，触发自动回复' : '已发送，无自动回复规则命中')
  } catch (error) {
    ElMessage.error(errorText(error, '发送失败'))
  }
}

async function consume() {
  try {
    const { data } = await consumeMessages(selectedTopicId.value)
    consumeResult.value = data
    await loadMessages()
    ElMessage.success(`消费了 ${data.length} 条消息`)
  } catch (error) {
    ElMessage.error(errorText(error, '消费失败'))
  }
}

function openCreateRule() {
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止创建 Mock 规则')
    return
  }
  editingRuleId.value = null
  Object.assign(ruleForm, {
    name: '',
    matchType: 'ANY',
    matchValue: '',
    replyBody: '{\n  "ack": true\n}',
    delayMs: 0,
    enabled: true
  })
  expiryMode.value = 'permanent'
  clearRuleErrors()
  ruleSnapshot.value = JSON.stringify({ ...ruleForm, expiry: expiryMode.value })
  ruleDrawer.value = true
  nextTick(() => nameInputRef.value?.focus())
}

function openEditRule(rule) {
  editingRuleId.value = rule.id
  Object.assign(ruleForm, {
    name: rule.name,
    matchType: rule.matchType,
    matchValue: rule.matchValue || '',
    replyBody: rule.replyBody,
    delayMs: rule.delayMs,
    enabled: rule.enabled
  })
  expiryMode.value = 'keep'
  clearRuleErrors()
  ruleSnapshot.value = JSON.stringify({ ...ruleForm, expiry: expiryMode.value })
  ruleDrawer.value = true
  nextTick(() => nameInputRef.value?.focus())
}

function clearRuleErrors() {
  ruleErrors.name = ''
  ruleErrors.matchValue = ''
  ruleErrors.replyBody = ''
}

function validateRule() {
  clearRuleErrors()
  if (!ruleForm.name.trim()) ruleErrors.name = '请填写规则名称'
  if (ruleForm.matchType !== 'ANY' && !ruleForm.matchValue.trim()) ruleErrors.matchValue = '匹配方式不是 ANY 时必须填写匹配值'
  if (!ruleForm.replyBody.trim()) ruleErrors.replyBody = '请填写回复内容'
  const first = ruleErrors.name ? nameInputRef : ruleErrors.matchValue ? matchInputRef : ruleErrors.replyBody ? replyInputRef : null
  if (first) first.value?.focus()
  return !first
}

async function saveRule() {
  if (isProduction.value) {
    if (!editingRuleId.value) {
      ElMessage.warning('生产环境禁止创建 Mock 规则')
      return
    }
    if (ruleForm.enabled) {
      ElMessage.warning('生产环境禁止启用 Mock 规则，请先关闭“启用”再保存')
      return
    }
  }
  if (!validateRule()) return
  const payload = {
    ...ruleForm,
    ...expiryPayload(expiryMode.value),
    matchValue: ruleForm.matchType === 'ANY' ? null : ruleForm.matchValue
  }
  try {
    if (editingRuleId.value) {
      await updateMqRule(editingRuleId.value, payload)
    } else {
      await createMqRule(selectedTopicId.value, {
        ...payload,
        environmentId: store.currentEnvironmentId ?? undefined
      })
    }
  } catch (error) {
    ElMessage.error(errorText(error, '规则保存失败'))
    return
  }
  ruleDrawer.value = false
  await loadRules()
  ElMessage.success('保存成功')
}

async function removeRule(rule) {
  await ElMessageBox.confirm(`确定删除规则「${rule.name}」吗？删除后进入回收站保留 30 天。`, '删除规则', { type: 'warning' })
  const { data } = await deleteMqRule(rule.id)
  await loadRules()
  ElNotification({
    title: '已删除 MQ 规则',
    message: `${rule.name} 已移入回收站，5 秒内可撤销`,
    type: 'success',
    duration: 5000,
    onClick: () => undoDeleteRule(rule, data?.recycleItemId)
  })
}

async function undoDeleteRule(rule, recycleItemId) {
  if (!recycleItemId) {
    ElMessage.error('回收站记录缺失，请到回收站恢复')
    return
  }
  try {
    const { data } = await restoreRecycleItem(store.currentId, recycleItemId)
    await loadRules()
    if (data.restoredAsDisabled) {
      ElMessage.warning(`已恢复「${rule.name}」：${data.message}`)
    } else {
      ElMessage.success(`已恢复「${rule.name}」`)
    }
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '撤销失败，请到回收站恢复')
  }
}

function openHistory(rule) {
  historyRule.value = rule
  historyVisible.value = true
}

async function onRolledBack() {
  await loadRules()
}

function onRuleCommand(command, rule) {
  if (command === 'history') openHistory(rule)
  if (command === 'copy') copyReply(rule)
  if (command === 'delete') removeRule(rule)
}

async function copyReply(rule) {
  try {
    await navigator.clipboard.writeText(rule.replyBody)
    ElMessage.success('回复内容已复制')
  } catch (error) {
    ElMessage.error('复制失败，请手动选择内容')
  }
}

function formatTime(value) {
  return value ? new Date(value).toLocaleString() : '-'
}

function pretty(value) {
  if (value === null || value === undefined) return ''
  if (typeof value === 'object') return JSON.stringify(value, null, 2)
  try {
    return JSON.stringify(JSON.parse(value), null, 2)
  } catch (error) {
    return value
  }
}
</script>

<template>
  <div class="page">
    <PageHeader title="消息 Mock" :subtitle="`内置 Topic 模拟，不依赖真实 MQ · 当前环境 ${envLabel}`">
      <template #actions>
        <el-button type="primary" :disabled="!project" @click="openCreateTopic">新建 Topic</el-button>
      </template>
    </PageHeader>

    <ProductionMockAlert :environment="currentEnvironment" />

    <EmptyState
      v-if="!project"
      title="还没有可用的项目"
      description="消息 Topic 归属项目，先创建或加入一个项目，再配置模拟消息。"
    >
      <template #actions>
        <el-button type="primary" @click="$router.push('/projects')">前往项目与成员</el-button>
      </template>
    </EmptyState>

    <template v-else>
      <section class="topic-bar">
        <div class="topic-bar-main">
          <span class="topic-label">Topic</span>
          <el-select v-model="selectedTopicId" placeholder="选择 Topic" class="topic-select">
            <el-option v-for="topic in topics" :key="topic.id" :label="topic.name" :value="topic.id" />
          </el-select>
          <el-button :disabled="!selectedTopicId" plain @click="removeTopic">删除当前 Topic</el-button>
        </div>
        <span class="topic-hint">Topic 与消息为项目级，自动回复规则按环境隔离</span>
      </section>

      <ErrorState
        v-if="topicsError"
        title="Topic 加载失败"
        :message="topicsError"
        @retry="loadTopics"
      />
      <LoadingSkeleton v-else-if="topicsLoading" :rows="3" />
      <EmptyState
        v-else-if="!topics.length"
        title="还没有 Topic"
        description="先创建一个 Topic，再发送消息或配置自动回复规则。"
      >
        <template #actions>
          <el-button type="primary" @click="openCreateTopic">新建 Topic</el-button>
        </template>
      </EmptyState>

      <el-tabs v-else-if="selectedTopicId" v-model="activeTab" class="mq-tabs">
        <el-tab-pane label="发送 / 消费" name="publish">
          <div class="panel-grid">
            <section class="panel">
              <h3 class="panel-title">发送消息</h3>
              <el-form label-position="top" @submit.prevent>
                <el-form-item label="内容">
                  <el-input v-model="publishForm.content" type="textarea" :rows="6" class="mono" />
                </el-form-item>
                <el-form-item label="Headers">
                  <el-input
                    v-model="publishForm.headersText"
                    type="textarea"
                    :rows="3"
                    class="mono"
                    placeholder='{"traceId":"abc"}'
                  />
                </el-form-item>
                <div class="panel-actions">
                  <el-button type="primary" :disabled="isProduction" @click="publish">发送并触发规则</el-button>
                  <el-button @click="consume">消费未读消息</el-button>
                </div>
              </el-form>
              <div v-if="publishResult" class="result-block">
                <div class="result-label">发送结果</div>
                <pre class="json-box">{{ pretty(publishResult) }}</pre>
              </div>
            </section>

            <section class="panel">
              <h3 class="panel-title">消费结果</h3>
              <p class="panel-hint">发送的消息记录为 PRODUCED；规则命中后延迟指定毫秒生成 CONSUMED 回复。</p>
              <pre v-if="consumeResult" class="json-box">{{ pretty(consumeResult) }}</pre>
              <div v-else class="empty-tip">点击「消费未读消息」查看结果</div>
            </section>
          </div>
        </el-tab-pane>

        <el-tab-pane label="自动回复规则" name="rules">
          <div class="data-panel">
            <div class="panel-toolbar">
              <TableToolbar dense>
                <template #left>
                  <el-input
                    v-model="ruleKeyword"
                    placeholder="搜索规则名称、匹配值"
                    clearable
                    class="filter-input"
                  />
                </template>
                <template #right>
                  <el-popover placement="bottom-end" :width="180" trigger="click">
                    <template #reference>
                      <el-button size="small">列设置</el-button>
                    </template>
                    <div class="column-setting">
                      <el-checkbox v-model="extraColumns.owner">创建人</el-checkbox>
                      <el-checkbox v-model="extraColumns.expiry">有效期至</el-checkbox>
                      <el-checkbox v-model="extraColumns.delay">延迟(ms)</el-checkbox>
                    </div>
                  </el-popover>
                  <el-button size="small" @click="loadRules">刷新</el-button>
                  <el-button size="small" type="primary" :disabled="!selectedTopicId || isProduction" @click="openCreateRule">新增规则</el-button>
                </template>
              </TableToolbar>
            </div>

            <div v-if="rulesError" class="panel-body">
              <ErrorState title="规则加载失败" :message="rulesError" @retry="loadRules" />
            </div>
            <div v-else-if="rulesLoading" class="panel-body">
              <LoadingSkeleton :rows="5" />
            </div>
            <EmptyState
              v-else-if="!rules.length"
              plain
              title="当前环境还没有自动回复规则"
              description="规则只在本环境生效，发送消息时按匹配方式命中并延迟回复。"
            >
              <template #actions>
                <el-button type="primary" :disabled="isProduction" @click="openCreateRule">新增规则</el-button>
              </template>
            </EmptyState>
            <el-table v-else :data="filteredRules" row-key="id">
              <el-table-column prop="name" label="名称" min-width="180" fixed="left">
                <template #default="{ row }">
                  <div class="rule-name">{{ row.name }}</div>
                </template>
              </el-table-column>
              <el-table-column label="匹配" min-width="180">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.matchType === 'ANY' ? 'info' : 'warning'">{{ row.matchType }}</el-tag>
                  <span v-if="row.matchValue" class="mono match-value">{{ row.matchValue }}</span>
                  <span v-else class="muted match-value">任意消息</span>
                </template>
              </el-table-column>
              <el-table-column label="回复内容" min-width="240">
                <template #default="{ row }">
                  <div class="reply-preview" :title="row.replyBody">{{ row.replyBody }}</div>
                </template>
              </el-table-column>
              <el-table-column label="启用" width="90">
                <template #default="{ row }">
                  <StatusTag :status="row.enabled ? 'enabled' : 'disabled'" />
                </template>
              </el-table-column>
              <el-table-column v-if="extraColumns.owner" label="创建人" width="110">
                <template #default="{ row }">
                  <el-tag v-if="row.createdBy" size="small" type="info">{{ actorLabel(row.createdBy) }}</el-tag>
                  <span v-else class="muted">-</span>
                </template>
              </el-table-column>
              <el-table-column v-if="extraColumns.expiry" label="有效期至" width="170">
                <template #default="{ row }">
                  <span v-if="row.expiresAt" class="mono">{{ formatExpiry(row.expiresAt) }}</span>
                  <el-tag v-else size="small" type="success">永久</el-tag>
                </template>
              </el-table-column>
              <el-table-column v-if="extraColumns.delay" prop="delayMs" label="延迟(ms)" width="100" />
              <el-table-column label="操作" width="160" fixed="right">
                <template #default="{ row }">
                  <el-button link type="primary" @click="openEditRule(row)">编辑</el-button>
                  <el-dropdown trigger="click" @command="(command) => onRuleCommand(command, row)">
                    <el-button link>更多</el-button>
                    <template #dropdown>
                      <el-dropdown-menu>
                        <el-dropdown-item command="history">版本</el-dropdown-item>
                        <el-dropdown-item command="copy">复制回复内容</el-dropdown-item>
                        <el-dropdown-item command="delete" divided>删除</el-dropdown-item>
                      </el-dropdown-menu>
                    </template>
                  </el-dropdown>
                </template>
              </el-table-column>
              <template #empty>
                <EmptyState plain title="没有匹配的规则" description="换个关键词，或清空搜索条件。" />
              </template>
            </el-table>
          </div>
        </el-tab-pane>

        <el-tab-pane label="消息记录" name="messages">
          <div class="data-panel">
            <div class="panel-toolbar">
              <TableToolbar dense>
                <template #left>
                  <el-input
                    v-model="messageKeyword"
                    placeholder="搜索消息内容、Headers"
                    clearable
                    class="filter-input"
                  />
                </template>
                <template #right>
                  <el-popover placement="bottom-end" :width="180" trigger="click">
                    <template #reference>
                      <el-button size="small">列设置</el-button>
                    </template>
                    <div class="column-setting">
                      <el-checkbox v-model="messageExtra.headers">Headers</el-checkbox>
                      <el-checkbox v-model="messageExtra.ruleId">规则 ID</el-checkbox>
                    </div>
                  </el-popover>
                  <el-button size="small" @click="loadMessages">刷新</el-button>
                </template>
              </TableToolbar>
            </div>

            <div v-if="messagesError" class="panel-body">
              <ErrorState title="消息记录加载失败" :message="messagesError" @retry="loadMessages" />
            </div>
            <div v-else-if="messagesLoading" class="panel-body">
              <LoadingSkeleton :rows="5" />
            </div>
            <EmptyState
              v-else-if="!messages.length"
              plain
              title="还没有消息记录"
              description="在「发送 / 消费」中发一条消息，记录会出现在这里。"
            />
            <el-table v-else :data="filteredMessages" row-key="id">
            <el-table-column prop="id" label="ID" width="80" fixed="left" />
            <el-table-column label="方向" width="120">
              <template #default="{ row }">
                <StatusTag
                  :status="row.direction === 'PRODUCED' ? 'success' : 'warning'"
                  :label="row.direction"
                />
              </template>
            </el-table-column>
            <el-table-column label="内容" min-width="280">
              <template #default="{ row }">
                <div class="reply-preview" :title="row.content">{{ row.content }}</div>
              </template>
            </el-table-column>
            <el-table-column v-if="messageExtra.headers" label="Headers" min-width="180">
              <template #default="{ row }">
                <div class="reply-preview muted" :title="row.headers">{{ row.headers }}</div>
              </template>
            </el-table-column>
            <el-table-column v-if="messageExtra.ruleId" prop="matchedRuleId" label="规则 ID" width="100" />
            <el-table-column label="消费状态" width="120">
              <template #default="{ row }">
                <StatusTag :status="row.consumed ? 'success' : 'neutral'" :label="row.consumed ? '已消费' : '未消费'" />
              </template>
            </el-table-column>
            <el-table-column label="时间" width="168">
              <template #default="{ row }"><span class="time-cell">{{ formatTime(row.createdAt) }}</span></template>
            </el-table-column>
            <template #empty>
              <EmptyState plain title="没有匹配的消息" description="换个关键词，或清空搜索条件。" />
            </template>
          </el-table>
          </div>
        </el-tab-pane>
      </el-tabs>
    </template>

    <el-dialog v-model="topicDialog" title="新建 Topic" width="480px">
      <el-form label-position="top" @submit.prevent>
        <el-form-item label="名称" required :error="topicErrors.name">
          <el-input v-model="topicForm.name" placeholder="order-topic" @input="topicErrors.name = ''" />
        </el-form-item>
        <el-form-item label="描述">
          <el-input v-model="topicForm.description" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="topicDialog = false">取消</el-button>
        <el-button type="primary" @click="saveTopic">创建</el-button>
      </template>
    </el-dialog>

    <DrawerForm
      v-model="ruleDrawer"
      :title="ruleDrawerTitle"
      :subtitle="ruleDrawerSubtitle"
      :dirty="ruleDirty"
    >
      <el-form label-position="top" class="rule-form" @submit.prevent>
        <el-form-item label="规则名称" required :error="ruleErrors.name">
          <el-input ref="nameInputRef" v-model="ruleForm.name" placeholder="例如：订单创建回执" @input="ruleErrors.name = ''" />
        </el-form-item>
        <div class="form-grid">
          <el-form-item label="匹配方式">
            <el-select v-model="ruleForm.matchType" class="full-width">
              <el-option label="任意消息" value="ANY" />
              <el-option label="包含" value="CONTAINS" />
              <el-option label="正则" value="REGEX" />
            </el-select>
          </el-form-item>
          <el-form-item label="匹配值" :error="ruleErrors.matchValue">
            <el-input
              ref="matchInputRef"
              v-model="ruleForm.matchValue"
              :disabled="ruleForm.matchType === 'ANY'"
              placeholder="匹配方式不是 ANY 时必填"
              @input="ruleErrors.matchValue = ''"
            />
          </el-form-item>
        </div>
        <el-form-item label="回复内容" required :error="ruleErrors.replyBody">
          <el-input
            ref="replyInputRef"
            v-model="ruleForm.replyBody"
            type="textarea"
            :rows="6"
            class="mono"
            @input="ruleErrors.replyBody = ''"
          />
        </el-form-item>
        <div class="form-grid three">
          <el-form-item label="延迟(ms)">
            <el-input-number v-model="ruleForm.delayMs" :min="0" :max="60000" class="full-width" />
          </el-form-item>
          <el-form-item label="启用">
            <el-switch v-model="ruleForm.enabled" :disabled="isProduction && !ruleForm.enabled" />
            <div v-if="isProduction" class="field-hint">生产环境只能停用，不能启用</div>
          </el-form-item>
          <el-form-item label="有效期">
            <el-select v-model="expiryMode" class="full-width">
              <el-option
                v-for="option in (editingRuleId ? EXPIRY_OPTIONS_WITH_KEEP : EXPIRY_OPTIONS.filter((item) => item.value !== '24h'))"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
          </el-form-item>
        </div>
        <p class="field-hint">规则仅在当前环境生效；到期后自动停用，消息不再命中该规则。</p>
      </el-form>

      <template #footer>
        <el-button @click="ruleDrawer = false">取消</el-button>
        <el-button type="primary" @click="saveRule">保存</el-button>
      </template>
    </DrawerForm>

    <RuleHistoryDrawer
      v-if="historyRule"
      v-model="historyVisible"
      :project-id="store.currentId"
      resource-type="MQ"
      :rule-id="historyRule.id"
      :rule-label="historyRule.name"
      @rolled-back="onRolledBack"
    />
  </div>
</template>

<style scoped>
.topic-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--mp-space-3);
  flex-wrap: wrap;
  padding: var(--mp-space-3) var(--mp-space-4);
  margin-bottom: var(--mp-space-4);
  background: var(--mp-surface);
  border: 1px solid var(--mp-border-light);
  border-radius: var(--mp-radius);
}

.topic-bar-main {
  display: flex;
  align-items: center;
  gap: var(--mp-space-2);
  flex-wrap: wrap;
}

.topic-label {
  font-size: var(--mp-font-base);
  font-weight: 600;
  color: var(--mp-text);
}

.topic-select {
  width: 260px;
}

.topic-hint {
  font-size: var(--mp-font-xs);
  line-height: var(--mp-line-xs);
  color: var(--mp-text-secondary);
}

.mq-tabs :deep(.el-tabs__header) {
  margin-bottom: var(--mp-space-4);
}

.panel-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: var(--mp-space-4);
}

@media (max-width: 1080px) {
  .panel-grid {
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
  margin: 0 0 var(--mp-space-3);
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
  flex-wrap: wrap;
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
  width: 260px;
}

.rule-name {
  font-weight: 500;
  color: var(--mp-text);
}

.match-value {
  margin-left: var(--mp-space-2);
}

.reply-preview {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--mp-font-mono);
  font-size: var(--mp-font-xs);
  color: var(--mp-text-secondary);
}

.column-setting {
  display: flex;
  flex-direction: column;
  gap: var(--mp-space-1);
}

.time-cell {
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.rule-form :deep(.el-form-item) {
  margin-bottom: var(--mp-space-4);
}

.form-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: var(--mp-space-4);
}

.form-grid.three {
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) minmax(0, 1fr);
}

.full-width {
  width: 100%;
}

.field-hint {
  margin: 0;
  font-size: var(--mp-font-xs);
  line-height: var(--mp-line-xs);
  color: var(--mp-text-secondary);
}
</style>
