<script setup>
import { computed, nextTick, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox, ElNotification } from '../element'
import { useProjectStore } from '../store/project'
import {
  cloneMqRule,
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
import { confirmAction } from '../utils/confirm'
import { registerDraftGuard } from '../utils/draftGuard'
import RuleHistoryDrawer from '../components/RuleHistoryDrawer.vue'
import PageHeader from '../components/ui/PageHeader.vue'
import PtBadge from '../components/ui/PtBadge.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'
import StatusTag from '../components/ui/StatusTag.vue'
import DrawerForm from '../components/ui/DrawerForm.vue'
import EditableTitle from '../components/ui/EditableTitle.vue'
import ProductionMockAlert from '../components/ui/ProductionMockAlert.vue'
import PtIcon from '../components/ui/PtIcon.vue'
import { useListSelection } from '../composables/useListSelection'
import { useJsonFormat } from '../composables/useJsonFormat'
import { formatDateTime } from '../utils/time'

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

const topicDialog = ref(false)
const topicForm = reactive({ name: '', description: '' })
const topicErrors = reactive({ name: '' })

const ruleDrawer = ref(false)
const editingRuleId = ref(null)
const matchInputRef = ref(null)
const replyInputRef = ref(null)
const ruleErrors = reactive({ name: '', matchValue: '', replyBody: '' })
const ruleSaveError = ref('')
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

const jsonFormat = useJsonFormat()
const publishContentJson = jsonFormat.bind(
  () => publishForm.content,
  (text) => { publishForm.content = text },
  '消息内容'
)
const publishHeadersJson = jsonFormat.bind(
  () => publishForm.headersText,
  (text) => { publishForm.headersText = text },
  'Headers'
)
const replyBodyJson = jsonFormat.bind(
  () => ruleForm.replyBody,
  (text) => { ruleForm.replyBody = text },
  '回复内容'
)
const publishResult = ref(null)
const consumeResult = ref(null)
const advancedOpen = ref([])
const savedRuleBanner = ref(null)
const expiryMode = ref('permanent')
const historyVisible = ref(false)
const historyRule = ref(null)
const cloneVisible = ref(false)
const cloneLoading = ref(false)
const cloneSource = ref(null)
const cloneName = ref('')

const ruleDirty = computed(
  () => ruleDrawer.value && JSON.stringify({ ...ruleForm, expiry: expiryMode.value }) !== ruleSnapshot.value
)

async function confirmDiscard(
  message = '当前自动回复规则有未保存的修改，离开后将丢失这些内容。'
) {
  if (!ruleDirty.value) return true
  try {
    await ElMessageBox.confirm(message, '未保存的修改', {
      type: 'warning',
      confirmButtonText: '放弃修改',
      cancelButtonText: '继续编辑'
    })
    return true
  } catch (error) {
    return false
  }
}

function handleBeforeUnload(event) {
  if (!ruleDirty.value) return
  event.preventDefault()
  event.returnValue = ''
}

if (typeof window !== 'undefined') {
  window.addEventListener('beforeunload', handleBeforeUnload)
}

onBeforeRouteLeave(async () => confirmDiscard())

function discardRuleDraft({ write = true } = {}) {
  ruleSelection.clear({ notify: false, write })
  editingRuleId.value = null
  ruleDrawer.value = false
}
const ruleDrawerTitle = computed(() => `${editingRuleId.value ? '编辑' : '新建'}自动回复规则`)
const ruleDrawerSubtitle = computed(() => {
  const topic = topics.value.find((item) => item.id === selectedTopicId.value)
  return `${envLabel.value}${topic ? ` · ${topic.name}` : ''}`
})

function ruleMatches(rule, content) {
  if (!rule || !rule.enabled) return false
  if (rule.matchType === 'ANY') return true
  if (rule.matchType === 'CONTAINS') return Boolean(rule.matchValue) && String(content || '').includes(rule.matchValue)
  if (rule.matchType === 'REGEX') {
    try {
      return new RegExp(rule.matchValue).test(String(content || ''))
    } catch (error) {
      return false
    }
  }
  return false
}

const publishMatches = computed(() =>
  rules.value.filter((rule) => ruleMatches(rule, publishForm.content))
)

const publishReplies = computed(() => {
  const replies = publishResult.value?.replies || []
  return replies.map((reply) => {
    const rule = rules.value.find((item) => item.id === reply.matchedRuleId)
    return {
      ...reply,
      ruleName: rule?.name || (reply.matchedRuleId ? `规则 #${reply.matchedRuleId}` : '自动回复'),
      delayMs: rule?.delayMs ?? 0
    }
  })
})

const ruleMatchSummary = computed(() => {
  if (ruleForm.matchType === 'ANY') return '任意消息都命中'
  if (!ruleForm.matchValue) return '尚未填写匹配值'
  if (ruleForm.matchType === 'CONTAINS') return `消息内容包含“${ruleForm.matchValue}”时命中`
  return `消息内容匹配正则 /${ruleForm.matchValue}/ 时命中`
})

const ruleReplyPreview = computed(() => {
  const raw = (ruleForm.replyBody || '').trim()
  if (!raw) return { invalid: true, label: '待填写', error: '回复内容不能为空' }
  try {
    const value = JSON.parse(raw)
    const kind = Array.isArray(value)
      ? '数组'
      : value === null
        ? 'null'
        : ({ object: '对象', string: '字符串', number: '数字', boolean: '布尔' }[typeof value] || 'JSON')
    return {
      invalid: false,
      label: kind,
      text: JSON.stringify(value, null, 2),
      bytes: new TextEncoder().encode(raw).length
    }
  } catch (error) {
    return { invalid: true, label: 'JSON 语法错误', error: error.message, text: raw }
  }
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

const ruleSelection = useListSelection({
  items: filteredRules,
  getId: (rule) => rule.id,
  param: 'id',
  // The rules list lives in a tab; don't put a hidden rule id in the URL
  // while the user is still on the publish tab.
  fallback: false,
  onSelect: (rule) => openEditRule(rule),
  onClear: () => {
    editingRuleId.value = null
    ruleDrawer.value = false
  }
})
const inlineRuleEditor = computed(() => Boolean(editingRuleId.value) && ruleDrawer.value)
const ruleFormRef = ref(null)

const messageSelection = useListSelection({
  items: filteredMessages,
  getId: (message) => message.id,
  param: 'msg',
  // Same rule as the rule tab: only expose ?msg= while the messages tab is in
  // front of the user.
  fallback: false
})
const selectedMessage = computed(() => messageSelection.selected.value)
const selectedMessageHeaders = computed(() => {
  const raw = selectedMessage.value?.headers
  return raw ? pretty(raw) : ''
})
const selectedMessageRule = computed(() => {
  const id = selectedMessage.value?.matchedRuleId
  if (!id) return null
  return rules.value.find((rule) => rule.id === id) || null
})
const selectedTopic = computed(() => topics.value.find((topic) => topic.id === selectedTopicId.value) || null)

function revealRule(rule) {
  if (!rule) return
  const changed = String(ruleSelection.selectedId.value) !== String(rule.id)
  if (changed) ruleSelection.select(rule)
  else openEditRule(rule)
}

async function chooseRule(rule) {
  if (!rule || rule.id === editingRuleId.value) return
  if (!(await confirmDiscard('当前修改尚未保存，切换规则会放弃修改。'))) return
  ruleSelection.select(rule)
}

function closeRuleDetail() {
  if (inlineRuleEditor.value) {
    ruleFormRef.value?.requestClose?.()
    return
  }
  ruleSelection.clear()
}

function cancelRuleEditor() {
  ruleFormRef.value?.requestClose?.()
}

async function chooseTopic(id) {
  if (id === selectedTopicId.value) return
  if (!(await confirmDiscard('当前规则有未保存的修改，切换 Topic 将放弃这些内容。'))) return
  discardRuleDraft({ write: route.query.topicId === undefined })
  selectedTopicId.value = id
  if (route.query.topicId !== undefined) {
    const query = { ...route.query, topicId: String(id) }
    delete query.id
    await router.replace({ query })
  }
}

async function handleTabBeforeLeave(activeName, oldActiveName) {
  if (oldActiveName !== 'rules') return true
  if (!(await confirmDiscard('当前规则有未保存的修改，切换标签后将放弃这些内容。'))) return false
  discardRuleDraft()
  return true
}

function handleRuleKeydown(event) {
  if (event.key === 'Escape' && inlineRuleEditor.value) {
    event.preventDefault()
    closeRuleDetail()
    return
  }
  if (inlineRuleEditor.value && (event.key === 'ArrowUp' || event.key === 'ArrowDown') && ruleDirty.value) {
    return
  }
  if (ruleDrawer.value && !editingRuleId.value) return
  ruleSelection.onKeydown(event)
}

watch(ruleDrawer, (visible) => {
  if (!visible && editingRuleId.value) {
    editingRuleId.value = null
    ruleSelection.clear({ notify: false })
  }
})

watch(selectedTopicId, (id, previousId) => {
  editingRuleId.value = null
  ruleDrawer.value = false
  // Keep the initial ?id=... intact so a shared/reloaded rule link can still
  // resolve after the first Topic loads. Only reset the query on an actual switch.
  if (previousId !== null && previousId !== undefined) {
    ruleSelection.clear({ notify: false })
  }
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
  // A shared ?id=... / ?msg=... link should land on the tab that can show the
  // selected row, otherwise the right pane would stay hidden.
  if (route.query.id) activeTab.value = 'rules'
  else if (route.query.msg) activeTab.value = 'messages'
})

async function stripQueryParam(key) {
  if (!(key in route.query)) return
  const query = { ...route.query }
  delete query[key]
  await router.replace({ query })
}

// Tab switches rewrite the query (via router.replace), so callers that jump
// across tabs must wait for the rewrite before selecting their own row.
let tabSwitchPromise = Promise.resolve()
watch(activeTab, (tab) => {
  // Keep the URL single-purpose: whichever tab is in front owns the selected
  // id, so reload/back never lands on a hidden selection in the other tab.
  tabSwitchPromise = (async () => {
    if (tab === 'rules') {
      await stripQueryParam('msg')
    } else if (tab === 'messages') {
      await stripQueryParam('id')
    }
  })()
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
      const requestedTopicId = Number(route.query.topicId)
      const requested = requestedTopicId
        ? data.find((topic) => topic.id === requestedTopicId)
        : null
      selectedTopicId.value = (requested || data[0]).id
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
  if (!(await confirmAction(`确定删除 Topic ${topic.name} 及其规则和消息吗？`, '删除 Topic', { type: 'warning' }))) return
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
    ElMessage.success(data.replies?.length ? '已发送，命中 1 条自动回复规则' : '已发送，没有规则命中')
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

async function openCreateRule() {
  if (isProduction.value) {
    ElMessage.warning('生产环境禁止创建 Mock 规则')
    return
  }
  if (!(await confirmDiscard('当前规则有未保存的修改，新增规则将放弃这些内容。'))) return
  ruleSelection.clear()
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
  advancedOpen.value = []
  clearRuleErrors()
  ruleSnapshot.value = JSON.stringify({ ...ruleForm, expiry: expiryMode.value })
  ruleDrawer.value = true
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
  advancedOpen.value = []
  clearRuleErrors()
  ruleSnapshot.value = JSON.stringify({ ...ruleForm, expiry: expiryMode.value })
  ruleDrawer.value = true
}

function clearRuleErrors() {
  ruleErrors.name = ''
  ruleErrors.matchValue = ''
  ruleErrors.replyBody = ''
  ruleSaveError.value = ''
}

function validateRule() {
  clearRuleErrors()
  if (ruleForm.matchType !== 'ANY' && !ruleForm.matchValue.trim()) ruleErrors.matchValue = '匹配方式不是 ANY 时必须填写匹配值'
  if (!ruleForm.replyBody.trim()) ruleErrors.replyBody = '请填写回复内容'
  const first = ruleErrors.matchValue ? matchInputRef : ruleErrors.replyBody ? replyInputRef : null
  if (first) first.value?.focus()
  return !first
}

function autoRuleName() {
  if (ruleForm.matchType === 'ANY') return '任意消息自动回复'
  const label = ruleForm.matchType === 'REGEX' ? `正则 ${ruleForm.matchValue}` : `包含 ${ruleForm.matchValue}`
  return `${label} · 自动回复`.slice(0, 128)
}

async function saveRule(runTest = false) {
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
  if (!ruleForm.name.trim()) ruleForm.name = autoRuleName()
  if (runTest && !ruleForm.enabled) {
    ElMessage.warning('停用规则不会命中，无法发送示例')
    return
  }
  const payload = {
    ...ruleForm,
    ...expiryPayload(expiryMode.value),
    matchValue: ruleForm.matchType === 'ANY' ? null : ruleForm.matchValue
  }
  let savedId = editingRuleId.value
  try {
    if (editingRuleId.value) {
      await updateMqRule(editingRuleId.value, payload)
    } else {
      const { data } = await createMqRule(selectedTopicId.value, {
        ...payload,
        environmentId: store.currentEnvironmentId ?? undefined
      })
      savedId = data?.id ?? null
    }
  } catch (error) {
    ruleSaveError.value = errorText(error, '规则保存失败')
    ElMessage.error(ruleSaveError.value)
    return
  }
  ruleSaveError.value = ''
  ruleDrawer.value = false
  editingRuleId.value = null
  ruleSelection.clear({ notify: false })
  await loadRules()
  const savedRule = savedId ? rules.value.find((item) => item.id === savedId) : null
  if (savedRule) ruleSelection.select(savedRule, { history: 'replace' })
  const topic = topics.value.find((item) => item.id === selectedTopicId.value)
  savedRuleBanner.value = {
    id: savedId,
    name: ruleForm.name,
    enabled: ruleForm.enabled,
    matchType: ruleForm.matchType,
    matchValue: ruleForm.matchType === 'ANY' ? '' : ruleForm.matchValue,
    matchSummary: ruleMatchSummary.value,
    delayMs: ruleForm.delayMs,
    expiresAt: expiryMode.value === 'keep'
      ? rules.value.find((item) => item.id === savedId)?.expiresAt || null
      : expiryPayload(expiryMode.value).expiresAt || null,
    topicName: topic?.name || '',
    note: !ruleForm.enabled
      ? '停用规则不参与命中'
      : `延迟 ${ruleForm.delayMs} ms 回复，仅当前环境生效`
  }
  ElMessage.success(runTest ? '规则已保存，正在发送示例消息' : '规则已保存并生效')
  if (runTest) {
    await sendSample({ ...ruleForm, id: savedId })
  }
}

function sampleContent(rule) {
  if (rule.matchType === 'CONTAINS' && rule.matchValue) {
    return JSON.stringify({ sample: rule.matchValue }, null, 0)
  }
  if (rule.matchType === 'REGEX' && rule.matchValue && ruleMatches(rule, publishForm.content)) {
    return publishForm.content
  }
  return JSON.stringify({ event: 'mq-test', rule: rule.name || 'sample' })
}

async function sendSample(rule) {
  activeTab.value = 'publish'
  publishResult.value = null
  publishForm.content = sampleContent(rule)
  await nextTick()
  await publish()
}

async function removeRule(rule) {
  if (!(await confirmAction(`确定删除规则「${rule.name}」吗？删除后进入回收站保留 30 天。`, '删除规则', { type: 'warning' }))) return
  const wasEditing = editingRuleId.value === rule.id
  if (wasEditing) {
    editingRuleId.value = null
    ruleDrawer.value = false
    ruleSelection.clear({ notify: false })
  }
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

function cloneRule(rule) {
  if (!rule?.id) return
  cloneSource.value = rule
  cloneName.value = `${rule.name || '规则'} 副本`.slice(0, 128)
  cloneVisible.value = true
}

async function submitClone(enable = false) {
  const source = cloneSource.value
  if (!source?.id) return
  const name = cloneName.value.trim()
  if (!name) {
    ElMessage.warning('请填写副本名称')
    return
  }
  cloneLoading.value = true
  try {
    const { data } = await cloneMqRule(source.id, {
      name,
      enabled: enable && !isProduction.value
    })
    cloneVisible.value = false
    await loadRules()
    const created = rules.value.find((item) => item.id === data.id)
    if (created) ruleSelection.select(created, { history: 'replace' })
    ElMessage.success(data.enabled
      ? `已复制并启用「${data.name}」`
      : `已复制为停用规则「${data.name}」`)
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '复制规则失败')
  } finally {
    cloneLoading.value = false
  }
}

function cloneEditingRule() {
  const rule = rules.value.find((item) => item.id === editingRuleId.value)
  if (rule) cloneRule(rule)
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

async function copyText(text, successMessage) {
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(successMessage)
  } catch (error) {
    ElMessage.error('复制失败，请手动选择内容')
  }
}

function parseJsonSafe(value) {
  if (value === null || value === undefined || value === '') return null
  try {
    return JSON.parse(value)
  } catch (error) {
    return value
  }
}

function copyMessageContent(message) {
  if (!message) return
  copyText(pretty(message.content) || '', '消息载荷已复制')
}

function copyMessage(message) {
  if (!message) return
  const payload = {
    id: message.id,
    direction: message.direction,
    consumed: message.consumed,
    matchedRuleId: message.matchedRuleId ?? null,
    createdAt: message.createdAt,
    headers: parseJsonSafe(message.headers),
    content: parseJsonSafe(message.content)
  }
  copyText(JSON.stringify(payload, null, 2), '整条消息已复制')
}

async function openMessageRule(message) {
  const rule = rules.value.find((item) => item.id === message?.matchedRuleId)
  if (!rule) return
  if (!(await confirmDiscard('当前规则有未保存的修改，查看其他规则将放弃这些内容。'))) return
  discardRuleDraft()
  activeTab.value = 'rules'
  await nextTick()
  // Let the tab watcher drop ?msg first, otherwise this push would snapshot
  // the old query and leave both ids in the URL.
  await tabSwitchPromise
  ruleSelection.select(rule)
}

function formatTime(value) {
  return value ? formatDateTime(value) : '-'
}

const unregisterDraftGuard = registerDraftGuard({
  isDirty: () => ruleDirty.value,
  save: () => saveRule(false),
  discard: () => discardRuleDraft()
})

onBeforeUnmount(() => {
  unregisterDraftGuard()
  if (typeof window !== 'undefined') {
    window.removeEventListener('beforeunload', handleBeforeUnload)
  }
})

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
        <el-button :disabled="!project" @click="openCreateTopic">新建 Topic</el-button>
      </template>
    </PageHeader>

    <ProductionMockAlert :environment="currentEnvironment" />

    <div v-if="savedRuleBanner" class="saved-banner" :class="{ 'is-off': !savedRuleBanner.enabled }">
      <div class="saved-main">
        <span class="saved-dot" aria-hidden="true" />
        <div class="saved-copy">
          <div class="saved-title">
            自动回复规则{{ savedRuleBanner.enabled ? '已保存并生效' : '已保存（停用）' }}
            <span class="muted">{{ savedRuleBanner.topicName }} · {{ savedRuleBanner.note }}</span>
          </div>
          <div class="saved-url mono">
            {{ savedRuleBanner.name }} · {{ savedRuleBanner.matchSummary }}
            <template v-if="savedRuleBanner.expiresAt"> · {{ formatExpiry(savedRuleBanner.expiresAt) }} 到期</template>
          </div>
        </div>
      </div>
      <div class="saved-actions">
        <el-button
          v-if="savedRuleBanner.enabled && !isProduction"
          size="small"
          @click="sendSample(savedRuleBanner)"
        >发送示例</el-button>
        <el-button size="small" @click="activeTab = 'messages'; loadMessages()">查看消息</el-button>
        <el-button size="small" text @click="savedRuleBanner = null">收起</el-button>
      </div>
    </div>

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
          <el-select
            :model-value="selectedTopicId"
            placeholder="选择 Topic"
            class="topic-select"
            @update:model-value="chooseTopic"
          >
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

      <el-tabs
        v-else-if="selectedTopicId"
        v-model="activeTab"
        :before-leave="handleTabBeforeLeave"
        class="mq-tabs"
      >
        <el-tab-pane label="发送 / 消费" name="publish">
          <div class="panel-grid">
            <section class="panel compose-panel">
              <header class="panel-head">
                <div>
                  <h3 class="panel-title">发送消息</h3>
                  <p class="panel-hint">写入内置 Topic；命中规则后按延迟生成一条回复</p>
                </div>
                <PtBadge tone="neutral">{{ envLabel }}</PtBadge>
              </header>
              <el-form label-position="top" @submit.prevent>
                <el-form-item label="消息内容">
                  <div class="json-format-tools">
                    <el-button
                      size="small"
                      link
                      title="格式化为 2 空格缩进；失焦或粘贴时也会自动格式化"
                      @mousedown.prevent
                      @click="publishContentJson.format"
                    >格式化</el-button>
                  </div>
                  <el-input
                    v-model="publishForm.content"
                    type="textarea"
                    :rows="6"
                    class="mono"
                    @blur="publishContentJson.onBlur"
                    @paste="publishContentJson.onPaste"
                  />
                  <div class="publish-match-line">
                    <PtIcon name="zap" :size="14" />
                    <span>预计命中</span>
                    <PtBadge :tone="publishMatches.length ? 'ok' : 'neutral'">{{ publishMatches.length }} 条</PtBadge>
                    <span v-if="publishMatches.length > 1" class="muted">只回复第一条</span>
                    <span
                      v-for="(rule, index) in publishMatches"
                      :key="rule.id"
                      class="match-chip"
                      :class="{ 'is-reply': index === 0, 'is-muted': index > 0 }"
                    >
                      <template v-if="index === 0">将回复 </template>{{ rule.name }} · {{ rule.delayMs }}ms
                    </span>
                    <span v-if="!rules.length" class="muted">当前环境还没有规则，先去配置</span>
                    <span v-else-if="!publishMatches.length" class="muted">没有启用规则匹配这段内容</span>
                  </div>
                </el-form-item>
                <el-form-item label="Headers（可选）">
                  <div class="json-format-tools">
                    <el-button
                      size="small"
                      link
                      title="格式化为 2 空格缩进；失焦或粘贴时也会自动格式化"
                      @mousedown.prevent
                      @click="publishHeadersJson.format"
                    >格式化</el-button>
                  </div>
                  <el-input
                    v-model="publishForm.headersText"
                    type="textarea"
                    :rows="2"
                    class="mono"
                    placeholder='{"traceId":"abc"}'
                    @blur="publishHeadersJson.onBlur"
                    @paste="publishHeadersJson.onPaste"
                  />
                </el-form-item>
                <div class="panel-actions">
                  <el-button type="primary" :disabled="isProduction" @click="publish">发送并触发规则</el-button>
                  <span class="muted action-hint">发送会产生消息记录；规则只在当前环境生效</span>
                </div>
              </el-form>

              <div v-if="publishResult" class="result-block send-result">
                <div class="result-head">
                  <span class="result-kicker"><PtIcon name="send" :size="14" />已发送</span>
                  <span class="muted mono">消息 #{{ publishResult.produced?.id }}</span>
                  <PtBadge :tone="publishReplies.length ? 'ok' : 'warn'">
                    {{ publishReplies.length ? '命中自动回复' : '无规则命中' }}
                  </PtBadge>
                </div>
                <div v-if="publishReplies.length" class="reply-list">
                  <article v-for="reply in publishReplies" :key="reply.id" class="reply-card">
                    <div class="reply-head">
                      <b>{{ reply.ruleName }}</b>
                      <span class="muted">{{ reply.delayMs }} ms 后回复</span>
                      <span class="muted mono">#{{ reply.id }}</span>
                    </div>
                    <pre class="json-box">{{ pretty(reply.content) }}</pre>
                  </article>
                  <p v-if="publishMatches.length > 1" class="reply-note muted">
                    本次有 {{ publishMatches.length }} 条规则匹配，只有排在第一条的规则生成回复。
                  </p>
                </div>
                <div v-else class="no-hit">
                  <p>消息已写入，但没有自动回复规则命中。当前环境有 <b>{{ rules.filter((rule) => rule.enabled).length }}</b> 条启用规则。</p>
                  <div class="panel-actions">
                    <el-button size="small" @click="activeTab = 'rules'">去配置规则</el-button>
                    <el-button size="small" @click="publishForm.content = ''">修改消息</el-button>
                  </div>
                </div>
              </div>
            </section>

            <section class="panel consume-panel">
              <header class="panel-head">
                <div>
                  <h3 class="panel-title">消费结果</h3>
                  <p class="panel-hint">把未消费的 PRODUCED 消息取出来并标记已消费</p>
                </div>
                <el-button size="small" @click="consume">消费未读消息</el-button>
              </header>
              <div v-if="consumeResult" class="consume-result">
                <div class="consume-summary">
                  <PtBadge :tone="consumeResult.length ? 'ok' : 'neutral'">本次消费 {{ consumeResult.length }} 条</PtBadge>
                </div>
                <div v-if="consumeResult.length" class="consume-list">
                  <article v-for="message in consumeResult" :key="message.id" class="consume-item">
                    <div class="consume-head">
                      <span class="mono">#{{ message.id }}</span>
                      <PtBadge tone="neutral">{{ message.direction }}</PtBadge>
                      <span class="muted">{{ formatTime(message.createdAt) }}</span>
                    </div>
                    <pre class="json-box">{{ pretty(message.content) }}</pre>
                  </article>
                </div>
                <div v-else class="empty-tip">没有未读消息；先发送一条消息再来消费。</div>
              </div>
              <div v-else class="empty-tip consume-empty">
                <PtIcon name="inbox" :size="22" />
                <p>点击「消费未读消息」查看结果</p>
                <span class="muted">CONSUMED 回复会直接标记为已消费，不会再次出现</span>
              </div>
            </section>
          </div>
        </el-tab-pane>

        <el-tab-pane :label="`自动回复规则${rules.length ? ` · ${rules.length}` : ''}`" name="rules">
          <div
            class="md-layout mq-rule-layout"
            :class="{ 'has-selection': inlineRuleEditor }"
            @keydown="handleRuleKeydown"
          >
            <aside class="md-list-panel">
              <div class="md-list-head">
                <div class="md-list-title">
                  <span>自动回复规则</span>
                  <small>{{ filteredRules.length }}<template v-if="filteredRules.length !== rules.length"> / {{ rules.length }}</template></small>
                </div>
                <el-input
                  v-model="ruleKeyword"
                  class="md-list-search"
                  placeholder="搜索名称、匹配值"
                  clearable
                />
                <div class="mq-list-actions">
                  <el-button size="small" text @click="loadRules">刷新</el-button>
                  <el-button size="small" plain :disabled="!selectedTopicId || isProduction" @click="openCreateRule">新增</el-button>
                </div>
              </div>

              <div class="md-list-scroll" v-loading="rulesLoading">
                <ErrorState v-if="rulesError" title="规则加载失败" :message="rulesError" @retry="loadRules" />
                <EmptyState
                  v-else-if="!filteredRules.length && !rulesLoading"
                  plain
                  :title="rules.length ? '没有匹配的规则' : '当前环境还没有自动回复规则'"
                  :description="rules.length
                    ? '换个关键词，或清空搜索条件。'
                    : '规则只在本环境生效，发送消息时按匹配方式命中并延迟回复。'"
                >
                  <template #actions>
                    <el-button v-if="!rules.length" type="primary" :disabled="isProduction" @click="openCreateRule">新增规则</el-button>
                    <el-button v-else @click="ruleKeyword = ''">清除搜索</el-button>
                  </template>
                </EmptyState>

                <template v-else>
                  <div
                    v-for="rule in filteredRules"
                    :key="rule.id"
                    class="md-item mq-rule-item"
                    :class="{ 'is-active': editingRuleId === rule.id }"
                    role="button"
                    tabindex="0"
                    @click="chooseRule(rule)"
                    @keydown.enter.self="chooseRule(rule)"
                    :title="`${rule.name} · ${rule.matchType} ${rule.matchValue || '任意消息'} · 回复 ${rule.replyBody}`"
                  >
                    <span class="mq-rule-main">
                      <span class="mq-rule-name">{{ rule.name }}</span>
                      <span class="mq-rule-match mono">{{ rule.matchType }} · {{ rule.matchValue || '任意消息' }}</span>
                    </span>
                    <span class="mq-rule-reply mono">{{ rule.replyBody }}</span>
                    <span class="mq-rule-flags">
                      <StatusTag :status="rule.enabled ? 'enabled' : 'disabled'" />
                      <PtBadge tone="neutral">{{ rule.delayMs }} ms</PtBadge>
                      <span v-if="rule.expiresAt" class="muted mq-rule-expiry">{{ formatExpiry(rule.expiresAt) }}</span>
                    </span>
                  </div>
                </template>
              </div>

              <div class="md-list-foot">
                <div class="md-kbd-hint">
                  <kbd>↑</kbd><kbd>↓</kbd> 切换规则
                  <span class="muted">·</span>
                  <kbd>Esc</kbd> 取消选中
                </div>
              </div>
            </aside>

            <section class="md-detail-panel" :class="{ 'is-editor': inlineRuleEditor }">
        <DrawerForm
          ref="ruleFormRef"
          v-model="ruleDrawer"
          :inline="inlineRuleEditor"
          :title="ruleDrawerTitle"
          :subtitle="ruleDrawerSubtitle"
          :dirty="ruleDirty"
          size="820px"
        >
      <template #title>
        <EditableTitle
          v-model="ruleForm.name"
          :fallback="ruleDrawerTitle"
          :invalid="Boolean(ruleErrors.name)"
          placeholder="例如：订单创建回执"
          input-width="460px"
          class="mq-title"
        />
      </template>
      <template #actions>
        <div class="drawer-enable">
          <el-switch v-model="ruleForm.enabled" size="small" :disabled="isProduction && !ruleForm.enabled" />
          <span>{{ ruleForm.enabled ? '启用' : '停用' }}</span>
        </div>
      </template>
      <div class="mq-form">
        <el-alert
          v-if="ruleSaveError"
          class="form-save-error"
          type="error"
          show-icon
          :closable="true"
          title="规则没有保存"
          :description="ruleSaveError"
          @close="ruleSaveError = ''"
        />
        <section class="form-card">
          <header class="form-card-head">
            <span class="step-no">01</span>
            <div class="form-card-title">
              <h3>触发条件</h3>
              <p>发送到该 Topic 的消息按这里筛选，命中后只回复一次</p>
            </div>
          </header>
          <el-form label-position="top" @submit.prevent>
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
            <div class="match-summary">
              <PtIcon name="activity" :size="14" />
              <span>{{ ruleMatchSummary }}</span>
            </div>
          </el-form>
        </section>

        <section class="form-card">
          <header class="form-card-head">
            <span class="step-no">02</span>
            <div class="form-card-title">
              <h3>自动回复</h3>
              <p>命中后等待指定延迟，生成一条 CONSUMED 回复消息</p>
            </div>
          </header>
          <el-form label-position="top" @submit.prevent>
            <el-form-item label="回复内容" required :error="ruleErrors.replyBody">
              <div class="json-format-tools">
                <el-button
                  size="small"
                  link
                  title="格式化为 2 空格缩进；失焦或粘贴时也会自动格式化"
                  @mousedown.prevent
                  @click="replyBodyJson.format"
                >格式化</el-button>
              </div>
              <el-input
                ref="replyInputRef"
                v-model="ruleForm.replyBody"
                type="textarea"
                :rows="7"
                class="mono"
                @input="ruleErrors.replyBody = ''"
                @blur="replyBodyJson.onBlur"
                @paste="replyBodyJson.onPaste"
              />
            </el-form-item>
            <div class="mq-reply-preview" :class="{ 'is-error': ruleReplyPreview.invalid }">
              <div class="preview-head">
                <span class="preview-label">消费者会收到</span>
                <PtBadge :tone="ruleReplyPreview.invalid ? 'warn' : 'ok'">{{ ruleReplyPreview.label }}</PtBadge>
                <span v-if="!ruleReplyPreview.invalid" class="muted">{{ ruleReplyPreview.bytes }} B</span>
              </div>
              <pre v-if="!ruleReplyPreview.invalid" class="preview-body mono">{{ ruleReplyPreview.text }}</pre>
              <div v-else class="preview-error">
                <PtIcon name="alert" :size="14" />
                <span>{{ ruleReplyPreview.error }}</span>
              </div>
              <div class="preview-foot muted">回复内容原样写入消息表；JSON 语法错误不影响保存，但消费端会拿到原始文本。</div>
            </div>
          </el-form>
        </section>

        <el-collapse v-model="advancedOpen" class="more-settings">
          <el-collapse-item name="advanced" title="更多设置：回复延迟 / 有效期">
            <el-form label-position="top" @submit.prevent>
              <div class="form-grid">
                <el-form-item label="回复延迟（ms）">
                  <el-input-number v-model="ruleForm.delayMs" :min="0" :max="60000" class="full-width" />
                  <div class="field-hint">命中后约 {{ ruleForm.delayMs || 0 }} ms 生成回复</div>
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
          </el-collapse-item>
        </el-collapse>
      </div>

      <template #footer>
        <div class="drawer-footer-note muted">
          {{ ruleForm.enabled ? '保存后立即参与命中，可用示例消息验证' : '保存为停用规则，不参与命中' }}
        </div>
        <el-button v-if="editingRuleId" @click="cloneEditingRule">复制</el-button>
        <el-button @click="cancelRuleEditor">取消</el-button>
        <el-button
          :disabled="isProduction || !ruleForm.enabled"
          @click="saveRule(true)"
        >保存并发送示例</el-button>
        <el-button type="primary" @click="saveRule(false)">
          {{ ruleForm.enabled ? '保存并生效' : '保存停用规则' }}
        </el-button>
      </template>
        </DrawerForm>
              <div v-if="!inlineRuleEditor" class="md-empty">
                <div class="md-empty-icon"><PtIcon name="send" :size="20" /></div>
                <h3>选择一条自动回复规则</h3>
                <p>点左侧任意规则即可在右侧直接调整触发条件、回复内容、延迟与有效期；新增等低频流程仍保留抽屉。</p>
                <div class="md-empty-actions">
                  <el-button :type="rules.length ? 'primary' : 'default'" :disabled="isProduction" @click="openCreateRule">新增规则</el-button>
                </div>
                <div class="md-kbd-hint">
                  <kbd>↑</kbd><kbd>↓</kbd> 切换规则
                  <span class="muted">·</span>
                  <kbd>Esc</kbd> 取消选中
                </div>
              </div>
            </section>

            <div v-if="inlineRuleEditor" class="md-scrim" @click="closeRuleDetail" />
          </div>
        </el-tab-pane>

        <el-tab-pane :label="`消息记录${messages.length ? ` · ${messages.length}` : ''}`" name="messages">
          <div
            class="md-layout mq-message-layout"
            :class="{ 'has-selection': Boolean(selectedMessage) }"
            @keydown="messageSelection.onKeydown"
          >
            <aside class="md-list-panel">
              <div class="md-list-head">
                <div class="md-list-title">
                  <span>消息记录</span>
                  <small>{{ filteredMessages.length }}<template v-if="filteredMessages.length !== messages.length"> / {{ messages.length }}</template></small>
                </div>
                <el-input
                  v-model="messageKeyword"
                  class="md-list-search"
                  placeholder="搜索消息内容、Headers"
                  clearable
                />
                <div class="mq-list-actions">
                  <el-button size="small" text @click="loadMessages">刷新</el-button>
                </div>
              </div>

              <div class="md-list-scroll" v-loading="messagesLoading">
                <ErrorState v-if="messagesError" title="消息记录加载失败" :message="messagesError" @retry="loadMessages" />
                <LoadingSkeleton v-else-if="messagesLoading && !messages.length" :rows="5" />
                <EmptyState
                  v-else-if="!messages.length"
                  plain
                  title="还没有消息记录"
                  description="在「发送 / 消费」中发一条消息，记录会出现在这里。"
                >
                  <template #actions>
                    <el-button size="small" type="primary" @click="activeTab = 'publish'">去发送一条</el-button>
                  </template>
                </EmptyState>
                <template v-else>
                  <div
                    v-for="message in filteredMessages"
                    :key="message.id"
                    class="md-item mq-message-item"
                    :class="{ 'is-active': selectedMessage?.id === message.id }"
                    role="button"
                    tabindex="0"
                    :title="`#${message.id} ${message.content}`"
                    @click="messageSelection.select(message)"
                    @keydown.enter.self="messageSelection.select(message)"
                  >
                    <span class="mono mq-message-id">#{{ message.id }}</span>
                    <StatusTag
                      :status="message.direction === 'PRODUCED' ? 'success' : 'warning'"
                      :label="message.direction"
                    />
                    <StatusTag
                      :status="message.consumed ? 'success' : 'neutral'"
                      :label="message.consumed ? '已消费' : '未消费'"
                    />
                    <span class="mq-message-preview mono" :title="message.content">{{ message.content }}</span>
                    <span class="mq-message-meta muted">
                      {{ formatTime(message.createdAt) }}<template v-if="message.matchedRuleId"> · #{{ message.matchedRuleId }}</template>
                    </span>
                  </div>
                  <EmptyState
                    v-if="!filteredMessages.length"
                    plain
                    title="没有匹配的消息"
                    description="换个关键词，或清空搜索条件。"
                  />
                </template>
              </div>

              <div class="md-list-foot">
                <div class="md-kbd-hint">
                  <kbd>↑</kbd><kbd>↓</kbd> 切换消息
                  <span class="muted">·</span>
                  <kbd>Esc</kbd> 取消选中
                </div>
              </div>
            </aside>

            <section class="md-detail-panel mq-message-detail">
              <button
                v-if="selectedMessage"
                type="button"
                class="md-detail-close"
                aria-label="关闭详情"
                @click="messageSelection.clear()"
              >
                <PtIcon name="x" :size="16" />
              </button>
              <template v-if="selectedMessage">
                <div class="md-detail-head">
                  <div class="md-detail-title">
                    <h2 class="mono">消息 #{{ selectedMessage.id }}</h2>
                    <p>
                      {{ selectedMessage.direction }} · {{ selectedMessage.consumed ? '已消费' : '未消费' }}
                      · {{ formatTime(selectedMessage.createdAt) }}
                    </p>
                  </div>
                  <div class="md-detail-actions">
                    <el-button size="small" @click="copyMessageContent(selectedMessage)">复制载荷</el-button>
                    <el-button size="small" @click="copyMessage(selectedMessage)">复制整条</el-button>
                    <el-button
                      v-if="selectedMessageRule"
                      size="small"
                      type="primary"
                      @click="openMessageRule(selectedMessage)"
                    >查看命中规则</el-button>
                  </div>
                </div>
                <div class="md-detail-body">
                  <section class="md-section">
                    <div class="md-section-title">
                      消息头
                      <small>{{ selectedTopic?.name || '-' }}</small>
                    </div>
                    <dl class="md-fields">
                      <div class="md-field">
                        <dt>消息 ID</dt>
                        <dd class="mono">#{{ selectedMessage.id }}</dd>
                      </div>
                      <div class="md-field">
                        <dt>方向</dt>
                        <dd>
                          <StatusTag
                            :status="selectedMessage.direction === 'PRODUCED' ? 'success' : 'warning'"
                            :label="selectedMessage.direction"
                          />
                        </dd>
                      </div>
                      <div class="md-field">
                        <dt>消费状态</dt>
                        <dd>
                          <StatusTag
                            :status="selectedMessage.consumed ? 'success' : 'neutral'"
                            :label="selectedMessage.consumed ? '已消费' : '未消费'"
                          />
                        </dd>
                      </div>
                      <div class="md-field">
                        <dt>命中规则</dt>
                        <dd>{{ selectedMessageRule?.name || (selectedMessage.matchedRuleId ? `规则 #${selectedMessage.matchedRuleId}` : '无') }}</dd>
                      </div>
                      <div class="md-field">
                        <dt>产生时间</dt>
                        <dd>{{ formatTime(selectedMessage.createdAt) }}</dd>
                      </div>
                      <div class="md-field">
                        <dt>Headers</dt>
                        <dd>{{ selectedMessageHeaders ? '已携带' : '无' }}</dd>
                      </div>
                    </dl>
                  </section>
                  <section class="md-section">
                    <div class="md-section-title">属性 <small>Headers</small></div>
                    <pre v-if="selectedMessageHeaders" class="md-json">{{ selectedMessageHeaders }}</pre>
                    <p v-else class="muted mq-message-empty-tip">这条消息没有额外 Headers。</p>
                  </section>
                  <section class="md-section">
                    <div class="md-section-title">载荷 <small>Payload</small></div>
                    <pre class="md-json mq-message-payload">{{ pretty(selectedMessage.content) }}</pre>
                  </section>
                </div>
              </template>
              <div v-else class="md-empty">
                <div class="md-empty-icon"><PtIcon name="inbox" :size="20" /></div>
                <h3>选择一条消息查看详情</h3>
                <p>点左侧任意消息即可在这里查看消息头、Headers 与完整载荷，支持复制载荷或整条消息。</p>
                <div class="md-empty-actions">
                  <el-button @click="loadMessages">刷新</el-button>
                </div>
                <div class="md-kbd-hint">
                  <kbd>↑</kbd><kbd>↓</kbd> 切换消息
                  <span class="muted">·</span>
                  <kbd>Esc</kbd> 取消选中
                </div>
              </div>
            </section>

            <div v-if="selectedMessage" class="md-scrim" @click="messageSelection.clear()" />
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


    <el-dialog
      v-model="cloneVisible"
      title="复制 MQ 规则"
      width="520px"
      append-to-body
      :close-on-click-modal="!cloneLoading"
      @closed="cloneSource = null"
    >
      <p class="clone-hint">副本默认停用，不会开始回复消息；名称确认后再按需启用。复制内容以规则的已保存版本为准。</p>
      <el-form label-position="top" @submit.prevent>
        <el-form-item label="副本名称">
          <el-input v-model="cloneName" maxlength="128" show-word-limit />
        </el-form-item>
      </el-form>
      <p v-if="cloneSource" class="clone-source muted">
        复制自：<span class="mono">{{ cloneSource.matchType }} {{ cloneSource.matchValue || '任意消息' }}</span>
      </p>
      <template #footer>
        <el-button :disabled="cloneLoading" @click="cloneVisible = false">取消</el-button>
        <el-button :loading="cloneLoading" @click="submitClone(false)">复制（停用）</el-button>
        <el-button
          type="primary"
          :loading="cloneLoading"
          :disabled="isProduction"
          :title="isProduction ? '生产环境只能复制为停用规则' : '复制后立即启用'"
          @click="submitClone(true)"
        >
          复制并启用
        </el-button>
      </template>
    </el-dialog>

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
  gap: var(--pt-space-3);
  flex-wrap: wrap;
  padding: var(--pt-space-3) var(--pt-space-4);
  margin-bottom: var(--pt-space-4);
  background: var(--pt-panel);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
}

.topic-bar-main {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  flex-wrap: wrap;
}

.topic-label {
  font-size: var(--pt-font-base);
  font-weight: 600;
  color: var(--pt-text);
}

.topic-select {
  width: 260px;
}

.topic-hint {
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-muted);
}

.mq-tabs :deep(.el-tabs__header) {
  margin-bottom: var(--pt-space-4);
}

.panel-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: var(--pt-space-4);
}

@media (max-width: 1100px) {
  .panel-grid {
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
  margin: 0 0 var(--pt-space-3);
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
  flex-wrap: wrap;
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
  width: 260px;
}

.rule-name {
  font-weight: 500;
  color: var(--pt-text);
}

.match-value {
  margin-left: var(--pt-space-2);
}

.reply-preview {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--pt-mono);
  font-size: var(--pt-font-xs);
  color: var(--pt-muted);
}

.column-setting {
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-1);
}

.time-cell {
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.rule-form :deep(.el-form-item) {
  margin-bottom: var(--pt-space-4);
}

.form-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: var(--pt-space-4);
}

.form-grid.three {
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) minmax(0, 1fr);
}

