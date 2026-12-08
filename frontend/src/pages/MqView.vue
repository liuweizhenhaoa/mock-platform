<script setup>
import { computed, reactive, ref, watch } from 'vue'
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

const store = useProjectStore()
const project = computed(() => store.currentProject)
const currentEnvironment = computed(() => store.currentEnvironment)

const topics = ref([])
const selectedTopicId = ref(null)
const rules = ref([])
const messages = ref([])
const activeTab = ref('publish')
const loadingMessages = ref(false)

const topicDialog = ref(false)
const topicForm = reactive({ name: '', description: '' })

const ruleDialog = ref(false)
const editingRuleId = ref(null)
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
  publishResult.value = null
  consumeResult.value = null
  if (!id) return
  await Promise.all([loadRules(), loadMessages()])
})

async function loadTopics() {
  topics.value = []
  selectedTopicId.value = null
  if (!store.currentId) return
  const { data } = await listTopics(store.currentId)
  topics.value = data
  if (data.length) {
    selectedTopicId.value = data[0].id
  }
}

async function loadRules() {
  if (!selectedTopicId.value) return
  const { data } = await listMqRules(selectedTopicId.value, store.currentEnvironmentCode || undefined)
  rules.value = data
}

async function loadMessages() {
  if (!selectedTopicId.value) return
  loadingMessages.value = true
  try {
    const { data } = await listMessages(selectedTopicId.value)
    messages.value = data
  } finally {
    loadingMessages.value = false
  }
}

function openCreateTopic() {
  topicForm.name = ''
  topicForm.description = ''
  topicDialog.value = true
}

async function saveTopic() {
  if (!topicForm.name) {
    ElMessage.warning('请填写 Topic 名称')
    return
  }
  await createTopic(store.currentId, { ...topicForm })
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
  const { data } = await publishMessage(selectedTopicId.value, {
    content: publishForm.content,
    headers
  }, store.currentEnvironmentCode || undefined)
  publishResult.value = data
  await loadMessages()
  ElMessage.success(data.replies?.length ? '已发送，触发自动回复' : '已发送，无自动回复规则命中')
}

async function consume() {
  const { data } = await consumeMessages(selectedTopicId.value)
  consumeResult.value = data
  await loadMessages()
  ElMessage.success(`消费了 ${data.length} 条消息`)
}

function openCreateRule() {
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
  ruleDialog.value = true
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
  ruleDialog.value = true
}