.full-width {
  width: 100%;
}

.field-hint {
  margin: 0;
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-muted);
}

/* ---------- saved banner ---------- */
.saved-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-3);
  flex-wrap: wrap;
  margin-top: 12px;
  padding: 10px 12px;
  border: 1px solid var(--pt-ok-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-ok-soft);
  font-size: var(--pt-font-xs);
}

.saved-banner.is-off {
  border-color: var(--pt-line);
  background: var(--pt-panel-2);
}

.saved-main {
  display: flex;
  align-items: flex-start;
  gap: 9px;
  min-width: 0;
}

.saved-dot {
  flex: none;
  width: 8px;
  height: 8px;
  margin-top: 5px;
  border-radius: 50%;
  background: var(--pt-ok);
  box-shadow: 0 0 0 3px var(--pt-ok-soft);
}

.saved-banner.is-off .saved-dot {
  background: var(--pt-faint);
  box-shadow: 0 0 0 3px var(--pt-panel-2);
}

.saved-copy {
  min-width: 0;
}

.saved-title {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-wrap: wrap;
  font-weight: 650;
  color: var(--pt-text);
}

.saved-title .muted {
  font-weight: 400;
}

.saved-url {
  margin-top: 2px;
  font-size: 11px;
  line-height: 16px;
  color: var(--pt-muted);
  word-break: break-all;
}

.saved-actions {
  display: flex;
  align-items: center;
  gap: 4px;
}

/* ---------- send / consume ---------- */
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

.publish-match-line {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
  margin-top: 7px;
  padding: 7px 9px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 7px;
  background: var(--pt-panel-2);
  font-size: 10.5px;
  color: var(--pt-muted);
}

.match-chip {
  padding: 1px 7px;
  border-radius: var(--pt-r-pill);
  background: var(--pt-panel);
  border: 1px solid var(--pt-line-soft);
  color: var(--pt-text);
  font-size: 10.5px;
}

.match-chip.is-reply {
  border-color: var(--pt-ok-line);
  color: var(--pt-ok-text);
  font-weight: 600;
}

.match-chip.is-muted {
  opacity: 0.6;
}

.reply-note {
  margin: 2px 0 0;
  font-size: 10.5px;
}

.action-hint {
  align-self: center;
  font-size: 10.5px;
}

.result-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}

.result-kicker {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 11.5px;
  font-weight: 650;
  color: var(--pt-text);
}

.result-head .mono {
  font-size: 10.5px;
}

.reply-list,
.consume-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.reply-card,
.consume-item {
  padding: 9px 10px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 8px;
  background: var(--pt-panel-2);
}

.reply-head,
.consume-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 6px;
  font-size: 11px;
  color: var(--pt-text);
}