async function saveRule() {
  if (!ruleForm.name || !ruleForm.replyBody) {
    ElMessage.warning('请填写规则名称和回复内容')
    return
  }
  if (ruleForm.matchType !== 'ANY' && !ruleForm.matchValue) {
    ElMessage.warning('匹配方式不是 ANY 时必须填写匹配值')
    return
  }
  const payload = {
    ...ruleForm,
    ...expiryPayload(expiryMode.value),
    matchValue: ruleForm.matchType === 'ANY' ? null : ruleForm.matchValue
  }
  if (editingRuleId.value) {
    await updateMqRule(editingRuleId.value, payload)
  } else {
    await createMqRule(selectedTopicId.value, {
      ...payload,
      environmentId: store.currentEnvironmentId ?? undefined
    })
  }
  ruleDialog.value = false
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
    <div class="page-head">
      <h2 class="page-title">消息 Mock <small>内置 Topic 模拟，不依赖真实 MQ</small></h2>
      <div class="toolbar">
        <el-button @click="loadTopics">刷新</el-button>
        <el-button type="primary" :disabled="!project" @click="openCreateTopic">新建 Topic</el-button>
      </div>
    </div>

    <el-alert
      v-if="!project"
      type="info"
      :closable="false"
      title="请先在「项目 / 环境」中选择或创建项目"
    />
    <el-alert
      v-if="project"
      type="warning"
      :closable="false"
      title="Topic 与消息记录为项目级；自动回复规则按环境隔离，发送时只命中当前环境的规则。"
      style="margin-bottom: 16px"
    />

    <template v-if="project">
      <el-card shadow="never" style="margin-bottom: 16px">
        <div class="toolbar">
          <span>Topic</span>
          <el-select v-model="selectedTopicId" placeholder="选择 Topic" style="width: 260px">
            <el-option v-for="topic in topics" :key="topic.id" :label="topic.name" :value="topic.id" />
          </el-select>
          <el-button :disabled="!selectedTopicId" type="danger" plain @click="removeTopic">删除当前 Topic</el-button>
          <span v-if="!topics.length" class="muted">暂无 Topic，请先创建</span>
        </div>
      </el-card>

      <el-tabs v-if="selectedTopicId" v-model="activeTab" type="border-card">
        <el-tab-pane label="发送 / 消费" name="publish">
          <el-row :gutter="16">
            <el-col :span="12">
              <h4 style="margin-top: 0">发送消息</h4>
              <el-form label-width="80px">
                <el-form-item label="内容">
                  <el-input v-model="publishForm.content" type="textarea" :rows="6" class="mono" />
                </el-form-item>
                <el-form-item label="Headers">
                  <el-input v-model="publishForm.headersText" type="textarea" :rows="3" class="mono" placeholder='{"traceId":"abc"}' />
                </el-form-item>
                <el-form-item>
                  <el-button type="primary" @click="publish">发送并触发规则</el-button>
                  <el-button @click="consume">消费未读消息</el-button>
                </el-form-item>
              </el-form>
              <div v-if="publishResult" class="json-box">{{ pretty(publishResult) }}</div>
            </el-col>
            <el-col :span="12">
              <h4 style="margin-top: 0">消费结果</h4>
              <div v-if="consumeResult" class="json-box">{{ pretty(consumeResult) }}</div>
              <div v-else class="empty-tip">点击「消费未读消息」查看结果</div>
              <div class="muted" style="margin-top: 12px">
                发送的消息会记录为 PRODUCED；规则命中后延迟指定毫秒生成 CONSUMED 回复。
              </div>
            </el-col>
          </el-row>
        </el-tab-pane>

        <el-tab-pane label="自动回复规则" name="rules">
          <div class="toolbar" style="margin-bottom: 12px">
            <el-button type="primary" size="small" @click="openCreateRule">新增规则</el-button>
            <el-button size="small" @click="loadRules">刷新</el-button>
            <el-tag v-if="currentEnvironment" size="small" type="success">
              当前环境 {{ currentEnvironment.name }} ({{ currentEnvironment.code }})
            </el-tag>
          </div>
          <el-table :data="rules" border size="small">
            <el-table-column prop="name" label="名称" min-width="140" />
            <el-table-column label="匹配" width="180">
              <template #default="{ row }">
                <el-tag size="small" :type="row.matchType === 'ANY' ? 'info' : 'warning'">{{ row.matchType }}</el-tag>
                <span class="mono" style="margin-left: 6px">{{ row.matchValue }}</span>
              </template>
            </el-table-column>
            <el-table-column label="回复内容" min-width="260">
              <template #default="{ row }"><span class="mono">{{ row.replyBody }}</span></template>
            </el-table-column>
            <el-table-column label="Owner" width="100">
              <template #default="{ row }">
                <el-tag v-if="row.createdBy" size="small" type="info">{{ actorLabel(row.createdBy) }}</el-tag>
                <span v-else class="muted">-</span>
              </template>
            </el-table-column>
            <el-table-column label="有效期至" width="170">
              <template #default="{ row }">
                <span v-if="row.expiresAt" class="mono">{{ formatExpiry(row.expiresAt) }}</span>
                <el-tag v-else size="small" type="success">永久</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="delayMs" label="延迟(ms)" width="90" />
            <el-table-column label="启用" width="80">
              <template #default="{ row }">
                <el-tag size="small" :type="row.enabled ? 'success' : 'info'">{{ row.enabled ? '是' : '否' }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="190">
              <template #default="{ row }">
                <el-button size="small" @click="openEditRule(row)">编辑</el-button>
                <el-button size="small" plain @click="openHistory(row)">版本</el-button>
                <el-button size="small" type="danger" plain @click="removeRule(row)">删除</el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-tab-pane>

        <el-tab-pane label="消息记录" name="messages">
          <div class="toolbar" style="margin-bottom: 12px">
            <el-button size="small" @click="loadMessages">刷新</el-button>
          </div>
          <el-table :data="messages" v-loading="loadingMessages" border size="small">
            <el-table-column prop="id" label="ID" width="70" />
            <el-table-column label="方向" width="110">
              <template #default="{ row }">
                <el-tag size="small" :type="row.direction === 'PRODUCED' ? 'success' : 'warning'">{{ row.direction }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="内容" min-width="280">
              <template #default="{ row }"><span class="mono">{{ row.content }}</span></template>
            </el-table-column>
            <el-table-column label="Headers" min-width="160">
              <template #default="{ row }"><span class="mono muted">{{ row.headers }}</span></template>
            </el-table-column>
            <el-table-column prop="matchedRuleId" label="规则ID" width="90" />
            <el-table-column label="已消费" width="80">
              <template #default="{ row }">{{ row.consumed ? '是' : '否' }}</template>
            </el-table-column>
            <el-table-column label="时间" width="170">
              <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
            </el-table-column>
          </el-table>
        </el-tab-pane>
      </el-tabs>
    </template>

    <el-dialog v-model="topicDialog" title="新建 Topic" width="480px">
      <el-form label-width="80px">
        <el-form-item label="名称" required>
          <el-input v-model="topicForm.name" placeholder="order-topic" />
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
      v-model="ruleDialog"
      :title="`${editingRuleId ? '编辑' : '新建'}自动回复规则 · ${currentEnvironment ? currentEnvironment.name + ' (' + currentEnvironment.code + ')' : ''}`"
      width="620px"
    >
      <el-form label-width="90px">
        <el-form-item label="名称" required>
          <el-input v-model="ruleForm.name" />
        </el-form-item>
        <el-row :gutter="12">
          <el-col :span="10">
            <el-form-item label="匹配方式">
              <el-select v-model="ruleForm.matchType" style="width: 100%">
                <el-option label="任意消息" value="ANY" />
                <el-option label="包含" value="CONTAINS" />
                <el-option label="正则" value="REGEX" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="14">
            <el-form-item label="匹配值">
              <el-input v-model="ruleForm.matchValue" :disabled="ruleForm.matchType === 'ANY'" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="回复内容" required>
          <el-input v-model="ruleForm.replyBody" type="textarea" :rows="5" class="mono" />
        </el-form-item>
        <el-row :gutter="12">
          <el-col :span="8">
            <el-form-item label="延迟(ms)">
              <el-input-number v-model="ruleForm.delayMs" :min="0" :max="60000" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="启用">
              <el-switch v-model="ruleForm.enabled" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="有效期">
          <el-select v-model="expiryMode" style="width: 100%">
            <el-option
              v-for="option in (editingRuleId ? EXPIRY_OPTIONS_WITH_KEEP : EXPIRY_OPTIONS.filter((item) => item.value !== '24h'))"
              :key="option.value"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
          <div class="muted">规则仅在当前环境生效；到期后自动停用，消息不再命中该规则。</div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="ruleDialog = false">取消</el-button>
        <el-button type="primary" @click="saveRule">保存</el-button>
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