.reply-head .muted,
.consume-head .muted {
  font-size: 10.5px;
}

.reply-head .mono {
  margin-left: auto;
}

.no-hit {
  padding: 10px 11px;
  border: 1px dashed var(--pt-line);
  border-radius: 8px;
  background: var(--pt-panel-2);
  font-size: 11.5px;
  color: var(--pt-muted);
}

.no-hit p {
  margin: 0 0 8px;
}

.consume-summary {
  margin-bottom: 8px;
}

.empty-tip {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 6px;
  min-height: 160px;
  padding: 16px;
  border: 1px dashed var(--pt-line-soft);
  border-radius: 8px;
  color: var(--pt-faint);
  font-size: 11.5px;
  text-align: center;
}

.empty-tip p {
  margin: 0;
  color: var(--pt-muted);
}

.empty-tip .muted {
  font-size: 10.5px;
}

.consume-empty {
  min-height: 260px;
}

.json-box {
  margin: 0;
  padding: 9px 10px;
  max-height: 220px;
  overflow: auto;
  border: 1px solid var(--pt-code-line);
  border-radius: 7px;
  background: var(--pt-code-bg);
  color: var(--pt-code-text);
  font-family: var(--pt-mono);
  font-size: 10.5px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-all;
}

/* ---------- rule master-detail ---------- */
.mq-rule-layout {
  margin-top: 4px;
}

.mq-list-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 6px;
  margin-top: 8px;
}

.mq-rule-layout {
  grid-template-columns: clamp(400px, 32vw, 520px) minmax(0, 1fr);
}

.mq-message-layout {
  grid-template-columns: clamp(440px, 34vw, 560px) minmax(0, 1fr);
}

.mq-rule-item,
.mq-message-item {
  align-items: center;
  gap: 6px;
  height: 32px;
  padding: 0 8px;
  overflow: hidden;
}

.mq-rule-main {
  flex: 0 1 auto;
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 7px;
}

.mq-rule-name {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12px;
  font-weight: 550;
}

.mq-rule-match {
  flex: none;
  max-width: 110px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 10.5px;
  color: var(--pt-muted);
}

.mq-rule-reply {
  flex: 1 1 60px;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 10.5px;
  color: var(--pt-faint);
}

.mq-rule-flags {
  flex: none;
  display: flex;
  align-items: center;
  gap: 4px;
}

.mq-rule-expiry {
  font-size: 10px;
  white-space: nowrap;
}

.mq-message-id {
  flex: none;
  font-size: 11px;
  color: var(--pt-faint);
}

/* ---------- message master-detail ---------- */
.mq-message-layout {
  margin-top: 4px;
}

.mq-message-preview {
  flex: 1 1 80px;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 11px;
  color: var(--pt-muted);
}

.mq-message-meta {
  flex: none;
  font-size: 10px;
  white-space: nowrap;
}

.mq-message-detail {
  min-height: 420px;
}

.mq-message-payload {
  max-height: 380px;
}

.mq-message-empty-tip {
  margin: 0;
  font-size: var(--pt-font-sm);
}

.md-list-panel :deep(.el-empty) {
  padding: 24px 0;
}

@media (max-width: 1100px) {
  .mq-rule-layout,
  .mq-message-layout {
    margin-top: 0;
  }

  .md-detail-panel.is-editor {
    border: none;
    border-radius: 0;
  }
}

/* ---------- rule drawer ---------- */
.mq-form {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.mq-title {
  font-size: 17px;
  font-weight: 700;
  color: var(--pt-text);
}

.drawer-enable {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 2px 8px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 6px;
  font-size: 11.5px;
  color: var(--pt-muted);
}

.form-card {
  padding: 15px 16px 13px;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-lg);
  background: var(--pt-panel);
}

.form-card-head {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  margin-bottom: 13px;
}

.step-no {
  flex: none;
  display: grid;
  place-items: center;
  width: 24px;
  height: 24px;
  border-radius: 8px;
  background: var(--pt-primary-soft);
  color: var(--pt-accent-text);
  font-family: var(--pt-mono);
  font-size: 10px;
  font-weight: 700;
}

.form-card-title {
  flex: 1;
  min-width: 0;
}

.form-card-title h3 {
  margin: 0;
  font-size: 14px;
  line-height: 20px;
  font-weight: 700;
  color: var(--pt-text);
}

.form-card-title p {
  margin: 2px 0 0;
  font-size: 11.5px;
  line-height: 17px;
  color: var(--pt-muted);
}

.form-card :deep(.el-form-item) {
  margin-bottom: 12px;
}

.form-card :deep(.el-form-item__label) {
  padding-bottom: 4px;
  font-size: 11.5px;
  line-height: 16px;
  color: var(--pt-muted);
}

.match-summary {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
  padding: 7px 10px;
  margin: -2px 0 2px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 7px;
  background: var(--pt-panel-2);
  font-size: 11px;
  color: var(--pt-muted);
}

.delay-row {
  display: grid;
  grid-template-columns: 190px minmax(0, 1fr);
  align-items: end;
  gap: 12px;
}

.delay-note {
  display: flex;
  align-items: center;
  gap: 6px;
  height: 32px;
  margin-bottom: 12px;
  padding: 0 10px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 7px;
  background: var(--pt-panel-2);
  font-size: 11px;
  color: var(--pt-muted);
}

.mq-reply-preview {
  padding: 11px 12px;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel-2);
}

.mq-reply-preview.is-error {
  border-color: var(--pt-danger-outline);
}

.preview-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.preview-label {
  font-size: 11.5px;
  font-weight: 650;
  color: var(--pt-text);
}

.preview-head .muted {
  margin-left: auto;
  font-size: 10.5px;
}

.preview-body {
  margin: 8px 0 0;
  padding: 10px 11px;
  max-height: 220px;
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

.preview-error {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  margin-top: 8px;
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--pt-p0-soft);
  font-size: 10.5px;
  line-height: 15px;
  color: var(--pt-danger);
}

.preview-foot {
  margin-top: 7px;
  font-size: 10.5px;
}

.more-settings {
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-lg);
  overflow: hidden;
  background: var(--pt-panel);
}

.more-settings :deep(.el-collapse-item__header) {
  padding: 0 15px;
  height: 46px;
  border-bottom: none;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--pt-text);
  background: var(--pt-panel);
}

.more-settings :deep(.el-collapse-item__wrap) {
  border-bottom: none;
  background: var(--pt-panel);
}

.more-settings :deep(.el-collapse-item__content) {
  padding: 0 15px 15px;
}

.drawer-footer-note {
  margin-right: auto;
  font-size: 11px;
  line-height: 16px;
}

.clone-hint {
  margin: 0 0 12px;
  font-size: 12px;
  line-height: 18px;
  color: var(--pt-faint);
}

.clone-source {
  margin: 12px 0 0;
  font-size: 12px;
}

@media (max-width: 760px) {
  .form-grid,
  .form-grid.three,
  .delay-row {
    grid-template-columns: minmax(0, 1fr);
  }

  .delay-note {
    margin-top: -6px;
  }
}
</style>
